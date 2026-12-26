use crate::AppState;
use crate::auth::{
    AdminUser, AuthUser, ClientAddr, DUMMY_PASSWORD_HASH, SCOPE_FULL, SCOPE_NOW_PLAYING, SCOPE_SUBSONIC,
    clear_session_cookie_header_secure, create_api_key_session, create_session, delete_session,
    generate_token, hash_password_queued, hash_token, is_secure_request,
    session_cookie_header_secure, verify_password_queued,
};
use crate::db::escape_like;
use crate::library::{create_library, now_unix, scan_library};
use crate::routes::internal_error;
use axum::extract::{Path, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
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
    #[serde(default)]
    pub scope: Option<String>,
}

#[derive(Serialize)]
pub struct ApiKeyInfo {
    pub id: String,
    pub label: String,
    pub scope: String,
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
        return Err("username may only contain the letters a to z, numbers, _, - and .");
    }
    if password.len() < 8 {
        return Err("password must be at least 8 characters");
    }
    Ok(trimmed.to_string())
}

pub async fn setup_status(State(state): State<AppState>) -> impl IntoResponse {
    let users = match state.db.user_count() {
        Ok(n) => n,
        Err(err) => return internal_error("setup_status", err),
    };
    let library_count: i64 = state
        .db
        .with_conn(|c| c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get::<_, i64>(0)))
        .unwrap_or(0);
    let default_music_dir = if library_count > 0 || users > 0 {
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
            "library_count": library_count,
        })),
    )
        .into_response()
}

