use crate::AppState;
use crate::auth::{
    AdminUser, AuthUser, clear_session_cookie_header_secure, create_session, generate_token,
    hash_password, hash_token, is_secure_request, session_cookie_header_secure, verify_password,
};
use crate::db::escape_like;
use crate::library::{create_library, now_unix, scan_library};
use axum::extract::{Path, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use uuid::Uuid;

#[derive(Deserialize)]
pub struct SetupRequest {
    pub username: String,
    pub password: String,
    pub library_name: Option<String>,
    pub library_path: Option<String>,
    #[serde(default)]
    pub mode: Option<String>,
}

#[derive(Deserialize)]
pub struct LoginRequest {
    pub username: String,
    pub password: String,
    #[serde(default)]
    pub mode: Option<String>,
}

#[derive(Deserialize)]
pub struct RegisterRequest {
    pub invite_code: String,
    pub username: String,
    pub password: String,
    #[serde(default)]
    pub mode: Option<String>,
}

#[derive(Deserialize)]
pub struct CreateApiKeyRequest {
    pub label: String,
}

#[derive(Serialize)]
pub struct ApiKeyInfo {
    pub id: String,
    pub label: String,
    pub created_at: i64,
    pub last_used_at: i64,
}

#[derive(Deserialize)]
pub struct CreateInviteRequest {
    #[serde(default = "default_member_role")]
    pub role: String,
    #[serde(default = "default_max_uses")]
    pub max_uses: i64,
    pub expires_in_hours: Option<i64>,
}

fn default_member_role() -> String {
    "member".to_string()
}

fn default_max_uses() -> i64 {
    1
}

#[derive(Serialize)]
pub struct InviteInfo {
    pub id: String,
    pub role: String,
    pub max_uses: i64,
    pub uses: i64,
    pub expires_at: Option<i64>,
    pub created_at: i64,
}

#[derive(Serialize)]
pub struct UserSummary {
    pub id: String,
    pub username: String,
    pub role: String,
    pub created_at: i64,
    pub disabled: bool,
}

fn validate_credentials(username: &str, password: &str) -> Result<String, &'static str> {
    let trimmed = username.trim();
    if trimmed.len() < 2 || trimmed.len() > 48 {
        return Err("username must be 2 to 48 characters");
    }
    if !trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'))
    {
        return Err("username may only contain letters, numbers, _, -, and .");
    }
    if password.len() < 8 {
        return Err("password must be at least 8 characters");
    }
    Ok(trimmed.to_string())
}

pub async fn setup_status(State(state): State<AppState>) -> impl IntoResponse {
    let users = match state.db.user_count() {
        Ok(n) => n,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    };
    let has_libraries: bool = state
        .db
        .with_conn(|c| c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get::<_, i64>(0)))
        .unwrap_or(0)
        > 0;
    let default_music_dir = if has_libraries {
        None
    } else {
        state
            .config
            .default_music_dir
            .as_ref()
            .map(|p| p.to_string_lossy().to_string())
    };

    (
        StatusCode::OK,
        Json(serde_json::json!({
            "setup_required": users == 0,
            "default_music_dir": default_music_dir,
        })),
    )
        .into_response()
}

