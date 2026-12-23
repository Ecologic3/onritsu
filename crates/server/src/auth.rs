use crate::AppState;
use crate::db::Database;
use crate::library::now_unix;
use argon2::password_hash::SaltString;
use argon2::{Argon2, PasswordHash, PasswordHasher, PasswordVerifier};
use axum::extract::FromRequestParts;
use axum::http::request::Parts;
use axum::http::{StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::Json;
use rand::RngCore;
use rand::rngs::OsRng;
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

pub const SESSION_COOKIE_NAME: &str = "onritsu_session";
pub const SESSION_TTL_SECS: i64 = 30 * 24 * 3600; // 30-day sliding session
pub const IMPORTER_CALLBACK_LABEL: &str = "importer_callback";
pub const IMPORTER_CALLBACK_TTL_SECS: i64 = 15 * 60; // 15-minute non-sliding callback token

/// Per-request slot populated by `AuthUser` when a cookie session is slid,
/// allowing middleware to refresh the browser cookie's `Max-Age` without extra DB lookups.
#[derive(Clone, Default)]
pub struct SlidingCookieSlot(pub Arc<Mutex<Option<String>>>);

#[derive(Debug, Clone, Serialize)]
pub struct AuthUser {
    pub id: String,
    pub username: String,
    pub role: String,
    #[serde(skip)]
    pub session_hash: String,
}

impl AuthUser {
    pub fn is_admin(&self) -> bool {
        self.role == "owner" || self.role == "admin"
    }
}

/// Extractor enforcing `owner` or `admin` role.
#[derive(Debug, Clone)]
pub struct AdminUser(pub AuthUser);

pub struct AuthError {
    pub status: StatusCode,
    pub message: &'static str,
}

impl IntoResponse for AuthError {
    fn into_response(self) -> Response {
        (
            self.status,
            Json(serde_json::json!({ "error": self.message })),
        )
            .into_response()
    }
}

impl FromRequestParts<AppState> for AuthUser {
    type Rejection = AuthError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let (token, from_cookie) = extract_token(parts).ok_or(AuthError {
            status: StatusCode::UNAUTHORIZED,
            message: "unauthorized",
        })?;

        let token_hash = hash_token(&token);
        let now = now_unix();

        struct SessionRow {
            id: String,
            username: String,
            role: String,
            kind: String,
            label: Option<String>,
            expires_at: Option<i64>,
            disabled_at: Option<i64>,
        }

        let result = state
            .db
            .with_conn(|c| {
                let row: Option<SessionRow> = c
                    .query_row(
                        "SELECT u.id, u.username, u.role, s.kind, s.label, s.expires_at, u.disabled_at
                         FROM sessions s
                         JOIN users u ON u.id = s.user_id
                         WHERE s.token_hash = ?1",
                        params![token_hash],
                        |r| {
                            Ok(SessionRow {
                                id: r.get(0)?,
                                username: r.get(1)?,
                                role: r.get(2)?,
                                kind: r.get(3)?,
                                label: r.get(4)?,
                                expires_at: r.get(5)?,
                                disabled_at: r.get(6)?,
                            })
                        },
                    )
                    .optional()?;

                let Some(SessionRow {
                    id,
                    username,
                    role,
                    kind,
                    label,
                    expires_at,
                    disabled_at,
                }) = row
                else {
                    return Ok(None);
                };
                if disabled_at.is_some() {
                    return Ok(None);
                }
                if let Some(exp) = expires_at
                    && exp < now
                {
                    let _ = c.execute(
                        "DELETE FROM sessions WHERE token_hash = ?1",
                        params![token_hash],
                    );
                    return Ok(None);
                }

                let is_short_lived_callback =
                    label.as_deref() == Some(IMPORTER_CALLBACK_LABEL);
                let mut slid_cookie = false;

                // Slide expiration for cookie/bearer sessions; keep API keys non-expiring
                // and importer callback tokens strictly fixed-TTL.
                if kind == "api_key" || is_short_lived_callback {
                    let _ = c.execute(
                        "UPDATE sessions SET last_used_at = ?1 WHERE token_hash = ?2",
                        params![now, token_hash],
                    );
                } else {
                    let new_exp = now + SESSION_TTL_SECS;
                    let _ = c.execute(
                        "UPDATE sessions SET last_used_at = ?1, expires_at = ?2 WHERE token_hash = ?3",
                        params![now, new_exp, token_hash],
                    );
                    if from_cookie && kind == "cookie" {
                        slid_cookie = true;
                    }
                }

                Ok(Some((
                    AuthUser {
                        id,
                        username,
                        role,
                        session_hash: token_hash.clone(),
                    },
                    slid_cookie,
                )))
            })
            .map_err(|_| AuthError {
                status: StatusCode::INTERNAL_SERVER_ERROR,
                message: "auth_db_error",
            })?;

        let Some((user, slid_cookie)) = result else {
            return Err(AuthError {
                status: StatusCode::UNAUTHORIZED,
                message: "unauthorized",
            });
        };

        if slid_cookie
            && let Some(slot) = parts.extensions.get::<SlidingCookieSlot>()
            && let Ok(mut guard) = slot.0.lock()
        {
            *guard = Some(token);
        }

        Ok(user)
    }
}