pub async fn post_setup(
    State(state): State<AppState>,
    client: ClientAddr,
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
        Err(err) => return internal_error("post_setup", err),
    }
    if state.config.local_setup && !client.ip.is_loopback() {
        return (StatusCode::FORBIDDEN, Json(serde_json::json!({ "error": "setup_only_on_server" }))).into_response();
    }

    let username = match validate_credentials(&body.username, &body.password) {
        Ok(u) => u,
        Err(msg) => {
            return (StatusCode::BAD_REQUEST, Json(serde_json::json!({ "error": msg })))
                .into_response();
        }
    };

    // A bad path must fail before the account exists, or the wizard cannot be repeated.
    let library_path = match body.library_path.filter(|s| !s.trim().is_empty()) {
        Some(raw) => {
            let path = PathBuf::from(raw.trim());
            let resolved = tokio::task::spawn_blocking(move || {
                std::fs::read_dir(&path).and_then(|_| onritsu_core::real_path(&path))
            })
            .await;
            match resolved {
                Ok(Ok(canonical)) => Some(canonical),
                Ok(Err(err)) => {
                    tracing::warn!("Setup rejected library path '{}': {err}", raw.trim());
                    return (
                        StatusCode::UNPROCESSABLE_ENTITY,
                        Json(serde_json::json!({ "error": "invalid_library_path" })),
                    )
                        .into_response();
                }
                Err(err) => return internal_error("post_setup", err),
            }
        }
        None => None,
    };

    let password_hash = match hash_password_queued(body.password).await {
        Ok(h) => h,
        Err(err) => return internal_error("hash_password", err),
    };

    let user_id = Uuid::now_v7().to_string();
    let ts = now_unix();

    let created = state.db.with_tx(|c| {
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
        Err(err) => return internal_error("post_setup", err),
        Ok(true) => {}
    }

    // Optionally create & scan initial shared library if provided (or claim an existing auto-registered one).
    if let Some(path) = library_path {
        let db = state.db.clone();
        let cache = state.config.cache_dir();
        let lib_name = body
            .library_name
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "Music".to_string());
        let owner_id = user_id.clone();
        let added = tokio::task::spawn_blocking(move || -> anyhow::Result<()> {
            let claimed = db.with_conn(|c| {
                c.execute(
                    "UPDATE libraries SET name = ?1, owner_user_id = ?2 WHERE root_path = ?3",
                    params![lib_name, owner_id, path.to_string_lossy()],
                )
            })?;
            if claimed > 0 {
                return Ok(());
            }
            let lib = create_library(&db, &lib_name, &path, Some(&owner_id), true)?;
            if let Err(err) = scan_library(&db, &cache, &lib.id) {
                tracing::warn!("First scan of '{}' failed: {err}", lib.name);
            }
            Ok(())
        })
        .await
        .map_err(anyhow::Error::from)
        .flatten();
        if let Err(err) = added {
            // Take the account back so setup can run again.
            let _ = state
                .db
                .with_conn(|c| c.execute("DELETE FROM users WHERE id = ?1", params![user_id]));
            return internal_error("post_setup library", err);
        }
    }

    let mode = body.mode.as_deref().unwrap_or("cookie");
    let kind = if mode == "bearer" { "bearer" } else { "cookie" };
    let raw_token = match create_session(&state.db, &user_id, kind, Some("initial-setup")) {
        Ok((raw, _)) => raw,
        Err(err) => return internal_error("create_session", err),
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

fn too_many_attempts(retry_after_secs: i64) -> Response {
    (
        StatusCode::TOO_MANY_REQUESTS,
        Json(serde_json::json!({
            "error": "too_many_attempts",
            "retry_after_secs": retry_after_secs
        })),
    )
        .into_response()
}

pub async fn post_login(
    State(state): State<AppState>,
    client_addr: ClientAddr,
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

    let attempt = match state.login_guard.begin(&username, client_addr.ip) {
        Ok(a) => a,
        Err(retry_after) => return too_many_attempts(retry_after),
    };

    let user_row: Option<(String, String, String, String, Option<i64>)> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT id, username, role, password_hash, disabled_at FROM users WHERE username = ?1",
            params![username],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()
    }) {
        Ok(r) => r,
        Err(err) => return internal_error("post_login", err),
    };

    // Unknown usernames take the same path and the same Argon2 work as known ones.
    let stored_hash = user_row
        .as_ref()
        .map_or_else(|| DUMMY_PASSWORD_HASH.to_string(), |row| row.3.clone());
    let valid = match verify_password_queued(body.password, stored_hash).await {
        Ok(v) => v,
        Err(err) => return internal_error("verify_password", err),
    };
    let account = user_row.filter(|_| valid);
    let Some((user_id, actual_username, role, _, disabled_at)) = account else {
        if let Some(retry_after) = attempt.fail() {
            return too_many_attempts(retry_after);
        }
        return (
            StatusCode::UNAUTHORIZED,
            Json(serde_json::json!({ "error": "invalid_credentials" })),
        )
            .into_response();
    };
    attempt.succeed();

    if disabled_at.is_some() {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "account_disabled" })),
        )
            .into_response();
    }

    let mode = body.mode.as_deref().unwrap_or("cookie");
    let kind = if mode == "bearer" { "bearer" } else { "cookie" };
    let raw_token = match create_session(&state.db, &user_id, kind, None) {
        Ok((raw, _)) => raw,
        Err(err) => return internal_error("create_session", err),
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
    if let Err(err) = delete_session(&state.db, &user.session_hash) {
        return internal_error("post_logout", err);
    }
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
        Err(err) => return internal_error("post_register", err),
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

    let password_hash = match hash_password_queued(body.password).await {
        Ok(h) => h,
        Err(err) => return internal_error("hash_password", err),
    };

    let user_id = Uuid::now_v7().to_string();
    let tx_res = state.db.with_tx(|c| {
        let taken: bool = c.query_row(
            "SELECT EXISTS (SELECT 1 FROM users WHERE username = ?1)",
            params![username],
            |r| r.get(0),
        )?;
        if taken {
            return Ok(Err("username_taken"));
        }
        let updated = c.execute(
            "UPDATE invites SET uses = uses + 1
             WHERE code_hash = ?1 AND uses < max_uses
               AND (expires_at IS NULL OR expires_at >= ?2)",
            params![code_hash, now],
        )?;
        if updated == 0 {
            return Ok(Err("invite_expired_or_used"));
        }
        c.execute(
            "INSERT INTO users (id, username, password_hash, role, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![user_id, username, password_hash, role, now],
        )?;
        Ok(Ok(()))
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
        Err(err) => return internal_error("post_register", err),
    }

    let mode = body.mode.as_deref().unwrap_or("cookie");
    let kind = if mode == "bearer" { "bearer" } else { "cookie" };
    let raw_token = match create_session(&state.db, &user_id, kind, None) {
        Ok((raw, _)) => raw,
        Err(err) => return internal_error("create_session", err),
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
            "SELECT token_hash, COALESCE(label, 'API Key'), scope, created_at, last_used_at
             FROM sessions
             WHERE user_id = ?1 AND kind = 'api_key'
             ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![user.id], |r| {
            let full_hash: String = r.get(0)?;
            Ok(ApiKeyInfo {
                id: full_hash.chars().take(16).collect(),
                label: r.get(1)?,
                scope: r.get(2)?,
                created_at: r.get(3)?,
                last_used_at: r.get(4)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(keys) => (StatusCode::OK, Json(serde_json::json!({ "api_keys": keys }))).into_response(),
        Err(err) => internal_error("list_api_keys", err),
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

    let scope = body.scope.as_deref().unwrap_or(SCOPE_FULL);
    if ![SCOPE_FULL, SCOPE_NOW_PLAYING, SCOPE_SUBSONIC].contains(&scope) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "scope must be 'full', 'now_playing' or 'subsonic'" })),
        )
            .into_response();
    }

    match create_api_key_session(&state.db, &user.id, label, scope) {
        Ok((raw_key, hash)) => (
            StatusCode::CREATED,
            Json(serde_json::json!({
                "id": &hash[..16],
                "label": label,
                "scope": scope,
                "token": raw_key,
            })),
        )
            .into_response(),
        Err(err) => internal_error("create_api_key", err),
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
        Err(err) => internal_error("revoke_api_key", err),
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
        Err(err) => internal_error("list_invites", err),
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
        Err(err) => internal_error("create_invite", err),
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
        Err(err) => internal_error("delete_invite", err),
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
        Err(err) => internal_error("list_users", err),
    }
}

