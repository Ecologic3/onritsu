use crate::AppState;
use crate::config::Config;
use crate::db::Database;
use crate::library::now_unix;
use argon2::password_hash::SaltString;
use argon2::{Argon2, PasswordHash, PasswordHasher, PasswordVerifier};
use axum::extract::{ConnectInfo, FromRequestParts, MatchedPath, RawPathParams};
use axum::http::request::Parts;
use axum::http::uri::Authority;
use axum::http::{HeaderMap, Method, StatusCode, Uri, header};
use axum::response::{IntoResponse, Response};
use axum::Json;
use md5::Md5;
use rand::RngCore;
use rand::rngs::OsRng;
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;
use tokio::sync::Semaphore;

pub const SESSION_COOKIE_NAME: &str = "onritsu_session";
pub const SESSION_TTL_SECS: i64 = 30 * 24 * 3600; // 30-day sliding session
pub const IMPORTER_CALLBACK_LABEL: &str = "importer_callback";
pub const IMPORTER_CALLBACK_TTL_SECS: i64 = 24 * 3600; // 24-hour non-sliding callback token
/// `last_used_at` and the sliding expiry are written at most this often per session.
const SESSION_TOUCH_INTERVAL_SECS: u64 = 5 * 60;
const SESSION_CLEANUP_INTERVAL: Duration = Duration::from_secs(3600);

pub const SCOPE_FULL: &str = "full";
/// API key that can only read `GET /now-playing`.
pub const SCOPE_NOW_PLAYING: &str = "now_playing";
/// Importer callback token that can only upload to `sessions.scope_library_id`.
pub const SCOPE_UPLOAD: &str = "upload";
/// API key for apps of the Subsonic API, which can only use `/rest`.
pub const SCOPE_SUBSONIC: &str = "subsonic";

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
        if from_cookie && !parts.method.is_safe() && is_foreign_origin(&parts.headers, &state.config) {
            return Err(AuthError {
                status: StatusCode::FORBIDDEN,
                message: "foreign_origin",
            });
        }

        let token_hash = hash_token(&token);
        let now = now_unix();

        struct SessionRow {
            id: String,
            username: String,
            role: String,
            kind: String,
            label: Option<String>,
            last_used_at: i64,
            expires_at: Option<i64>,
            disabled_at: Option<i64>,
            scope: String,
            scope_library_id: Option<String>,
        }

        let result = state
            .db
            .with_conn(|c| {
                let row: Option<SessionRow> = c
                    .query_row(
                        "SELECT u.id, u.username, u.role, s.kind, s.label, s.last_used_at, s.expires_at,
                                u.disabled_at, s.scope, s.scope_library_id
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
                                last_used_at: r.get(5)?,
                                expires_at: r.get(6)?,
                                disabled_at: r.get(7)?,
                                scope: r.get(8)?,
                                scope_library_id: r.get(9)?,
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
                    last_used_at,
                    expires_at,
                    disabled_at,
                    scope,
                    scope_library_id,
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

                // Slide expiration for cookie/bearer sessions; keep API keys non-expiring
                // and importer callback tokens strictly fixed-TTL.
                let slides = kind != "api_key"
                    && scope == SCOPE_FULL
                    && label.as_deref() != Some(IMPORTER_CALLBACK_LABEL);
                if now.abs_diff(last_used_at) >= SESSION_TOUCH_INTERVAL_SECS {
                    let new_exp = if slides { Some(now + SESSION_TTL_SECS) } else { expires_at };
                    let _ = c.execute(
                        "UPDATE sessions SET last_used_at = ?1, expires_at = ?2 WHERE token_hash = ?3",
                        params![now, new_exp, token_hash],
                    );
                }
                let slid_cookie = slides && from_cookie && kind == "cookie";

                Ok(Some((
                    AuthUser {
                        id,
                        username,
                        role,
                        session_hash: token_hash.clone(),
                    },
                    slid_cookie,
                    scope,
                    scope_library_id,
                )))
            })
            .map_err(|err| {
                tracing::error!("session lookup error: {err}");
                AuthError {
                    status: StatusCode::INTERNAL_SERVER_ERROR,
                    message: "internal_error",
                }
            })?;

        let Some((user, slid_cookie, scope, scope_library_id)) = result else {
            return Err(AuthError {
                status: StatusCode::UNAUTHORIZED,
                message: "unauthorized",
            });
        };

        if !scope_allows(parts, state, &scope, scope_library_id.as_deref()).await {
            return Err(AuthError {
                status: StatusCode::FORBIDDEN,
                message: "insufficient_scope",
            });
        }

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

/// Whether a token of `scope` may call the matched route. Lives in the `AuthUser` extractor so
/// every authenticated route is covered; unknown scopes are refused.
async fn scope_allows(
    parts: &mut Parts,
    state: &AppState,
    scope: &str,
    scope_library_id: Option<&str>,
) -> bool {
    if scope == SCOPE_FULL {
        return true;
    }
    let route = parts.extensions.get::<MatchedPath>().cloned();
    let route = route.as_ref().map(MatchedPath::as_str);
    match scope {
        SCOPE_NOW_PLAYING => parts.method == Method::GET && route == Some("/api/v1/now-playing"),
        SCOPE_UPLOAD => {
            parts.method == Method::POST
                && route == Some("/api/v1/libraries/{id}/upload")
                && RawPathParams::from_request_parts(parts, state)
                    .await
                    .is_ok_and(|p| p.iter().any(|(k, v)| k == "id" && Some(v) == scope_library_id))
        }
        _ => false,
    }
}

/// Address of the client: the socket peer, or the nearest untrusted hop in `X-Forwarded-For`
/// when the peer is a trusted proxy.
#[derive(Debug, Clone, Copy)]
pub struct ClientAddr {
    pub ip: IpAddr,
    /// The request came through a trusted proxy, so its other `X-Forwarded-*` headers count too.
    pub via_proxy: bool,
}

impl FromRequestParts<AppState> for ClientAddr {
    type Rejection = std::convert::Infallible;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        // Without a socket address (router called directly) nothing is trusted.
        let peer = parts
            .extensions
            .get::<ConnectInfo<SocketAddr>>()
            .map_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED), |info| info.0.ip().to_canonical());
        let via_proxy = state.config.is_trusted_proxy(peer);

        let mut ip = peer;
        let hops: Vec<&str> = parts
            .headers
            .get_all("x-forwarded-for")
            .iter()
            .filter_map(|v| v.to_str().ok())
            .flat_map(|v| v.split(','))
            .collect();
        for hop in hops.into_iter().rev() {
            if !state.config.is_trusted_proxy(ip) {
                break;
            }
            let Some(next) = parse_forwarded_hop(hop) else {
                break;
            };
            ip = next;
        }
        Ok(Self { ip, via_proxy })
    }
}