impl FromRequestParts<AppState> for AdminUser {
    type Rejection = AuthError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let user = AuthUser::from_request_parts(parts, state).await?;
        if !user.is_admin() {
            return Err(AuthError {
                status: StatusCode::FORBIDDEN,
                message: "admin_required",
            });
        }
        Ok(AdminUser(user))
    }
}

fn extract_token(parts: &Parts) -> Option<(String, bool)> {
    if let Some(auth_hdr) = parts.headers.get(header::AUTHORIZATION)
        && let Ok(val) = auth_hdr.to_str()
        && let Some(token) = val
            .strip_prefix("Bearer ")
            .or_else(|| val.strip_prefix("bearer "))
    {
        let trimmed = token.trim();
        if !trimmed.is_empty() {
            return Some((trimmed.to_string(), false));
        }
    }

    if let Some(cookie_hdr) = parts.headers.get(header::COOKIE)
        && let Ok(cookies) = cookie_hdr.to_str()
    {
        for part in cookies.split(';') {
            let trimmed = part.trim();
            if let Some((k, v)) = trimmed.split_once('=')
                && k.trim() == SESSION_COOKIE_NAME
                && !v.trim().is_empty()
            {
                return Some((v.trim().to_string(), true));
            }
        }
    }

    None
}

/// Middleware that refreshes the browser's `onritsu_session` cookie `Max-Age` whenever
/// a cookie-authenticated request succeeds and the handler did not already set a cookie.
pub async fn sliding_cookie_middleware(
    mut req: axum::extract::Request,
    next: axum::middleware::Next,
) -> Response {
    let secure = is_secure_request(req.headers());
    let slot = SlidingCookieSlot::default();
    req.extensions_mut().insert(slot.clone());

    let mut res = next.run(req).await;
    if res.status().is_success()
        && !res.headers().contains_key(header::SET_COOKIE)
        && let Ok(mut guard) = slot.0.lock()
        && let Some(raw_token) = guard.take()
        && let Ok(val) =
            axum::http::HeaderValue::from_str(&session_cookie_header_secure(&raw_token, secure))
    {
        res.headers_mut().append(header::SET_COOKIE, val);
    }
    res
}

pub fn hash_password(password: &str) -> anyhow::Result<String> {
    let salt = SaltString::generate(&mut OsRng);
    let hash = Argon2::default()
        .hash_password(password.as_bytes(), &salt)
        .map_err(|e| anyhow::anyhow!("password hashing failed: {e}"))?;
    Ok(hash.to_string())
}

pub fn verify_password(password: &str, stored_hash: &str) -> bool {
    let Ok(parsed) = PasswordHash::new(stored_hash) else {
        return false;
    };
    Argon2::default()
        .verify_password(password.as_bytes(), &parsed)
        .is_ok()
}

pub fn generate_token(prefix: &str) -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    format!("{prefix}_{}", hex::encode(bytes))
}

pub fn hash_token(token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(token.as_bytes());
    hex::encode(hasher.finalize())
}