#[derive(Deserialize)]
pub struct ChangePasswordRequest {
    pub current_password: String,
    pub new_password: String,
    #[serde(default = "default_true_bool")]
    pub revoke_other_sessions: bool,
}

fn default_true_bool() -> bool {
    true
}

pub async fn post_change_password(
    State(state): State<AppState>,
    user: AuthUser,
    client_addr: ClientAddr,
    Json(body): Json<ChangePasswordRequest>,
) -> impl IntoResponse {
    if body.new_password.len() < 8 {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "new password must be at least 8 characters" })),
        )
            .into_response();
    }

    let attempt = match state.login_guard.begin(&user.username, client_addr.ip) {
        Ok(a) => a,
        Err(retry_after) => return too_many_attempts(retry_after),
    };

    let stored_hash: Option<String> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT password_hash FROM users WHERE id = ?1",
            params![user.id],
            |r| r.get(0),
        )
        .optional()
    }) {
        Ok(h) => h,
        Err(err) => return internal_error("post_change_password", err),
    };
    let Some(stored_hash) = stored_hash else {
        return StatusCode::UNAUTHORIZED.into_response();
    };

    let valid = match verify_password_queued(body.current_password, stored_hash).await {
        Ok(v) => v,
        Err(err) => return internal_error("verify_password", err),
    };
    if !valid {
        if let Some(retry_after) = attempt.fail() {
            return too_many_attempts(retry_after);
        }
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "invalid_current_password" })),
        )
            .into_response();
    }
    attempt.succeed();

    let new_hash = match hash_password_queued(body.new_password).await {
        Ok(h) => h,
        Err(err) => return internal_error("hash_password", err),
    };

    let res = state.db.with_tx(|c| {
        c.execute(
            "UPDATE users SET password_hash = ?1 WHERE id = ?2",
            params![new_hash, user.id],
        )?;
        if body.revoke_other_sessions {
            c.execute(
                "DELETE FROM sessions
                 WHERE user_id = ?1 AND token_hash != ?2 AND kind != 'api_key' AND scope = 'full'",
                params![user.id, user.session_hash],
            )?;
        }
        // Whoever knew the old password could have made a key that opens the library.
        c.execute(
            "DELETE FROM sessions WHERE user_id = ?1 AND kind = 'api_key' AND scope IN ('full', 'subsonic')",
            params![user.id],
        )
    });

    match res {
        Ok(revoked) => {
            (StatusCode::OK, Json(serde_json::json!({ "revoked_api_keys": revoked }))).into_response()
        }
        Err(err) => internal_error("post_change_password", err),
    }
}