pub async fn post_setup(
    State(state): State<AppState>,
    request_headers: HeaderMap,
    Json(body): Json<SetupRequest>,
) -> impl IntoResponse {
    // Reject repeat setup before spending Argon2 work on it.
    match state.db.user_count() {
        Ok(count) if count > 0 => {
            return (
                StatusCode::CONFLICT,
                Json(serde_json::json!({ "error": "setup_already_completed" })),
            )
                .into_response();
        }
        Ok(_) => {}
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    }

    let username = match validate_credentials(&body.username, &body.password) {
        Ok(u) => u,
        Err(msg) => {
            return (StatusCode::BAD_REQUEST, Json(serde_json::json!({ "error": msg })))
                .into_response();
        }
    };

    let password = body.password;
    let password_hash = match tokio::task::spawn_blocking(move || hash_password(&password)).await {
        Ok(Ok(h)) => h,
        _ => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "password_hash_failed" })),
            )
                .into_response();
        }
    };

    let user_id = Uuid::now_v7().to_string();
    let ts = now_unix();

    let created = state.db.with_conn(|c| {
        let count: i64 = c.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))?;
        if count > 0 {
            return Ok(false);
        }
        c.execute(
            "INSERT INTO users (id, username, password_hash, role, created_at)
             VALUES (?1, ?2, ?3, 'owner', ?4)",
            params![user_id, username, password_hash, ts],
        )?;
        Ok(true)
    });

    match created {
        Ok(false) => {
            return (
                StatusCode::CONFLICT,
                Json(serde_json::json!({ "error": "setup_already_completed" })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
        Ok(true) => {}
    }

    // Optionally create & scan initial shared library if provided (or claim an existing auto-registered one).
    if let Some(lib_path) = body.library_path.filter(|s| !s.trim().is_empty()) {
        let db = state.db.clone();
        let cache = state.config.cache_dir();
        let lib_name = body
            .library_name
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "Music".to_string());
        let owner_id = user_id.clone();
        let path = PathBuf::from(lib_path.trim());
        let _ = tokio::task::spawn_blocking(move || {
            if let Ok(canonical) = std::fs::canonicalize(&path) {
                let path_str = canonical.to_string_lossy().to_string();
                let claimed = db
                    .with_conn(|c| {
                        c.execute(
                            "UPDATE libraries SET name = ?1, owner_user_id = ?2 WHERE root_path = ?3",
                            params![lib_name, owner_id, path_str],
                        )
                    })
                    .unwrap_or(0);
                if claimed > 0 {
                    return;
                }
            }
            if let Ok(lib) = create_library(&db, &lib_name, &path, Some(&owner_id), true) {
                let _ = scan_library(&db, &cache, &lib.id);
            }
        })
        .await;
    }

    let mode = body.mode.as_deref().unwrap_or("cookie");
    let kind = if mode == "bearer" { "bearer" } else { "cookie" };
    let Ok((raw_token, _)) = create_session(&state.db, &user_id, kind, Some("initial-setup"))
    else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };

    let mut headers = HeaderMap::new();
    let mut payload = serde_json::json!({
        "user": { "id": user_id, "username": username, "role": "owner" }
    });
    if kind == "bearer" {
        payload["token"] = serde_json::json!(raw_token);
    } else if let Ok(val) = HeaderValue::from_str(&session_cookie_header_secure(
        &raw_token,
        is_secure_request(&request_headers),
    )) {
        headers.insert(header::SET_COOKIE, val);
    }

    (StatusCode::CREATED, headers, Json(payload)).into_response()
}

fn dummy_password_hash() -> &'static str {
    static HASH: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    HASH.get_or_init(|| hash_password("onritsu-dummy-password").unwrap_or_default())
}

pub async fn post_login(
    State(state): State<AppState>,
    request_headers: HeaderMap,
    Json(body): Json<LoginRequest>,
) -> impl IntoResponse {
    let username = body.username.trim().to_string();
    if username.is_empty() || body.password.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "username and password are required" })),
        )
            .into_response();
    }

    if let Some(retry_after) = state.login_guard.check_locked(&username) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(serde_json::json!({
                "error": "too_many_attempts",
                "retry_after_secs": retry_after
            })),
        )
            .into_response();
    }

    let user_row: Option<(String, String, String, String, Option<i64>)> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT id, username, role, password_hash, disabled_at FROM users WHERE username = ?1",
            params![username],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()
    }) {
        Ok(r) => r,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    };

    let Some((user_id, actual_username, role, stored_hash, disabled_at)) = user_row else {
        // Burn the same Argon2 work as a real account to avoid username timing enumeration.
        let password = body.password;
        let _ = tokio::task::spawn_blocking(move || {
            verify_password(&password, dummy_password_hash())
        })
        .await;
        state.login_guard.record_failure(&username);
        return (
            StatusCode::UNAUTHORIZED,
            Json(serde_json::json!({ "error": "invalid_credentials" })),
        )
            .into_response();
    };

    let password = body.password;
    let valid = tokio::task::spawn_blocking(move || verify_password(&password, &stored_hash))
        .await
        .unwrap_or(false);

    if !valid {
        let locked = state.login_guard.record_failure(&username);
        if let Some(retry_after) = locked {
            return (
                StatusCode::TOO_MANY_REQUESTS,
                Json(serde_json::json!({
                    "error": "too_many_attempts",
                    "retry_after_secs": retry_after
                })),
            )
                .into_response();
        }
        return (
            StatusCode::UNAUTHORIZED,
            Json(serde_json::json!({ "error": "invalid_credentials" })),
        )
            .into_response();
    }

    if disabled_at.is_some() {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "account_disabled" })),
        )
            .into_response();
    }

    state.login_guard.record_success(&username);

    let mode = body.mode.as_deref().unwrap_or("cookie");
    let kind = if mode == "bearer" { "bearer" } else { "cookie" };
    let Ok((raw_token, _)) = create_session(&state.db, &user_id, kind, None) else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };

    let mut headers = HeaderMap::new();
    let mut payload = serde_json::json!({
        "user": { "id": user_id, "username": actual_username, "role": role }
    });
    if kind == "bearer" {
        payload["token"] = serde_json::json!(raw_token);
    } else if let Ok(val) = HeaderValue::from_str(&session_cookie_header_secure(
        &raw_token,
        is_secure_request(&request_headers),
    )) {
        headers.insert(header::SET_COOKIE, val);
    }

    (StatusCode::OK, headers, Json(payload)).into_response()
}