fn parse_forwarded_hop(raw: &str) -> Option<IpAddr> {
    let raw = raw.trim();
    raw.parse::<IpAddr>()
        .or_else(|_| raw.parse::<SocketAddr>().map(|a| a.ip()))
        .ok()
        .map(|ip| ip.to_canonical())
}

/// Whether a page of another origin made the request. The cookie is `SameSite`, so browsers keep it
/// from other sites, but not from other ports of this host and sibling domains.
///
/// In doubt the answer is no: refusing a write of the web app itself would be worse.
fn is_foreign_origin(headers: &HeaderMap, config: &Config) -> bool {
    let header = |name: &str| headers.get(name).map(|v| v.to_str().unwrap_or_default());
    // Everything but a browser leaves it out.
    let Some(origin) = header("origin") else {
        return false;
    };
    // Sent over HTTPS and to localhost. The browser compared the addresses it sees, whatever a proxy
    // makes of them.
    if let Some(site) = header("sec-fetch-site") {
        return !matches!(site, "same-origin" | "none");
    }

    let Some((scheme, address)) = origin.split_once("://") else {
        return true;
    };
    let Ok(page) = address.parse::<Authority>() else {
        return true;
    };
    let page_port = page.port_u16().unwrap_or(if scheme == "https" { 443 } else { 80 });
    // Some proxies pass the name on without the port.
    let is_page = |own: &Authority| {
        own.host().eq_ignore_ascii_case(page.host()) && own.port_u16().is_none_or(|port| port == page_port)
    };

    let host = header("host").and_then(|host| host.trim().parse::<Authority>().ok());
    // A page cannot add this header to a request for another origin, so it needs no trusted proxy.
    let forwarded = header("x-forwarded-host")
        .and_then(|hosts| hosts.split(',').next())
        .and_then(|host| host.trim().parse::<Authority>().ok());
    let public = config
        .public_url
        .as_deref()
        .and_then(|url| url.parse::<Uri>().ok())
        .and_then(|url| url.authority().cloned());
    if [&host, &forwarded, &public].into_iter().flatten().any(is_page) {
        return false;
    }
    // A proxy without settings puts the address it forwards to here, like 127.0.0.1 or a container
    // name. No page elsewhere shares a site with those, so it would have come without the cookie.
    let replaced = |host: &Authority| {
        let name = host.host().trim_matches(['[', ']']);
        (name.parse::<IpAddr>().is_ok() || !name.contains('.')) && !host.host().eq_ignore_ascii_case(page.host())
    };
    forwarded.is_some() || !host.as_ref().is_some_and(replaced)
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

/// One Argon2 hash takes about 19 MiB, so a flood of logins must queue instead of running at once.
const MAX_PARALLEL_HASHES: usize = 4;
static HASH_SLOTS: Semaphore = Semaphore::const_new(MAX_PARALLEL_HASHES);

/// Runs password work on a blocking thread once a slot is free. The slot is held until the work
/// ends, also when the request is dropped meanwhile.
async fn run_password_work<T: Send + 'static>(
    work: impl FnOnce() -> T + Send + 'static,
) -> anyhow::Result<T> {
    let slot = HASH_SLOTS.acquire().await?;
    Ok(tokio::task::spawn_blocking(move || {
        let _slot = slot;
        work()
    })
    .await?)
}

pub async fn hash_password_queued(password: String) -> anyhow::Result<String> {
    run_password_work(move || hash_password(&password)).await?
}

pub async fn verify_password_queued(password: String, stored_hash: String) -> anyhow::Result<bool> {
    run_password_work(move || verify_password(&password, &stored_hash)).await
}

/// Hash no password matches, with the parameters of `hash_password`: unknown usernames cost the
/// same Argon2 work as known ones.
pub const DUMMY_PASSWORD_HASH: &str =
    "$argon2id$v=19$m=19456,t=2,p=1$b25yaXRzdS1kdW1teS1zYQ$b25yaXRzdSBoYXMgbm8gc3VjaCB1c2VyIGFjY291bnQ";

pub fn generate_token(prefix: &str) -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    format!("{prefix}_{}", hex::encode(bytes))
}

/// Without the characters that look alike: 0 and o, 1 and l.
const TYPED_SECRET_ALPHABET: &[u8; 32] = b"23456789abcdefghijkmnpqrstuvwxyz";

/// A random secret that people type, like `x7kq2-m9fpa-3hdwe-zt4nc` (100 bits).
pub fn generate_typed_secret() -> String {
    let mut bytes = [0u8; 20];
    OsRng.fill_bytes(&mut bytes);
    let mut out = String::with_capacity(23);
    for (i, byte) in bytes.iter().enumerate() {
        if i > 0 && i % 5 == 0 {
            out.push('-');
        }
        out.push(char::from(TYPED_SECRET_ALPHABET[usize::from(byte % 32)]));
    }
    out
}