#[derive(Deserialize)]
pub struct PatchAdminUserRequest {
    pub role: Option<String>,
    pub disabled: Option<bool>,
}

pub async fn patch_admin_user(
    State(state): State<AppState>,
    AdminUser(admin): AdminUser,
    Path(target_id): Path<String>,
    Json(body): Json<PatchAdminUserRequest>,
) -> impl IntoResponse {
    if target_id == admin.id {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "cannot_modify_own_account" })),
        )
            .into_response();
    }

    let target_role: Option<String> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT role FROM users WHERE id = ?1",
            params![target_id],
            |r| r.get(0),
        )
        .optional()
    }) {
        Ok(r) => r,
        Err(err) => return internal_error("patch_admin_user", err),
    };
    let Some(existing_role) = target_role else {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "user_not_found" })),
        )
            .into_response();
    };
    if existing_role == "owner" {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "cannot_modify_owner" })),
        )
            .into_response();
    }

    let next_role = match body.role.as_deref() {
        Some("admin") => Some("admin"),
        Some("member") => Some("member"),
        Some(_) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({ "error": "role must be 'member' or 'admin'" })),
            )
                .into_response();
        }
        None => None,
    };

    let now = now_unix();
    let res = state.db.with_tx(|c| {
        if let Some(role) = next_role {
            c.execute(
                "UPDATE users SET role = ?1 WHERE id = ?2",
                params![role, target_id],
            )?;
        }
        if let Some(disabled) = body.disabled {
            let disabled_at: Option<i64> = if disabled { Some(now) } else { None };
            c.execute(
                "UPDATE users SET disabled_at = ?1 WHERE id = ?2",
                params![disabled_at, target_id],
            )?;
            if disabled {
                c.execute("DELETE FROM sessions WHERE user_id = ?1", params![target_id])?;
            }
        }
        if body.disabled == Some(true) || next_role == Some("member") {
            // Open invites would still make members and admins on behalf of this account.
            c.execute("DELETE FROM invites WHERE created_by = ?1", params![target_id])?;
        }
        c.query_row(
            "SELECT id, username, role, created_at, disabled_at FROM users WHERE id = ?1",
            params![target_id],
            |r| {
                Ok(UserSummary {
                    id: r.get(0)?,
                    username: r.get(1)?,
                    role: r.get(2)?,
                    created_at: r.get(3)?,
                    disabled: r.get::<_, Option<i64>>(4)?.is_some(),
                })
            },
        )
    });

    match res {
        Ok(updated) => (StatusCode::OK, Json(serde_json::json!({ "user": updated }))).into_response(),
        Err(err) => internal_error("patch_admin_user", err),
    }
}