pub async fn post_logout(
    State(state): State<AppState>,
    request_headers: HeaderMap,
    user: AuthUser,
) -> impl IntoResponse {
    let _ = state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM sessions WHERE token_hash = ?1",
            params![user.session_hash],
        )
    });
    let mut headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(&clear_session_cookie_header_secure(
        is_secure_request(&request_headers),
    )) {
        headers.insert(header::SET_COOKIE, val);
    }
    (StatusCode::NO_CONTENT, headers).into_response()
}

pub async fn get_me(user: AuthUser) -> impl IntoResponse {
    (StatusCode::OK, Json(serde_json::json!({ "user": user })))
}

pub async fn post_register(
    State(state): State<AppState>,
    request_headers: HeaderMap,
    Json(body): Json<RegisterRequest>,
) -> impl IntoResponse {
    let username = match validate_credentials(&body.username, &body.password) {
        Ok(u) => u,
        Err(msg) => {
            return (StatusCode::BAD_REQUEST, Json(serde_json::json!({ "error": msg })))
                .into_response();
        }
    };

    let code_hash = hash_token(body.invite_code.trim());
    let now = now_unix();

    let invite: Option<(String, i64, i64, Option<i64>)> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT role, max_uses, uses, expires_at FROM invites WHERE code_hash = ?1",
            params![code_hash],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()
    }) {
        Ok(r) => r,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    };

    let Some((role, max_uses, uses, expires_at)) = invite else {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "invalid_invite" })),
        )
            .into_response();
    };

    if uses >= max_uses || expires_at.is_some_and(|exp| exp < now) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "invite_expired_or_used" })),
        )
            .into_response();
    }

    let password = body.password;
    let password_hash = match tokio::task::spawn_blocking(move || hash_password(&password)).await {
        Ok(Ok(h)) => h,
        _ => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let user_id = Uuid::now_v7().to_string();
    let tx_res = state.db.with_conn(|c| {
        let updated = c.execute(
            "UPDATE invites SET uses = uses + 1
             WHERE code_hash = ?1 AND uses < max_uses
               AND (expires_at IS NULL OR expires_at >= ?2)",
            params![code_hash, now],
        )?;
        if updated == 0 {
            return Ok(Err("invite_expired_or_used"));
        }
        match c.execute(
            "INSERT INTO users (id, username, password_hash, role, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![user_id, username, password_hash, role, now],
        ) {
            Ok(_) => Ok(Ok(())),
            Err(rusqlite::Error::SqliteFailure(_, Some(ref msg))) if msg.contains("UNIQUE") => {
                // Roll back invite use count on username collision.
                let _ = c.execute(
                    "UPDATE invites SET uses = MAX(0, uses - 1) WHERE code_hash = ?1",
                    params![code_hash],
                );
                Ok(Err("username_taken"))
            }
            Err(e) => Err(e),
        }
    });

    match tx_res {
        Ok(Ok(())) => {}
        Ok(Err(code)) => {
            return (
                StatusCode::CONFLICT,
                Json(serde_json::json!({ "error": code })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    }

    let mode = body.mode.as_deref().unwrap_or("cookie");
    let kind = if mode == "bearer" { "bearer" } else { "cookie" };
    let Ok((raw_token, _)) = create_session(&state.db, &user_id, kind, None) else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };

    let mut headers = HeaderMap::new();
    let mut payload = serde_json::json!({
        "user": { "id": user_id, "username": username, "role": role }
    });
    if kind == "bearer" {
        payload["token"] = serde_json::json!(raw_token);
    } else if let Ok(val) = HeaderValue::from_str(&session_cookie_header_secure(
        &raw_token,
        is_secure_request(&request_headers),
    )) {
        headers.insert(header::SET_COOKIE, val);
    }

    (StatusCode::CREATED, headers, Json(payload)).into_response()
}

pub async fn list_api_keys(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT token_hash, COALESCE(label, 'API Key'), created_at, last_used_at
             FROM sessions
             WHERE user_id = ?1 AND kind = 'api_key'
             ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![user.id], |r| {
            let full_hash: String = r.get(0)?;
            Ok(ApiKeyInfo {
                id: full_hash.chars().take(16).collect(),
                label: r.get(1)?,
                created_at: r.get(2)?,
                last_used_at: r.get(3)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(keys) => (StatusCode::OK, Json(serde_json::json!({ "api_keys": keys }))).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn create_api_key(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreateApiKeyRequest>,
) -> impl IntoResponse {
    let label = body.label.trim();
    if label.is_empty() || label.len() > 64 {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "label must be 1 to 64 characters" })),
        )
            .into_response();
    }

    match create_session(&state.db, &user.id, "api_key", Some(label)) {
        Ok((raw_key, hash)) => (
            StatusCode::CREATED,
            Json(serde_json::json!({
                "id": &hash[..16],
                "label": label,
                "token": raw_key,
            })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn revoke_api_key(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id_prefix): Path<String>,
) -> impl IntoResponse {
    if id_prefix.len() < 8 || !id_prefix.chars().all(|c| c.is_ascii_hexdigit()) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let pattern = format!("{}%", escape_like(&id_prefix));
    let res = state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM sessions
             WHERE user_id = ?1 AND kind = 'api_key' AND token_hash LIKE ?2 ESCAPE '\\'",
            params![user.id, pattern],
        )
    });
    match res {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn list_invites(
    State(state): State<AppState>,
    AdminUser(_admin): AdminUser,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT code_hash, role, max_uses, uses, expires_at, created_at
             FROM invites ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map([], |r| {
            let hash: String = r.get(0)?;
            Ok(InviteInfo {
                id: hash.chars().take(16).collect(),
                role: r.get(1)?,
                max_uses: r.get(2)?,
                uses: r.get(3)?,
                expires_at: r.get(4)?,
                created_at: r.get(5)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(invites) => (StatusCode::OK, Json(serde_json::json!({ "invites": invites }))).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn create_invite(
    State(state): State<AppState>,
    AdminUser(admin): AdminUser,
    Json(body): Json<CreateInviteRequest>,
) -> impl IntoResponse {
    let role = if body.role == "admin" { "admin" } else { "member" };
    let max_uses = body.max_uses.clamp(1, 100);
    let now = now_unix();
    let expires_at = body
        .expires_in_hours
        .filter(|&h| h > 0)
        .map(|h| now + h.min(24 * 365) * 3600);

    let code = generate_token("onr_inv");
    let code_hash = hash_token(&code);

    let res = state.db.with_conn(|c| {
        c.execute(
            "INSERT INTO invites (code_hash, created_by, role, max_uses, uses, expires_at, created_at)
             VALUES (?1, ?2, ?3, ?4, 0, ?5, ?6)",
            params![code_hash, admin.id, role, max_uses, expires_at, now],
        )
    });

    match res {
        Ok(_) => (
            StatusCode::CREATED,
            Json(serde_json::json!({
                "id": &code_hash[..16],
                "code": code,
                "role": role,
                "max_uses": max_uses,
                "expires_at": expires_at,
            })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn delete_invite(
    State(state): State<AppState>,
    AdminUser(_admin): AdminUser,
    Path(id_prefix): Path<String>,
) -> impl IntoResponse {
    if id_prefix.len() < 8 || !id_prefix.chars().all(|c| c.is_ascii_hexdigit()) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let pattern = format!("{}%", escape_like(&id_prefix));
    let res = state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM invites WHERE code_hash LIKE ?1 ESCAPE '\\'",
            params![pattern],
        )
    });
    match res {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn list_users(
    State(state): State<AppState>,
    AdminUser(_admin): AdminUser,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT id, username, role, created_at, disabled_at FROM users ORDER BY created_at ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(UserSummary {
                id: r.get(0)?,
                username: r.get(1)?,
                role: r.get(2)?,
                created_at: r.get(3)?,
                disabled: r.get::<_, Option<i64>>(4)?.is_some(),
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(users) => (StatusCode::OK, Json(serde_json::json!({ "users": users }))).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}