/// Gives an account a new random password and signs it out everywhere. API keys that open the library
/// go too, like after a password change.
pub fn reset_password(db: &Database, username: &str) -> anyhow::Result<String> {
    let user_id: Option<String> = db.with_conn(|c| {
        c.query_row(
            "SELECT id FROM users WHERE username = ?1",
            params![username.trim()],
            |r| r.get(0),
        )
        .optional()
    })?;
    let Some(user_id) = user_id else {
        let known = db.with_conn(|c| {
            c.prepare("SELECT username FROM users ORDER BY created_at")?
                .query_map([], |r| r.get::<_, String>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()
        })?;
        anyhow::ensure!(!known.is_empty(), "this server has no accounts yet");
        anyhow::bail!("no account '{username}', there are: {}", known.join(", "));
    };
    let password = generate_typed_secret();
    let password_hash = hash_password(&password)?;
    db.with_tx(|c| {
        c.execute(
            "UPDATE users SET password_hash = ?1 WHERE id = ?2",
            params![password_hash, user_id],
        )?;
        c.execute(
            "DELETE FROM sessions WHERE user_id = ?1 AND scope IN ('full', 'subsonic')",
            params![user_id],
        )
    })?;
    Ok(password)
}

pub fn hash_token(token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(token.as_bytes());
    hex::encode(hasher.finalize())
}

fn delete_expired_sessions(c: &rusqlite::Connection, now: i64) -> rusqlite::Result<usize> {
    c.execute(
        "DELETE FROM sessions WHERE expires_at IS NOT NULL AND expires_at < ?1",
        params![now],
    )
}

/// Removes expired sessions and callback tokens on startup and then hourly.
pub fn spawn_session_cleanup(db: Database) {
    tokio::spawn(async move {
        let mut ticks = tokio::time::interval(SESSION_CLEANUP_INTERVAL);
        loop {
            ticks.tick().await;
            if let Err(err) = db.with_conn(|c| delete_expired_sessions(c, now_unix())) {
                tracing::warn!("Session cleanup failed: {err}");
            }
        }
    });
}

struct NewSession<'a> {
    token: String,
    /// Stores the token as it is next to its hash.
    readable: bool,
    user_id: &'a str,
    kind: &'a str,
    label: Option<&'a str>,
    expires_at: Option<i64>,
    scope: &'a str,
    scope_library_id: Option<&'a str>,
}

fn insert_session(db: &Database, session: NewSession<'_>) -> rusqlite::Result<(String, String)> {
    let raw = session.token;
    let token_hash = hash_token(&raw);
    let now = now_unix();

    db.with_tx(|c| {
        delete_expired_sessions(c, now)?;
        c.execute(
            "INSERT INTO sessions (token_hash, user_id, kind, label, created_at, last_used_at, expires_at,
                                   scope, scope_library_id, secret)
             VALUES (?1, ?2, ?3, ?4, ?5, ?5, ?6, ?7, ?8, ?9)",
            params![
                token_hash,
                session.user_id,
                session.kind,
                session.label,
                now,
                session.expires_at,
                session.scope,
                session.scope_library_id,
                session.readable.then_some(&raw),
            ],
        )
    })?;

    Ok((raw, token_hash))
}

pub fn create_session(
    db: &Database,
    user_id: &str,
    kind: &str,
    label: Option<&str>,
) -> rusqlite::Result<(String, String)> {
    let prefix = match kind {
        "bearer" => "onr_tok",
        _ => "onr_ses",
    };
    insert_session(
        db,
        NewSession {
            token: generate_token(prefix),
            readable: false,
            user_id,
            kind,
            label,
            expires_at: Some(now_unix() + SESSION_TTL_SECS),
            scope: SCOPE_FULL,
            scope_library_id: None,
        },
    )
}

pub fn create_api_key_session(
    db: &Database,
    user_id: &str,
    label: &str,
    scope: &str,
) -> rusqlite::Result<(String, String)> {
    // The key for Subsonic apps is typed in on a phone or a car radio.
    let readable = scope == SCOPE_SUBSONIC;
    insert_session(
        db,
        NewSession {
            token: if readable { generate_typed_secret() } else { generate_token("onr_key") },
            readable,
            user_id,
            kind: "api_key",
            label: Some(label),
            expires_at: None,
            scope,
            scope_library_id: None,
        },
    )
}

/// Creates a non-sliding bearer token for sidecar importer callbacks that can only upload to
/// `library_id`.
pub fn create_importer_callback_token(
    db: &Database,
    user_id: &str,
    library_id: &str,
    ttl_secs: i64,
) -> rusqlite::Result<(String, String)> {
    insert_session(
        db,
        NewSession {
            token: generate_token("onr_cb"),
            readable: false,
            user_id,
            kind: "bearer",
            label: Some(IMPORTER_CALLBACK_LABEL),
            expires_at: Some(now_unix() + ttl_secs.max(1)),
            scope: SCOPE_UPLOAD,
            scope_library_id: Some(library_id),
        },
    )
}

/// How an app of the Subsonic API shows that it has a key.
pub enum SubsonicProof<'a> {
    Key(&'a str),
    /// The key in place of the password.
    Password { username: &'a str, password: &'a str },
    /// The MD5 hash of the key and a salt.
    Token { username: &'a str, token: &'a str, salt: &'a str },
}

/// Finds the account behind a Subsonic key. The password of the account is never accepted, because
/// these apps store and send what they are given.
pub fn subsonic_user(db: &Database, proof: &SubsonicProof<'_>) -> rusqlite::Result<Option<AuthUser>> {
    let (username, hash) = match proof {
        SubsonicProof::Key(key) => (None, Some(hash_token(key))),
        SubsonicProof::Password { username, password } => (Some(*username), Some(hash_token(password))),
        SubsonicProof::Token { username, .. } => (Some(*username), None),
    };
    let is_right = |secret: &str| match proof {
        SubsonicProof::Token { token, salt, .. } => {
            let mut hasher = Md5::new();
            hasher.update(secret.as_bytes());
            hasher.update(salt.as_bytes());
            hex::encode(hasher.finalize()).eq_ignore_ascii_case(token)
        }
        _ => true,
    };
    db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT u.id, u.username, u.role, s.token_hash, s.secret, s.last_used_at
             FROM sessions s
             JOIN users u ON u.id = s.user_id
             WHERE s.scope = 'subsonic' AND s.secret IS NOT NULL AND u.disabled_at IS NULL
               AND (?1 IS NULL OR u.username = ?1) AND (?2 IS NULL OR s.token_hash = ?2)",
        )?;
        let mut rows = stmt.query(params![username, hash])?;
        while let Some(r) = rows.next()? {
            if !is_right(&r.get::<_, String>(4)?) {
                continue;
            }
            let user = AuthUser { id: r.get(0)?, username: r.get(1)?, role: r.get(2)?, session_hash: r.get(3)? };
            let now = now_unix();
            if now.abs_diff(r.get(5)?) >= SESSION_TOUCH_INTERVAL_SECS {
                let sql = "UPDATE sessions SET last_used_at = ?1 WHERE token_hash = ?2";
                c.execute(sql, params![now, user.session_hash])?;
            }
            return Ok(Some(user));
        }
        Ok(None)
    })
}