pub fn create_session(
    db: &Database,
    user_id: &str,
    kind: &str,
    label: Option<&str>,
) -> rusqlite::Result<(String, String)> {
    let prefix = match kind {
        "api_key" => "onr_key",
        "bearer" => "onr_tok",
        _ => "onr_ses",
    };
    let raw = generate_token(prefix);
    let token_hash = hash_token(&raw);
    let now = now_unix();
    let expires_at = if kind == "api_key" {
        None
    } else {
        Some(now + SESSION_TTL_SECS)
    };

    db.with_conn(|c| {
        let _ = c.execute(
            "DELETE FROM sessions WHERE expires_at IS NOT NULL AND expires_at < ?1",
            params![now],
        );
        c.execute(
            "INSERT INTO sessions (token_hash, user_id, kind, label, created_at, last_used_at, expires_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![token_hash, user_id, kind, label, now, now, expires_at],
        )
    })?;

    Ok((raw, token_hash))
}

/// Creates a short-lived, non-sliding bearer token scoped for sidecar importer callbacks.
pub fn create_short_lived_callback_token(
    db: &Database,
    user_id: &str,
    ttl_secs: i64,
) -> rusqlite::Result<(String, String)> {
    let raw = generate_token("onr_cb");
    let token_hash = hash_token(&raw);
    let now = now_unix();
    let expires_at = now + ttl_secs.max(1);

    db.with_conn(|c| {
        let _ = c.execute(
            "DELETE FROM sessions WHERE expires_at IS NOT NULL AND expires_at < ?1",
            params![now],
        );
        c.execute(
            "INSERT INTO sessions (token_hash, user_id, kind, label, created_at, last_used_at, expires_at)
             VALUES (?1, ?2, 'bearer', ?3, ?4, ?4, ?5)",
            params![token_hash, user_id, IMPORTER_CALLBACK_LABEL, now, expires_at],
        )
    })?;

    Ok((raw, token_hash))
}

pub fn session_cookie_header(raw_token: &str) -> String {
    session_cookie_header_secure(raw_token, false)
}

pub fn session_cookie_header_secure(raw_token: &str, secure: bool) -> String {
    let secure_flag = if secure { "; Secure" } else { "" };
    format!(
        "{SESSION_COOKIE_NAME}={raw_token}; HttpOnly; SameSite=Lax; Path=/; Max-Age={SESSION_TTL_SECS}{secure_flag}"
    )
}

pub fn clear_session_cookie_header() -> String {
    clear_session_cookie_header_secure(false)
}

pub fn clear_session_cookie_header_secure(secure: bool) -> String {
    let secure_flag = if secure { "; Secure" } else { "" };
    format!("{SESSION_COOKIE_NAME}=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0{secure_flag}")
}

pub fn is_secure_request(headers: &axum::http::HeaderMap) -> bool {
    headers
        .get("x-forwarded-proto")
        .and_then(|value| value.to_str().ok())
        .is_some_and(|proto| proto.split(',').next().unwrap_or("").trim().eq_ignore_ascii_case("https"))
}

/// Checks whether `track_id` exists in a library readable by `user_id`.
/// Must be called on an existing connection lock.
pub fn track_accessible_with_conn(
    c: &rusqlite::Connection,
    user_id: &str,
    track_id: &str,
) -> rusqlite::Result<bool> {
    let found: Option<i64> = c
        .query_row(
            "SELECT 1 FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1
               AND (l.is_shared = 1
                    OR l.owner_user_id = ?2
                    OR EXISTS (
                        SELECT 1 FROM library_members lm
                        WHERE lm.library_id = l.id AND lm.user_id = ?2
                    ))",
            params![track_id, user_id],
            |r| r.get(0),
        )
        .optional()?;
    Ok(found.is_some())
}

/// Returns all library IDs readable by `user`: shared libraries, libraries owned by `user`,
/// and libraries explicitly shared via `library_members`.
pub fn accessible_library_ids(db: &Database, user: &AuthUser) -> rusqlite::Result<Vec<String>> {
    db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT l.id
             FROM libraries l
             WHERE l.is_shared = 1
                OR l.owner_user_id = ?1
                OR EXISTS (
                    SELECT 1 FROM library_members lm
                    WHERE lm.library_id = l.id AND lm.user_id = ?1
                )
             ORDER BY l.created_at ASC",
        )?;
        let rows = stmt.query_map(params![user.id], |r| r.get(0))?;
        rows.collect()
    })
}