pub async fn delete_admin_user(
    State(state): State<AppState>,
    AdminUser(admin): AdminUser,
    Path(target_id): Path<String>,
) -> impl IntoResponse {
    if target_id == admin.id {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "cannot_delete_own_account" })),
        )
            .into_response();
    }
    let existing_role: Option<String> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT role FROM users WHERE id = ?1",
            params![target_id],
            |r| r.get(0),
        )
        .optional()
    }) {
        Ok(r) => r,
        Err(err) => return internal_error("delete_admin_user", err),
    };
    let Some(role) = existing_role else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if role == "owner" {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "cannot_delete_owner" })),
        )
            .into_response();
    }

    // Private libraries go to the acting admin: without an owner nobody could see or remove them.
    // Shared ones stay visible and every admin can manage them.
    let deleted = state.db.with_tx(|c| {
        c.execute(
            "DELETE FROM library_members
             WHERE user_id = ?1
               AND library_id IN (SELECT id FROM libraries WHERE owner_user_id = ?2 AND is_shared = 0)",
            params![admin.id, target_id],
        )?;
        c.execute(
            "UPDATE libraries SET owner_user_id = ?1 WHERE owner_user_id = ?2 AND is_shared = 0",
            params![admin.id, target_id],
        )?;
        c.execute("DELETE FROM users WHERE id = ?1", params![target_id])
    });
    match deleted {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("delete_admin_user", err),
    }
}

#[cfg(test)]
mod tests {
    use crate::build_app;
    use crate::tests::{json_body, register_member, send, setup_owner_bearer, test_state};
    use axum::Router;
    use axum::body::Body;
    use axum::extract::ConnectInfo;
    use axum::http::{Request, StatusCode, header};
    use axum::response::Response;
    use rusqlite::params;
    use serde_json::json;
    use std::net::SocketAddr;
    use tempfile::tempdir;
    use tower::ServiceExt;