pub fn delete_session(db: &Database, token_hash: &str) -> rusqlite::Result<usize> {
    db.with_conn(|c| c.execute("DELETE FROM sessions WHERE token_hash = ?1", params![token_hash]))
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

pub fn is_secure_request(headers: &HeaderMap) -> bool {
    headers
        .get("x-forwarded-proto")
        .and_then(|value| value.to_str().ok())
        .is_some_and(|proto| proto.split(',').next().unwrap_or("").trim().eq_ignore_ascii_case("https"))
}

/// Checks whether `track_id` exists in a library readable by `user_id`.
/// Must be called on an existing connection lock. Permission only: also true for rows with
/// `missing_since` set, so plays and favorites of a temporarily missing file are not lost.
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

/// Scan, upload, edit tags and delete tracks: the owner, `write` members, and admins for shared
/// or ownerless libraries.
pub fn user_can_write_library(db: &Database, user: &AuthUser, library_id: &str) -> rusqlite::Result<bool> {
    db.with_conn(|c| {
        let found: Option<i64> = c
            .query_row(
                "SELECT 1 FROM libraries l
                 WHERE l.id = ?1
                   AND (l.owner_user_id = ?2
                        OR (?3 AND (l.is_shared = 1 OR l.owner_user_id IS NULL))
                        OR EXISTS (
                            SELECT 1 FROM library_members lm
                            WHERE lm.library_id = l.id AND lm.user_id = ?2 AND lm.permission = 'write'
                        ))",
                params![library_id, user.id, user.is_admin()],
                |r| r.get(0),
            )
            .optional()?;
        Ok(found.is_some())
    })
}

/// Delete the library and manage its members: the owner, or admins for shared or ownerless
/// libraries. `write` members do not qualify.
pub fn user_can_manage_library(db: &Database, user: &AuthUser, library_id: &str) -> rusqlite::Result<bool> {
    db.with_conn(|c| {
        let found: Option<i64> = c
            .query_row(
                "SELECT 1 FROM libraries l
                 WHERE l.id = ?1
                   AND (l.owner_user_id = ?2
                        OR (?3 AND (l.is_shared = 1 OR l.owner_user_id IS NULL)))",
                params![library_id, user.id, user.is_admin()],
                |r| r.get(0),
            )
            .optional()?;
        Ok(found.is_some())
    })
}

const MAX_PASSWORD_FAILURES: u32 = 5;
/// Attempts one address may have running at once, over all usernames.
const MAX_RUNNING_PER_ADDR: u32 = 16;
/// Failures and strikes are forgotten after this long without another failure.
const FAILURE_MEMORY_SECS: i64 = 3600;

/// Brute-force tracker for password checks, per username and client address: 5 failed attempts
/// -> 5m lockout, doubling per consecutive lockout up to 15m cap.
#[derive(Clone, Default)]
pub struct LoginGuard {
    state: Arc<Mutex<GuardState>>,
}

#[derive(Default)]
struct GuardState {
    accounts: HashMap<(String, IpAddr), LockState>,
    running: HashMap<IpAddr, u32>,
}

#[derive(Default)]
struct LockState {
    running: u32,
    consecutive_failures: u32,
    lockout_strikes: u32,
    locked_until: i64,
    last_failure_at: i64,
}

impl LoginGuard {
    fn lock(&self) -> MutexGuard<'_, GuardState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Reserves one attempt before any password work, so parallel guesses share one budget.
    /// `Err` carries the seconds to wait.
    pub fn begin(&self, username: &str, addr: IpAddr) -> Result<PasswordAttempt, i64> {
        let now = now_unix();
        // An IPv6 client owns at least a /64, so single addresses in it mean nothing.
        let addr = match addr.to_canonical() {
            IpAddr::V6(v6) => IpAddr::V6(Ipv6Addr::from_bits(v6.to_bits() & (u128::MAX << 64))),
            v4 => v4,
        };
        // Longer than any valid username; keeps junk input from growing the map.
        let name: String = username.trim().chars().take(64).collect();
        let key = (name.to_ascii_lowercase(), addr);

        let mut guard = self.lock();
        let state = &mut *guard;
        if state.accounts.len() > 4096 {
            state.accounts.retain(|_, s| s.running > 0 || !s.is_stale(now));
        }
        let running = state.running.get(&addr).copied().unwrap_or(0);
        if running >= MAX_RUNNING_PER_ADDR {
            return Err(1);
        }
        let entry = state.accounts.entry(key.clone()).or_default();
        if entry.running == 0 && entry.is_stale(now) {
            *entry = LockState::default();
        }
        if entry.locked_until > now {
            return Err(entry.locked_until - now);
        }
        if entry.consecutive_failures + entry.running >= MAX_PASSWORD_FAILURES {
            return Err(1);
        }
        entry.running += 1;
        state.running.insert(addr, running + 1);
        Ok(PasswordAttempt {
            guard: self.clone(),
            key,
            finished: false,
        })
    }
}

impl LockState {
    fn is_stale(&self, now: i64) -> bool {
        self.locked_until <= now && self.last_failure_at < now - FAILURE_MEMORY_SECS
    }
}

/// A reserved password check. Dropped without a result (client gone, internal error) it counts as
/// a failure, so hanging up early is no way around the limit.
pub struct PasswordAttempt {
    guard: LoginGuard,
    key: (String, IpAddr),
    finished: bool,
}

impl PasswordAttempt {
    /// Clears all failures of this username and address.
    pub fn succeed(mut self) {
        self.finish(true);
    }

    /// Returns the lockout in seconds when this failure was one too many.
    pub fn fail(mut self) -> Option<i64> {
        self.finish(false)
    }

    fn finish(&mut self, success: bool) -> Option<i64> {
        self.finished = true;
        let now = now_unix();
        let mut guard = self.guard.lock();
        if let Some(running) = guard.running.get_mut(&self.key.1) {
            *running -= 1;
            if *running == 0 {
                guard.running.remove(&self.key.1);
            }
        }
        let entry = guard.accounts.get_mut(&self.key)?;
        entry.running -= 1;
        if success {
            *entry = LockState {
                running: entry.running,
                ..Default::default()
            };
            if entry.running == 0 {
                guard.accounts.remove(&self.key);
            }
            return None;
        }
        entry.last_failure_at = now;
        entry.consecutive_failures += 1;
        if entry.consecutive_failures < MAX_PASSWORD_FAILURES {
            return None;
        }
        entry.consecutive_failures = 0;
        entry.lockout_strikes += 1;
        let mins = (5i64 * (1i64 << (entry.lockout_strikes - 1).min(2))).min(15);
        entry.locked_until = now + mins * 60;
        Some(mins * 60)
    }
}

impl Drop for PasswordAttempt {
    fn drop(&mut self) {
        if !self.finished {
            self.finish(false);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::build_app;
    use crate::tests::{json_body, send, setup_owner_bearer, test_state};
    use axum::Router;
    use axum::body::Body;
    use axum::http::Request;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use tower::ServiceExt;

    const HOME: IpAddr = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10));
    const ATTACKER: IpAddr = IpAddr::V4(Ipv4Addr::new(203, 0, 113, 7));

    #[tokio::test]
    async fn a_reset_password_replaces_the_old_one_and_signs_out() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let user: String = state
            .db
            .with_conn(|c| c.query_row("SELECT id FROM users", [], |r| r.get(0)))
            .unwrap();
        let (full, _) = create_api_key_session(&state.db, &user, "all", SCOPE_FULL).unwrap();
        let (now_playing, _) =
            create_api_key_session(&state.db, &user, "discord", SCOPE_NOW_PLAYING).unwrap();

        let err = reset_password(&state.db, "eve").unwrap_err().to_string();
        assert_eq!(err, "no account 'eve', there are: adam");
        let status = async |uri: &str, token: &str| send(&app, "GET", uri, Some(token), None, None).await.status();
        assert_eq!(status("/api/v1/tracks", &token).await, StatusCode::OK);

        let password = reset_password(&state.db, "Adam").unwrap();
        assert_eq!(password.len(), 23);
        assert_eq!(status("/api/v1/tracks", &token).await, StatusCode::UNAUTHORIZED);
        assert_eq!(status("/api/v1/tracks", &full).await, StatusCode::UNAUTHORIZED);
        assert_eq!(status("/api/v1/now-playing", &now_playing).await, StatusCode::OK);
        for (password, expected) in [
            ("supersecret123", StatusCode::UNAUTHORIZED),
            (&password, StatusCode::OK),
        ] {
            let body = serde_json::json!({ "username": "adam", "password": password });
            let res = send(&app, "POST", "/api/v1/auth/login", None, None, Some(body)).await;
            assert_eq!(res.status(), expected);
        }
    }

    #[test]
    fn typed_secrets_are_random_and_readable() {
        let secrets: Vec<String> = (0..50).map(|_| generate_typed_secret()).collect();
        for secret in &secrets {
            assert!(secret.split('-').map(str::len).eq([5, 5, 5, 5]), "{secret}");
            assert!(!secret.contains(['0', 'o', '1', 'l']), "{secret}");
        }
        let distinct: std::collections::HashSet<_> = secrets.iter().collect();
        assert_eq!(distinct.len(), secrets.len());
    }

    #[test]
    fn parallel_attempts_share_the_failure_budget() {
        let guard = LoginGuard::default();
        let running: Vec<_> = (0..40).filter_map(|_| guard.begin("Adam", ATTACKER).ok()).collect();
        assert_eq!(running.len(), 5);
        let lockouts: Vec<_> = running.into_iter().filter_map(PasswordAttempt::fail).collect();
        assert_eq!(lockouts, [300]);
        assert!(guard.begin("adam", ATTACKER).is_err_and(|secs| secs > 290));
        // The owner at another address is not affected.
        guard.begin("adam", HOME).ok().unwrap().succeed();
        assert!(guard.begin("adam", ATTACKER).is_err());
    }

    #[test]
    fn abandoned_attempts_count_and_success_clears() {
        let guard = LoginGuard::default();
        for _ in 0..4 {
            drop(guard.begin("adam", HOME).ok().unwrap());
        }
        guard.begin("adam", HOME).ok().unwrap().succeed();
        assert!(guard.lock().accounts.is_empty() && guard.lock().running.is_empty());
        for _ in 0..5 {
            drop(guard.begin("adam", HOME).ok().unwrap());
        }
        assert!(guard.begin("adam", HOME).is_err());
    }

    #[test]
    fn lockouts_grow_and_are_forgotten_after_a_quiet_hour() {
        let guard = LoginGuard::default();
        let key = ("adam".to_string(), HOME);
        let lock_once = || {
            (0..5).filter_map(|_| guard.begin("adam", HOME).ok().unwrap().fail()).collect::<Vec<_>>()
        };
        for expected in [300, 600, 900, 900] {
            assert_eq!(lock_once(), [expected]);
            guard.lock().accounts.get_mut(&key).unwrap().locked_until = 0;
        }
        guard.lock().accounts.get_mut(&key).unwrap().last_failure_at -= FAILURE_MEMORY_SECS + 1;
        assert_eq!(lock_once(), [300]);
    }

    #[test]
    fn one_ipv6_network_is_one_client() {
        let guard = LoginGuard::default();
        for i in 0..5 {
            let addr: IpAddr = format!("2001:db8:1:2::{i}").parse().unwrap();
            guard.begin("adam", addr).ok().unwrap().fail();
        }
        assert!(guard.begin("adam", "2001:db8:1:2:ffff::1".parse().unwrap()).is_err());
        assert!(guard.begin("adam", "2001:db8:1:3::1".parse().unwrap()).is_ok());
    }

    #[test]
    fn one_address_cannot_queue_unlimited_password_work() {
        let guard = LoginGuard::default();
        let running: Vec<_> = (0..100)
            .filter_map(|i| guard.begin(&format!("user{i}"), ATTACKER).ok())
            .collect();
        assert_eq!(running.len(), MAX_RUNNING_PER_ADDR as usize);
        assert_eq!(guard.lock().accounts.len(), running.len());
        assert!(guard.begin("adam", HOME).is_ok());
    }

    #[tokio::test]
    async fn password_work_runs_in_limited_slots() {
        let active = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        let mut tasks = Vec::new();
        for _ in 0..MAX_PARALLEL_HASHES * 4 {
            let (active, peak) = (active.clone(), peak.clone());
            tasks.push(tokio::spawn(run_password_work(move || {
                peak.fetch_max(active.fetch_add(1, Ordering::SeqCst) + 1, Ordering::SeqCst);
                std::thread::sleep(Duration::from_millis(10));
                active.fetch_sub(1, Ordering::SeqCst);
            })));
        }
        for task in tasks {
            task.await.unwrap().unwrap();
        }
        assert!(peak.load(Ordering::SeqCst) <= MAX_PARALLEL_HASHES);
    }

    #[test]
    fn dummy_hash_costs_the_same_as_a_real_one() {
        let real = hash_password("supersecret123").unwrap();
        let cost = |hash: &str| hash.split('$').take(4).map(str::to_string).collect::<Vec<_>>();
        assert_eq!(cost(&real), cost(DUMMY_PASSWORD_HASH));
        assert!(PasswordHash::new(DUMMY_PASSWORD_HASH).is_ok());
        assert!(!verify_password("onritsu-dummy-password", DUMMY_PASSWORD_HASH));
        assert!(verify_password("supersecret123", &real));
    }

    async fn client_ip(peer: Option<&str>, forwarded: &[&str]) -> String {
        let (_dir, mut state) = test_state();
        state.config.trusted_proxies.push("172.16.0.0/12".parse().unwrap());
        let mut req = Request::builder().uri("/");
        if let Some(peer) = peer {
            req = req.extension(ConnectInfo(SocketAddr::new(peer.parse().unwrap(), 40000)));
        }
        for value in forwarded {
            req = req.header("x-forwarded-for", *value);
        }
        let (mut parts, ()) = req.body(()).unwrap().into_parts();
        let Ok(addr) = ClientAddr::from_request_parts(&mut parts, &state).await;
        addr.ip.to_string()
    }

    #[tokio::test]
    async fn forwarded_addresses_only_count_from_trusted_proxies() {
        assert_eq!(client_ip(Some("127.0.0.1"), &["203.0.113.7"]).await, "203.0.113.7");
        assert_eq!(client_ip(Some("::ffff:127.0.0.1"), &["[2001:db8::1]:4711"]).await, "2001:db8::1");
        assert_eq!(client_ip(Some("127.0.0.1"), &[]).await, "127.0.0.1");
        // Untrusted peers cannot invent an address.
        assert_eq!(client_ip(Some("203.0.113.7"), &["10.1.1.1"]).await, "203.0.113.7");
        assert_eq!(client_ip(None, &["10.1.1.1"]).await, "0.0.0.0");
        // Only the hop the nearest trusted proxy saw counts, not what the client sent before it.
        assert_eq!(client_ip(Some("127.0.0.1"), &["1.2.3.4, 203.0.113.7"]).await, "203.0.113.7");
        assert_eq!(
            client_ip(Some("127.0.0.1"), &["1.2.3.4", "203.0.113.7, 172.18.0.2"]).await,
            "203.0.113.7"
        );
        assert_eq!(client_ip(Some("127.0.0.1"), &["1.2.3.4, junk"]).await, "127.0.0.1");
    }

    fn user(id: &str, role: &str) -> AuthUser {
        AuthUser {
            id: id.into(),
            username: id.into(),
            role: role.into(),
            session_hash: String::new(),
        }
    }

    #[test]
    fn write_members_can_write_but_only_owners_and_admins_manage() {
        let (_dir, state) = test_state();
        state
            .db
            .with_conn(|c| {
                c.execute_batch(
                    "INSERT INTO users VALUES ('boss', 'boss', '', 'admin', 0, NULL),
                                              ('ann', 'ann', '', 'member', 0, NULL),
                                              ('ben', 'ben', '', 'member', 0, NULL),
                                              ('cat', 'cat', '', 'member', 0, NULL);
                     INSERT INTO libraries VALUES ('private', 'P', '/p', 'ann', 0, 0),
                                                  ('shared', 'S', '/s', 'ann', 1, 0),
                                                  ('ownerless', 'O', '/o', NULL, 0, 0);
                     INSERT INTO library_members VALUES ('private', 'ben', 'write'), ('shared', 'ben', 'write'),
                                                        ('private', 'cat', 'read');",
                )
            })
            .unwrap();
        let cases = [
            // user, role, library, write, manage
            ("ann", "member", "private", true, true),
            ("ann", "member", "shared", true, true),
            ("ann", "member", "ownerless", false, false),
            ("ben", "member", "private", true, false),
            ("ben", "member", "shared", true, false),
            ("cat", "member", "private", false, false),
            ("cat", "member", "shared", false, false),
            ("boss", "admin", "private", false, false),
            ("boss", "admin", "shared", true, true),
            ("boss", "admin", "ownerless", true, true),
            ("boss", "admin", "unknown", false, false),
        ];
        for (id, role, library, write, manage) in cases {
            let u = user(id, role);
            assert_eq!(user_can_write_library(&state.db, &u, library).unwrap(), write, "{id} write {library}");
            assert_eq!(user_can_manage_library(&state.db, &u, library).unwrap(), manage, "{id} manage {library}");
        }
        // An admin who is only a write member of someone's private library cannot manage it.
        state
            .db
            .with_conn(|c| c.execute("INSERT INTO library_members VALUES ('private', 'boss', 'write')", []))
            .unwrap();
        let boss = user("boss", "admin");
        assert!(user_can_write_library(&state.db, &boss, "private").unwrap());
        assert!(!user_can_manage_library(&state.db, &boss, "private").unwrap());
    }

    fn add_library(db: &Database, id: &str) {
        db.with_conn(|c| {
            c.execute(
                "INSERT INTO libraries VALUES (?1, ?1, '/nowhere', (SELECT id FROM users LIMIT 1), 0, 0)",
                params![id],
            )
        })
        .unwrap();
    }

    fn first_user_id(db: &Database) -> String {
        db.with_conn(|c| c.query_row("SELECT id FROM users LIMIT 1", [], |r| r.get(0))).unwrap()
    }

    /// Every authenticated route. A new route belongs in this list.
    const ROUTES: &[(&str, &str)] = &[
        ("GET", "/status"),
        ("POST", "/auth/logout"),
        ("GET", "/auth/me"),
        ("POST", "/auth/change-password"),
        ("GET", "/auth/api-keys"),
        ("POST", "/auth/api-keys"),
        ("DELETE", "/auth/api-keys/0123456789abcdef"),
        ("GET", "/admin/invites"),
        ("POST", "/admin/invites"),
        ("DELETE", "/admin/invites/0123456789abcdef"),
        ("GET", "/admin/users"),
        ("PATCH", "/admin/users/x"),
        ("DELETE", "/admin/users/x"),
        ("GET", "/libraries"),
        ("POST", "/libraries"),
        ("DELETE", "/libraries/mine"),
        ("POST", "/libraries/mine/scan"),
        ("GET", "/libraries/mine/members"),
        ("POST", "/libraries/mine/members"),
        ("DELETE", "/libraries/mine/members/x"),
        ("POST", "/libraries/mine/upload"),
        ("POST", "/libraries/other/upload"),
        ("GET", "/tracks"),
        ("GET", "/tracks/x"),
        ("PATCH", "/tracks/x"),
        ("DELETE", "/tracks/x"),
        ("GET", "/tracks/x/stream"),
        ("GET", "/tracks/x/file"),
        ("GET", "/tracks/x/cover"),
        ("GET", "/tracks/x/waveform"),
        ("GET", "/tracks/x/lyrics"),
        ("GET", "/importers"),
        ("POST", "/importers"),
        ("DELETE", "/importers/x"),
        ("GET", "/importers/x/capabilities"),
        ("GET", "/importers/x/search?q=a"),
        ("POST", "/importers/x/import"),
        ("GET", "/importers/x/jobs"),
        ("GET", "/artists"),
        ("GET", "/albums"),
        ("GET", "/folders"),
        ("GET", "/playlists"),
        ("POST", "/playlists"),
        ("PUT", "/playlists/order"),
        ("POST", "/playlists/import-m3u8"),
        ("GET", "/playlists/x"),
        ("PATCH", "/playlists/x"),
        ("DELETE", "/playlists/x"),
        ("PUT", "/playlists/x/tracks"),
        ("POST", "/playlists/x/tracks"),
        ("DELETE", "/playlists/x/tracks"),
        ("GET", "/smart-playlists"),
        ("GET", "/smart-playlists/favorites"),
        ("POST", "/favorites/x"),
        ("DELETE", "/favorites/x"),
        ("POST", "/plays"),
        ("GET", "/stats"),
        ("GET", "/stats/tracks/x"),
        ("GET", "/now-playing"),
        ("POST", "/now-playing"),
    ];

    #[tokio::test]
    async fn restricted_tokens_reach_only_their_route() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        setup_owner_bearer(&app, "adam", "supersecret123").await;
        let user_id = first_user_id(&state.db);
        add_library(&state.db, "mine");
        add_library(&state.db, "other");
        let (now_playing, _) =
            create_api_key_session(&state.db, &user_id, "Discord", SCOPE_NOW_PLAYING).unwrap();
        let (upload, _) = create_importer_callback_token(&state.db, &user_id, "mine", 60).unwrap();
        let (unknown, _) = create_api_key_session(&state.db, &user_id, "?", "from_the_future").unwrap();

        for (method, path) in ROUTES {
            let uri = format!("/api/v1{path}");
            for (token, allowed) in [
                (&now_playing, *method == "GET" && *path == "/now-playing"),
                (&upload, *path == "/libraries/mine/upload"),
                (&unknown, false),
            ] {
                let res = send(&app, method, &uri, Some(token), None, None).await;
                if allowed {
                    assert_ne!(res.status(), StatusCode::FORBIDDEN, "{method} {path}");
                    assert_ne!(res.status(), StatusCode::UNAUTHORIZED, "{method} {path}");
                } else {
                    assert_eq!(res.status(), StatusCode::FORBIDDEN, "{method} {path}");
                    assert_eq!(json_body(res).await["error"], "insufficient_scope", "{method} {path}");
                }
            }
        }
    }

    #[tokio::test]
    async fn every_listed_route_exists_and_needs_a_session() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        for (method, path) in ROUTES {
            let res = send(&app, method, &format!("/api/v1{path}"), None, None, None).await;
            assert_eq!(res.status(), StatusCode::UNAUTHORIZED, "{method} {path}");
        }
    }

    fn session_times(db: &Database, hash: &str) -> (i64, Option<i64>) {
        db.with_conn(|c| {
            c.query_row(
                "SELECT last_used_at, expires_at FROM sessions WHERE token_hash = ?1",
                params![hash],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
        })
        .unwrap()
    }

    fn set_session_times(db: &Database, hash: &str, last_used_at: i64, expires_at: Option<i64>) {
        db.with_conn(|c| {
            c.execute(
                "UPDATE sessions SET last_used_at = ?1, expires_at = ?2 WHERE token_hash = ?3",
                params![last_used_at, expires_at, hash],
            )
        })
        .unwrap();
    }

    #[tokio::test]
    async fn sessions_are_written_at_most_every_few_minutes() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        setup_owner_bearer(&app, "adam", "supersecret123").await;
        let user_id = first_user_id(&state.db);
        let (raw, hash) = create_session(&state.db, &user_id, "bearer", None).unwrap();
        let now = now_unix();

        let recent = (now - 60, Some(now + 1000));
        set_session_times(&state.db, &hash, recent.0, recent.1);
        for _ in 0..3 {
            let res = send(&app, "GET", "/api/v1/auth/me", Some(&raw), None, None).await;
            assert_eq!(res.status(), StatusCode::OK);
        }
        assert_eq!(session_times(&state.db, &hash), recent);

        set_session_times(&state.db, &hash, now - 600, Some(now + 1000));
        send(&app, "GET", "/api/v1/auth/me", Some(&raw), None, None).await;
        let (used, expires) = session_times(&state.db, &hash);
        assert!(used >= now);
        assert!(expires.unwrap() >= now + SESSION_TTL_SECS);

        // API keys record use but never expire.
        let (key, key_hash) = create_api_key_session(&state.db, &user_id, "k", SCOPE_FULL).unwrap();
        set_session_times(&state.db, &key_hash, now - 600, None);
        send(&app, "GET", "/api/v1/auth/me", Some(&key), None, None).await;
        let (used, expires) = session_times(&state.db, &key_hash);
        assert!(used >= now && expires.is_none());
    }

    #[tokio::test]
    async fn callback_tokens_have_a_fixed_lifetime_and_expired_ones_go_away() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        setup_owner_bearer(&app, "adam", "supersecret123").await;
        let user_id = first_user_id(&state.db);
        add_library(&state.db, "mine");
        let now = now_unix();
        let (raw, hash) =
            create_importer_callback_token(&state.db, &user_id, "mine", IMPORTER_CALLBACK_TTL_SECS).unwrap();
        assert!(session_times(&state.db, &hash).1.unwrap() >= now + 24 * 3600);

        set_session_times(&state.db, &hash, now - 600, Some(now + 1000));
        send(&app, "POST", "/api/v1/libraries/mine/upload", Some(&raw), None, None).await;
        assert_eq!(session_times(&state.db, &hash).1, Some(now + 1000));

        set_session_times(&state.db, &hash, now - 600, Some(now - 1));
        let res = send(&app, "POST", "/api/v1/libraries/mine/upload", Some(&raw), None, None).await;
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);

        let (_, unused) = create_importer_callback_token(&state.db, &user_id, "mine", 60).unwrap();
        set_session_times(&state.db, &unused, now - 600, Some(now - 1));
        assert_eq!(state.db.with_conn(|c| delete_expired_sessions(c, now_unix())).unwrap(), 1);
    }

    /// Sends a write, or a read, with the session cookie or an API key from the given address.
    async fn request(app: &Router, method: &str, peer: &str, headers: &[(&str, &str)]) -> Response {
        let peer: SocketAddr = format!("{peer}:40000").parse().unwrap();
        let mut req = Request::builder()
            .method(method)
            .uri("/api/v1/playlists")
            .extension(ConnectInfo(peer))
            .header(header::CONTENT_TYPE, "application/json");
        for (name, value) in headers {
            req = req.header(*name, *value);
        }
        app.clone().oneshot(req.body(Body::from(r#"{"name":"x"}"#)).unwrap()).await.unwrap()
    }

    const LAN: &str = "192.168.1.10";
    /// A reverse proxy in another container is not in the default `ONRITSU_TRUSTED_PROXIES`.
    const CONTAINER: &str = "172.18.0.2";
    const LOCAL: &str = "127.0.0.1";

    #[tokio::test]
    async fn the_web_app_can_write_in_every_usual_setup() {
        let (_dir, mut state) = test_state();
        state.config.public_url = Some("https://public.example.com/music".into());
        let app = build_app(state);
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let cookie = format!("{SESSION_COOKIE_NAME}={token}");
        for (what, peer, headers) in [
            ("LAN address with port", LAN, vec![("host", "192.168.1.5:8080"), ("origin", "http://192.168.1.5:8080")]),
            ("IPv6 with port", LAN, vec![("host", "[fd00::1]:8080"), ("origin", "http://[fd00::1]:8080")]),
            ("name on port 80", LAN, vec![("host", "Music.lan"), ("origin", "http://music.lan")]),
            ("port written out", LAN, vec![("host", "music.lan:443"), ("origin", "https://music.lan")]),
            ("no browser", LAN, vec![("host", "192.168.1.5:8080")]),
            ("proxy drops the port", LOCAL, vec![("host", "music.lan"), ("origin", "http://music.lan:8081")]),
            (
                "container proxy drops the port",
                CONTAINER,
                vec![("host", "music.example.com"), ("origin", "https://music.example.com:8443")],
            ),
            (
                "proxy tells the host",
                LOCAL,
                vec![("host", "127.0.0.1:8080"), ("x-forwarded-host", "music.lan"), ("origin", "http://music.lan")],
            ),
            (
                "container proxies tell the host",
                CONTAINER,
                vec![
                    ("host", "server.lan:8080"),
                    ("x-forwarded-host", "music.lan:8081, inner"),
                    ("origin", "http://music.lan:8081"),
                ],
            ),
            ("nginx without settings", LOCAL, vec![("host", "127.0.0.1:8080"), ("origin", "http://music.lan")]),
            ("the same in a container", CONTAINER, vec![("host", "onritsu:8080"), ("origin", "http://music.lan")]),
            (
                "vite",
                LOCAL,
                vec![
                    ("host", "127.0.0.1:8080"),
                    ("origin", "http://localhost:5173"),
                    ("sec-fetch-site", "same-origin"),
                ],
            ),
            (
                "proxy renames the host, HTTPS",
                CONTAINER,
                vec![
                    ("host", "server.lan:8080"),
                    ("origin", "https://music.lan"),
                    ("sec-fetch-site", "same-origin"),
                ],
            ),
            (
                "proxy renames the host, public URL",
                CONTAINER,
                vec![("host", "server.example.com:8080"), ("origin", "https://public.example.com")],
            ),
            (
                "started by the user",
                LAN,
                vec![("host", "music.lan:8080"), ("origin", "null"), ("sec-fetch-site", "none")],
            ),
        ] {
            let headers = [headers, vec![("cookie", cookie.as_str())]].concat();
            assert_eq!(request(&app, "POST", peer, &headers).await.status(), StatusCode::CREATED, "{what}");
        }
    }

    #[tokio::test]
    async fn pages_of_other_origins_cannot_write_with_the_cookie() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let cookie = format!("{SESSION_COOKIE_NAME}={token}");
        let address = ("host", "192.168.1.5:8080");
        let name = ("host", "music.example.com");
        for headers in [
            vec![address, ("origin", "http://192.168.1.5:9000")],
            vec![address, ("origin", "null")],
            vec![address, ("origin", "https://evil.example"), ("sec-fetch-site", "cross-site")],
            vec![name, ("origin", "http://other.example.com")],
            vec![name, ("origin", "https://music.example.com:9000"), ("sec-fetch-site", "same-site")],
            vec![address, ("x-forwarded-host", "music.lan"), ("origin", "http://other.lan")],
        ] {
            let with_cookie = [headers.clone(), vec![("cookie", cookie.as_str())]].concat();
            let res = request(&app, "POST", LAN, &with_cookie).await;
            assert_eq!(res.status(), StatusCode::FORBIDDEN, "{headers:?}");
            assert_eq!(json_body(res).await["error"], "foreign_origin");
            assert_eq!(request(&app, "GET", LAN, &with_cookie).await.status(), StatusCode::OK);

            // Apps and scripts send no cookie, and no page can know their token.
            let bearer = format!("Bearer {token}");
            let with_token = [headers, vec![("authorization", bearer.as_str())]].concat();
            assert_eq!(request(&app, "POST", LAN, &with_token).await.status(), StatusCode::CREATED);
        }
    }

    #[tokio::test]
    async fn api_keys_and_the_android_app_write_without_an_origin() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let body = serde_json::json!({ "label": "script" });
        let key = send(&app, "POST", "/api/v1/auth/api-keys", Some(&token), None, Some(body)).await;
        let key = json_body(key).await["token"].as_str().unwrap().to_string();
        for token in [token, key] {
            let bearer = format!("Bearer {token}");
            for host in ["192.168.1.5:8080", "music.lan"] {
                let headers = [("host", host), ("authorization", bearer.as_str())];
                assert_eq!(request(&app, "POST", LAN, &headers).await.status(), StatusCode::CREATED);
            }
        }
    }
}