pub fn user_can_access_library(db: &Database, user: &AuthUser, library_id: &str) -> rusqlite::Result<bool> {
    db.with_conn(|c| {
        let found: Option<i64> = c
            .query_row(
                "SELECT 1 FROM libraries l
                 WHERE l.id = ?1
                   AND (l.is_shared = 1
                        OR l.owner_user_id = ?2
                        OR EXISTS (
                            SELECT 1 FROM library_members lm
                            WHERE lm.library_id = l.id AND lm.user_id = ?2
                        ))",
                params![library_id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        Ok(found.is_some())
    })
}

pub fn user_can_write_library(db: &Database, user: &AuthUser, library_id: &str) -> rusqlite::Result<bool> {
    let is_admin = user.is_admin();
    db.with_conn(|c| {
        let sql = if is_admin {
            "SELECT 1 FROM libraries l
             WHERE l.id = ?1
               AND (l.is_shared = 1
                    OR l.owner_user_id IS NULL
                    OR l.owner_user_id = ?2
                    OR EXISTS (
                        SELECT 1 FROM library_members lm
                        WHERE lm.library_id = l.id AND lm.user_id = ?2 AND lm.permission = 'write'
                    ))"
        } else {
            "SELECT 1 FROM libraries l
             WHERE l.id = ?1
               AND (l.owner_user_id = ?2
                    OR EXISTS (
                        SELECT 1 FROM library_members lm
                        WHERE lm.library_id = l.id AND lm.user_id = ?2 AND lm.permission = 'write'
                    ))"
        };
        let found: Option<i64> = c
            .query_row(sql, params![library_id, user.id], |r| r.get(0))
            .optional()?;
        Ok(found.is_some())
    })
}

pub fn user_can_manage_library(db: &Database, user: &AuthUser, library_id: &str) -> rusqlite::Result<bool> {
    let is_admin = user.is_admin();
    db.with_conn(|c| {
        let found: Option<i64> = c
            .query_row(
                "SELECT 1 FROM libraries l
                 WHERE l.id = ?1
                   AND (l.owner_user_id = ?2
                        OR (?3 AND (l.is_shared = 1 OR l.owner_user_id IS NULL)))",
                params![library_id, user.id, is_admin],
                |r| r.get(0),
            )
            .optional()?;
        Ok(found.is_some())
    })
}

/// Serialized brute-force login tracker: 5 failed attempts -> 5m lockout,
/// doubling per consecutive lockout up to 15m cap.
#[derive(Clone, Default)]
pub struct LoginGuard {
    state: Arc<Mutex<HashMap<String, LockState>>>,
}

#[derive(Default)]
struct LockState {
    consecutive_failures: u32,
    lockout_strikes: u32,
    locked_until: i64,
    last_failure_at: i64,
}

impl LoginGuard {
    pub fn check_locked(&self, key: &str) -> Option<i64> {
        let now = now_unix();
        let guard = self.state.lock().expect("login guard poisoned");
        let entry = guard.get(&key.to_ascii_lowercase())?;
        if entry.locked_until > now {
            Some(entry.locked_until - now)
        } else {
            None
        }
    }

    pub fn record_failure(&self, key: &str) -> Option<i64> {
        let now = now_unix();
        let mut guard = self.state.lock().expect("login guard poisoned");
        if guard.len() > 4096 {
            guard.retain(|_, state| {
                state.locked_until > now || state.last_failure_at >= now - 3600
            });
        }
        let entry = guard.entry(key.to_ascii_lowercase()).or_default();
        entry.last_failure_at = now;
        entry.consecutive_failures += 1;
        if entry.consecutive_failures >= 5 {
            entry.consecutive_failures = 0;
            entry.lockout_strikes += 1;
            let mins = (5i64 * (1i64 << (entry.lockout_strikes - 1).min(2))).min(15);
            entry.locked_until = now + mins * 60;
            Some(mins * 60)
        } else {
            None
        }
    }

    pub fn record_success(&self, key: &str) {
        let mut guard = self.state.lock().expect("login guard poisoned");
        guard.remove(&key.to_ascii_lowercase());
    }
}