    async fn login(app: &Router, client: &str, username: &str, password: &str) -> Response {
        let peer: SocketAddr = "127.0.0.1:40000".parse().unwrap();
        let req = Request::builder()
            .method("POST")
            .uri("/api/v1/auth/login")
            .extension(ConnectInfo(peer))
            .header("x-forwarded-for", client)
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(
                json!({ "username": username, "password": password, "mode": "bearer" }).to_string(),
            ))
            .unwrap();
        app.clone().oneshot(req).await.unwrap()
    }

    #[tokio::test]
    async fn parallel_guesses_lock_out_the_attacker_but_not_the_owner() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        setup_owner_bearer(&app, "adam", "supersecret123").await;

        let guesses: Vec<_> = (0..40)
            .map(|_| {
                let app = app.clone();
                tokio::spawn(async move { login(&app, "203.0.113.7", "adam", "wrongpassword").await.status() })
            })
            .collect();
        let mut checked = 0;
        for guess in guesses {
            match guess.await.unwrap() {
                StatusCode::UNAUTHORIZED => checked += 1,
                status => assert_eq!(status, StatusCode::TOO_MANY_REQUESTS),
            }
        }
        // The fifth checked guess answers with the lockout itself.
        assert_eq!(checked, 4);

        let locked = login(&app, "203.0.113.7", "adam", "supersecret123").await;
        assert_eq!(locked.status(), StatusCode::TOO_MANY_REQUESTS);
        let body = json_body(locked).await;
        assert_eq!(body["error"], "too_many_attempts");
        assert!(body["retry_after_secs"].as_i64().unwrap() > 200);

        let owner = login(&app, "192.168.1.10", "adam", "supersecret123").await;
        assert_eq!(owner.status(), StatusCode::OK);
    }

    #[tokio::test]
    async fn unknown_and_known_usernames_get_the_same_answers() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        setup_owner_bearer(&app, "adam", "supersecret123").await;
        let mut answers = Vec::new();
        for username in ["adam", "nobody"] {
            let mut seen = Vec::new();
            for _ in 0..5 {
                let res = login(&app, "203.0.113.7", username, "wrongpassword").await;
                seen.push((res.status(), json_body(res).await));
            }
            answers.push(seen);
        }
        assert_eq!(answers[0], answers[1]);
        assert_eq!(answers[1][3].0, StatusCode::UNAUTHORIZED);
        assert_eq!(answers[1][4].0, StatusCode::TOO_MANY_REQUESTS);
    }

    #[tokio::test]
    async fn wrong_current_password_is_403_limited_and_keeps_the_session() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let change = async |client: &str, current: &str| {
            send(
                &app,
                "POST",
                "/api/v1/auth/change-password",
                Some(&tok),
                Some(client),
                Some(json!({ "current_password": current, "new_password": "evenbetter456" })),
            )
            .await
        };

        for _ in 0..4 {
            let res = change("203.0.113.7", "wrongpassword").await;
            assert_eq!(res.status(), StatusCode::FORBIDDEN);
            assert_eq!(json_body(res).await["error"], "invalid_current_password");
        }
        let me = send(&app, "GET", "/api/v1/auth/me", Some(&tok), None, None).await;
        assert_eq!(me.status(), StatusCode::OK);

        for current in ["wrongpassword", "supersecret123"] {
            let res = change("203.0.113.7", current).await;
            assert_eq!(res.status(), StatusCode::TOO_MANY_REQUESTS);
            assert!(json_body(res).await["retry_after_secs"].as_i64().unwrap() > 200);
        }
        assert_eq!(change("192.168.1.10", "supersecret123").await.status(), StatusCode::OK);
    }

    #[tokio::test]
    async fn api_keys_carry_a_scope() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let create =
            async |body| send(&app, "POST", "/api/v1/auth/api-keys", Some(&tok), None, Some(body)).await;

        let default = json_body(create(json!({ "label": "script" })).await).await;
        assert_eq!(default["scope"], "full");
        let discord = json_body(create(json!({ "label": "Discord", "scope": "now_playing" })).await).await;
        assert_eq!(discord["scope"], "now_playing");
        for scope in ["upload", "admin", ""] {
            let res = create(json!({ "label": "x", "scope": scope })).await;
            assert_eq!(res.status(), StatusCode::BAD_REQUEST, "{scope}");
        }

        let list = json_body(send(&app, "GET", "/api/v1/auth/api-keys", Some(&tok), None, None).await).await;
        let mut scopes: Vec<_> = list["api_keys"]
            .as_array()
            .unwrap()
            .iter()
            .map(|k| (k["label"].as_str().unwrap(), k["scope"].as_str().unwrap()))
            .collect();
        scopes.sort_unstable();
        assert_eq!(scopes, [("Discord", "now_playing"), ("script", "full")]);

        let key = discord["token"].as_str().unwrap();
        let playing = send(&app, "GET", "/api/v1/now-playing", Some(key), None, None).await;
        assert_eq!(playing.status(), StatusCode::OK);
        let tracks = send(&app, "GET", "/api/v1/tracks", Some(key), None, None).await;
        assert_eq!(tracks.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn deleting_a_user_hands_private_libraries_to_the_admin() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let (_, alice_id) = register_member(&app, &owner, "alice").await;
        let (_, bob_id) = register_member(&app, &owner, "bob").await;
        let me = json_body(send(&app, "GET", "/api/v1/auth/me", Some(&owner), None, None).await).await;
        let owner_id = me["user"]["id"].as_str().unwrap().to_string();
        state
            .db
            .with_conn(|c| {
                c.execute(
                    "INSERT INTO libraries VALUES ('vault', 'Vault', '/vault', ?1, 0, 0),
                                                  ('family', 'Family', '/family', ?1, 1, 0)",
                    params![alice_id],
                )?;
                c.execute(
                    "INSERT INTO library_members VALUES ('vault', ?1, 'read'), ('vault', ?2, 'write')",
                    params![owner_id, bob_id],
                )
            })
            .unwrap();

        let uri = format!("/api/v1/admin/users/{alice_id}");
        let res = send(&app, "DELETE", &uri, Some(&owner), None, None).await;
        assert_eq!(res.status(), StatusCode::NO_CONTENT);

        let owner_of = |id: &str| -> Option<String> {
            state
                .db
                .with_conn(|c| {
                    c.query_row("SELECT owner_user_id FROM libraries WHERE id = ?1", params![id], |r| r.get(0))
                })
                .unwrap()
        };
        assert_eq!(owner_of("vault"), Some(owner_id));
        assert_eq!(owner_of("family"), None);
        let members: Vec<String> = state
            .db
            .with_conn(|c| {
                c.prepare("SELECT user_id FROM library_members WHERE library_id = 'vault'")?
                    .query_map([], |r| r.get(0))?
                    .collect()
            })
            .unwrap();
        assert_eq!(members, [bob_id]);
        let libs = json_body(send(&app, "GET", "/api/v1/libraries", Some(&owner), None, None).await).await;
        assert_eq!(libs["libraries"].as_array().unwrap().len(), 2);
    }

    #[tokio::test]
    async fn the_first_account_can_be_left_to_the_machine_itself() {
        let (_dir, mut state) = test_state();
        state.config.local_setup = true;
        let app = build_app(state.clone());
        for (peer, status) in [("192.168.1.9:40000", StatusCode::FORBIDDEN), ("127.0.0.1:40000", StatusCode::CREATED)] {
            let peer: SocketAddr = peer.parse().unwrap();
            let body = json!({ "username": "adam", "password": "supersecret123", "mode": "bearer" });
            let req = Request::builder()
                .method("POST")
                .uri("/api/v1/setup")
                .extension(ConnectInfo(peer))
                .header(header::CONTENT_TYPE, "application/json")
                .body(Body::from(body.to_string()))
                .unwrap();
            assert_eq!(app.clone().oneshot(req).await.unwrap().status(), status, "{peer}");
        }
    }

    #[tokio::test]
    async fn setup_reports_a_bad_library_path_and_can_be_repeated() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let music = tempdir().unwrap();
        let file = music.path().join("file.txt");
        std::fs::write(&file, "x").unwrap();
        let setup = async |path: &std::path::Path| {
            send(
                &app,
                "POST",
                "/api/v1/setup",
                None,
                None,
                Some(json!({
                    "username": "adam", "password": "supersecret123", "library_path": path, "mode": "bearer"
                })),
            )
            .await
        };

        for bad in [music.path().join("missing"), file.clone()] {
            let res = setup(&bad).await;
            assert_eq!(res.status(), StatusCode::UNPROCESSABLE_ENTITY);
            assert_eq!(json_body(res).await, json!({ "error": "invalid_library_path" }));
            assert_eq!(state.db.user_count().unwrap(), 0);
        }
        assert_eq!(setup(music.path()).await.status(), StatusCode::CREATED);
        let libraries: i64 = state
            .db
            .with_conn(|c| c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get(0)))
            .unwrap();
        assert_eq!(libraries, 1);
    }

    #[tokio::test]
    async fn taken_username_does_not_use_up_the_invite() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let invite = send(&app, "POST", "/api/v1/admin/invites", Some(&owner), None, Some(json!({}))).await;
        let code = json_body(invite).await["code"].as_str().unwrap().to_string();
        let register = async |username: &str| {
            let body = json!({ "invite_code": code, "username": username, "password": "memberpassword1" });
            send(&app, "POST", "/api/v1/auth/register", None, None, Some(body)).await
        };
        let taken = register("Adam").await;
        assert_eq!(taken.status(), StatusCode::CONFLICT);
        assert_eq!(json_body(taken).await["error"], "username_taken");
        assert_eq!(register("alice").await.status(), StatusCode::CREATED);
        assert_eq!(register("bob").await.status(), StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn a_new_password_revokes_keys_with_all_rights() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let (member, _) = register_member(&app, &tok, "alice").await;
        let key = async |owner: &str, scope: &str| {
            let body = json!({ "label": scope, "scope": scope });
            let res = send(&app, "POST", "/api/v1/auth/api-keys", Some(owner), None, Some(body)).await;
            json_body(res).await["token"].as_str().unwrap().to_string()
        };
        let full = [key(&tok, "full").await, key(&tok, "full").await];
        let playing = key(&tok, "now_playing").await;
        let others = key(&member, "full").await;
        let session = json_body(login(&app, "192.168.1.10", "adam", "supersecret123").await).await;
        let session = session["token"].as_str().unwrap();
        state
            .db
            .with_conn(|c| {
                c.execute("INSERT INTO libraries VALUES ('lib', 'Music', '/music', NULL, 1, 0)", [])
            })
            .unwrap();
        let me = json_body(send(&app, "GET", "/api/v1/auth/me", Some(&tok), None, None).await).await;
        let owner_id = me["user"]["id"].as_str().unwrap();
        crate::auth::create_importer_callback_token(&state.db, owner_id, "lib", 3600).unwrap();

        let body = json!({ "current_password": "supersecret123", "new_password": "evenbetter456" });
        let res = send(&app, "POST", "/api/v1/auth/change-password", Some(&tok), None, Some(body)).await;
        assert_eq!(res.status(), StatusCode::OK);
        assert_eq!(json_body(res).await, json!({ "revoked_api_keys": 2 }));

        let status = async |uri: &str, token: &str| send(&app, "GET", uri, Some(token), None, None).await.status();
        for gone in [&full[0], &full[1], session] {
            assert_eq!(status("/api/v1/auth/me", gone).await, StatusCode::UNAUTHORIZED);
        }
        for kept in [&tok, &others] {
            assert_eq!(status("/api/v1/auth/me", kept).await, StatusCode::OK);
        }
        assert_eq!(status("/api/v1/now-playing", &playing).await, StatusCode::OK);
        let uploads: i64 = state
            .db
            .with_conn(|c| c.query_row("SELECT COUNT(*) FROM sessions WHERE scope = 'upload'", [], |r| r.get(0)))
            .unwrap();
        assert_eq!(uploads, 1);
    }

    #[tokio::test]
    async fn invites_end_with_the_rights_of_their_creator() {
        for change in [json!({ "disabled": true }), json!({ "role": "member" })] {
            let (_dir, state) = test_state();
            let app = build_app(state);
            let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
            let (admin, admin_id) = register_member(&app, &owner, "alice").await;
            let uri = format!("/api/v1/admin/users/{admin_id}");
            let patch = async |body| send(&app, "PATCH", &uri, Some(&owner), None, Some(body)).await.status();
            assert_eq!(patch(json!({ "role": "admin" })).await, StatusCode::OK);
            let invite = async |token: &str| {
                let body = Some(json!({ "role": "admin" }));
                let res = send(&app, "POST", "/api/v1/admin/invites", Some(token), None, body).await;
                json_body(res).await["code"].as_str().unwrap().to_string()
            };
            let theirs = invite(&admin).await;
            let own = invite(&owner).await;

            assert_eq!(patch(json!({ "disabled": false })).await, StatusCode::OK);
            assert_eq!(patch(change).await, StatusCode::OK);
            let register = async |code: &str, username: &str| {
                let body = json!({ "invite_code": code, "username": username, "password": "memberpassword1" });
                send(&app, "POST", "/api/v1/auth/register", None, None, Some(body)).await.status()
            };
            assert_eq!(register(&theirs, "mallory").await, StatusCode::BAD_REQUEST);
            assert_eq!(register(&own, "bob").await, StatusCode::CREATED);
        }
    }
}
