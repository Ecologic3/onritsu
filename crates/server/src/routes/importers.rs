use crate::AppState;
use crate::auth::{
    AdminUser, AuthUser, ClientAddr, IMPORTER_CALLBACK_TTL_SECS, create_importer_callback_token,
    delete_session, is_secure_request, user_can_access_library, user_can_write_library,
};
use crate::config::PresetImporter;
use crate::db::Database;
use crate::library::now_unix;
use crate::routes::{internal_error, remote_body, remote_json};
use crate::wanted::{self, Imported};
use axum::body::Body;
use axum::extract::{Path, Query, State};
use axum::http::uri::Authority;
use axum::http::{HeaderMap, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::Json;
use reqwest::redirect::Policy;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;
use uuid::Uuid;

#[derive(Serialize)]
pub struct ImporterSummary {
    pub id: String,
    pub name: String,
    pub base_url: String,
    pub enabled: bool,
    pub has_secret: bool,
    pub created_at: i64,
}

#[derive(Deserialize)]
pub struct CreateImporterRequest {
    pub name: String,
    pub base_url: String,
    pub shared_secret: Option<String>,
    #[serde(default = "default_true")]
    pub enabled: bool,
}

fn default_true() -> bool {
    true
}

#[derive(Deserialize)]
pub struct SearchQuery {
    pub q: String,
}

#[derive(Deserialize)]
pub struct ItemCoverQuery {
    pub id: String,
}

#[derive(Deserialize)]
pub struct TriggerImportRequest {
    pub id: Option<String>,
    pub url: Option<String>,
    pub library_id: String,
}

/// Largest cover of a search result.
const MAX_ITEM_COVER_BYTES: usize = 2 * 1024 * 1024;

/// Largest export of another service. Some hold videos too, which the importer skips.
const MAX_EXPORT_BYTES: u64 = 2 * 1024 * 1024 * 1024;

/// Longest answer about an export: a few hundred thousand plays.
const MAX_LIBRARY_BYTES: usize = 64 * 1024 * 1024;

/// An importer may have to look up the names of thousands of songs.
const LIBRARY_TIMEOUT: Duration = Duration::from_secs(300);

/// The songs that came out of the imports since the server started. An importer knows its job but
/// not the song, so the upload with the token of the job connects the two.
#[derive(Clone, Default)]
pub struct Imports(Arc<Mutex<Vec<Import>>>);

struct Import {
    token_hash: String,
    importer_id: String,
    library_id: String,
    started_at: i64,
    job_id: Option<String>,
    track_id: Option<String>,
}

impl Imports {
    fn list(&self) -> MutexGuard<'_, Vec<Import>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn started(&self, token_hash: &str, importer_id: &str, library_id: &str) {
        let now = now_unix();
        let mut list = self.list();
        list.retain(|i| i.started_at + IMPORTER_CALLBACK_TTL_SECS > now);
        list.push(Import {
            token_hash: token_hash.to_string(),
            importer_id: importer_id.to_string(),
            library_id: library_id.to_string(),
            started_at: now,
            job_id: None,
            track_id: None,
        });
    }

    fn update(&self, token_hash: &str, change: impl FnOnce(&mut Import)) {
        if let Some(import) = self.list().iter_mut().find(|i| i.token_hash == token_hash) {
            change(import);
        }
    }

    pub fn uploaded(&self, token_hash: &str, track_id: String) {
        self.update(token_hash, |i| i.track_id = Some(track_id));
    }

    /// The library and the song of a finished job.
    fn track(&self, importer_id: &str, job_id: &str) -> Option<(String, String)> {
        let list = self.list();
        let import = list.iter().find(|i| i.importer_id == importer_id && i.job_id.as_deref() == Some(job_id))?;
        Some((import.library_id.clone(), import.track_id.clone()?))
    }
}

struct ImporterRow {
    base_url: String,
    shared_secret: Option<String>,
    enabled: bool,
}

fn load_importer(state: &AppState, id: &str) -> rusqlite::Result<Option<ImporterRow>> {
    state.db.with_conn(|c| {
        c.query_row(
            "SELECT base_url, shared_secret, enabled FROM importers WHERE id = ?1",
            params![id],
            |r| {
                Ok(ImporterRow {
                    base_url: r.get(0)?,
                    shared_secret: r.get(1)?,
                    enabled: r.get::<_, i64>(2)? != 0,
                })
            },
        )
        .optional()
    })
}

fn sidecar_client() -> anyhow::Result<reqwest::Client> {
    Ok(reqwest::Client::builder()
        .timeout(Duration::from_secs(20))
        // Only the address an admin entered is asked, and only it gets the callback token.
        .redirect(Policy::none())
        .build()?)
}

/// Base URL the sidecar uploads to. Falls back to the address the client itself used when the
/// server is bound to all interfaces and `ONRITSU_PUBLIC_URL` is unset.
fn callback_base_url(state: &AppState, headers: &HeaderMap, client: ClientAddr) -> Option<String> {
    if let Some(url) = state.config.callback_base_url() {
        return Some(url);
    }
    let header = |name: &str| headers.get(name).and_then(|v| v.to_str().ok());
    let forwarded = if client.via_proxy { header("x-forwarded-host") } else { None };
    let host = forwarded.or_else(|| header("host"))?.split(',').next()?.trim();
    let authority: Authority = host.parse().ok()?;
    if authority.host().is_empty() || authority.as_str().contains('@') {
        return None;
    }
    let scheme = if is_secure_request(headers) { "https" } else { "http" };
    Some(format!("{scheme}://{authority}"))
}

pub async fn list_importers(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let sql = if user.is_admin() {
            "SELECT id, name, base_url, enabled, shared_secret IS NOT NULL, created_at
             FROM importers ORDER BY created_at ASC"
        } else {
            "SELECT id, name, '', enabled, shared_secret IS NOT NULL, created_at
             FROM importers WHERE enabled = 1 ORDER BY created_at ASC"
        };
        let mut stmt = c.prepare(sql)?;
        let rows = stmt.query_map([], |r| {
            Ok(ImporterSummary {
                id: r.get(0)?,
                name: r.get(1)?,
                base_url: r.get(2)?,
                enabled: r.get::<_, i64>(3)? != 0,
                has_secret: r.get(4)?,
                created_at: r.get(5)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(importers) => (StatusCode::OK, Json(serde_json::json!({ "importers": importers }))).into_response(),
        Err(err) => internal_error("list_importers", err),
    }
}

/// Registers the importer that comes with the installation, and keeps its address up to date.
pub fn ensure_preset_importer(db: &Database, preset: &PresetImporter) -> rusqlite::Result<()> {
    db.with_conn(|c| {
        c.execute(
            "INSERT INTO importers (id, name, base_url, shared_secret, enabled, created_at)
             SELECT 'preset', ?1, ?2, ?3, 1, ?4
             WHERE NOT EXISTS (SELECT 1 FROM importers WHERE base_url = ?2 AND id <> 'preset')
             ON CONFLICT(id) DO UPDATE SET base_url = excluded.base_url, shared_secret = excluded.shared_secret",
            params![preset.name, preset.url, preset.secret, now_unix()],
        )
    })?;
    Ok(())
}

pub async fn create_importer(
    State(state): State<AppState>,
    AdminUser(_admin): AdminUser,
    Json(body): Json<CreateImporterRequest>,
) -> impl IntoResponse {
    let name = body.name.trim();
    let base_url = body.base_url.trim().trim_end_matches('/');
    if name.is_empty() || (!base_url.starts_with("http://") && !base_url.starts_with("https://")) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "name and valid http(s) base_url are required" })),
        )
            .into_response();
    }

    let id = Uuid::now_v7().to_string();
    let now = now_unix();
    let secret = body.shared_secret.filter(|s| !s.trim().is_empty());

    let res = state.db.with_conn(|c| {
        c.execute(
            "INSERT INTO importers (id, name, base_url, shared_secret, enabled, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![id, name, base_url, secret, if body.enabled { 1 } else { 0 }, now],
        )
    });

    match res {
        Ok(_) => (
            StatusCode::CREATED,
            Json(serde_json::json!({
                "importer": ImporterSummary {
                    id,
                    name: name.to_string(),
                    base_url: base_url.to_string(),
                    enabled: body.enabled,
                    has_secret: secret.is_some(),
                    created_at: now,
                }
            })),
        )
            .into_response(),
        Err(err) => internal_error("create_importer", err),
    }
}

pub async fn delete_importer(
    State(state): State<AppState>,
    AdminUser(_admin): AdminUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match state
        .db
        .with_conn(|c| c.execute("DELETE FROM importers WHERE id = ?1", params![id]))
    {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("delete_importer", err),
    }
}

pub async fn proxy_capabilities(
    State(state): State<AppState>,
    _user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("load_importer", err),
    };

    let client = match sidecar_client() {
        Ok(c) => c,
        Err(err) => return internal_error("sidecar_client", err),
    };
    let mut req = client.get(format!("{}/capabilities", imp.base_url));
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match remote_json::<serde_json::Value>(res).await {
            Ok(json) => (StatusCode::OK, Json(json)).into_response(),
            Err(_) => StatusCode::BAD_GATEWAY.into_response(),
        },
        _ => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({ "error": "importer_unreachable" })),
        )
            .into_response(),
    }
}

pub async fn proxy_search(
    State(state): State<AppState>,
    _user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<SearchQuery>,
) -> impl IntoResponse {
    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("load_importer", err),
    };

    let client = match sidecar_client() {
        Ok(c) => c,
        Err(err) => return internal_error("sidecar_client", err),
    };
    let mut req = client
        .get(format!("{}/search", imp.base_url))
        .query(&[("q", query.q.as_str())]);
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match remote_json::<serde_json::Value>(res).await {
            Ok(json) => (StatusCode::OK, Json(json)).into_response(),
            Err(_) => StatusCode::BAD_GATEWAY.into_response(),
        },
        _ => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({ "error": "importer_search_failed" })),
        )
            .into_response(),
    }
}

/// The cover of a search result. It comes from the importer, so clients never load pictures of
/// other servers.
pub async fn proxy_cover(
    State(state): State<AppState>,
    _user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<ItemCoverQuery>,
) -> impl IntoResponse {
    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("load_importer", err),
    };

    let client = match sidecar_client() {
        Ok(c) => c,
        Err(err) => return internal_error("sidecar_client", err),
    };
    let mut req = client
        .get(format!("{}/cover", imp.base_url))
        .query(&[("id", query.id.as_str())]);
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    let bytes = match req.send().await {
        Ok(res) if res.status().is_success() => remote_body(res, MAX_ITEM_COVER_BYTES).await.ok(),
        _ => None,
    };
    // The bytes decide, not what the importer says they are.
    let mime = match bytes.as_deref().map(image::guess_format) {
        Some(Ok(image::ImageFormat::Jpeg)) => "image/jpeg",
        Some(Ok(image::ImageFormat::Png)) => "image/png",
        Some(Ok(image::ImageFormat::WebP)) => "image/webp",
        _ => return StatusCode::NOT_FOUND.into_response(),
    };
    let headers = [(header::CONTENT_TYPE, mime), (header::CACHE_CONTROL, "private, max-age=86400")];
    (headers, bytes.unwrap_or_default()).into_response()
}

pub async fn proxy_trigger_import(
    State(state): State<AppState>,
    user: AuthUser,
    client_addr: ClientAddr,
    headers: HeaderMap,
    Path(id): Path<String>,
    Json(body): Json<TriggerImportRequest>,
) -> impl IntoResponse {
    match user_can_write_library(&state.db, &user, &body.library_id) {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::FORBIDDEN,
                Json(serde_json::json!({ "error": "cannot_write_to_library" })),
            )
                .into_response();
        }
        Err(err) => return internal_error("proxy_trigger_import", err),
    }

    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("load_importer", err),
    };

    let Some(callback_base) = callback_base_url(&state, &headers, client_addr) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "public_url_not_configured" })),
        )
            .into_response();
    };
    let callback_upload_url = format!(
        "{callback_base}/api/v1/libraries/{}/upload",
        body.library_id
    );

    let client = match sidecar_client() {
        Ok(c) => c,
        Err(err) => return internal_error("sidecar_client", err),
    };
    let (callback_token, callback_hash) = match create_importer_callback_token(
        &state.db,
        &user.id,
        &body.library_id,
        IMPORTER_CALLBACK_TTL_SECS,
    ) {
        Ok(t) => t,
        Err(err) => return internal_error("create_importer_callback_token", err),
    };
    state.imports.started(&callback_hash, &id, &body.library_id);
    let mut req = client.post(format!("{}/import", imp.base_url)).json(&serde_json::json!({
        "id": body.id,
        "url": body.url,
        "library_id": body.library_id,
        "callback_upload_url": callback_upload_url,
        "callback_token": callback_token,
    }));
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match remote_json::<serde_json::Value>(res).await {
            Ok(json) => {
                let job_id = json["job_id"].as_str().map(str::to_string);
                state.imports.update(&callback_hash, |i| i.job_id = job_id);
                (StatusCode::ACCEPTED, Json(json)).into_response()
            }
            Err(_) => StatusCode::BAD_GATEWAY.into_response(),
        },
        outcome => {
            // Refused for sure: nobody needs the token. After a timeout the job may still run.
            let refused = outcome.err().is_none_or(|err| err.is_connect());
            if refused {
                let _ = delete_session(&state.db, &callback_hash);
            }
            (
                StatusCode::BAD_GATEWAY,
                Json(serde_json::json!({ "error": "importer_trigger_failed" })),
            )
                .into_response()
        }
    }
}

/// Adds the `track_id` to the jobs whose song the user can hear.
fn name_tracks(state: &AppState, user: &AuthUser, importer_id: &str, answer: &mut serde_json::Value) {
    let jobs = answer.get_mut("jobs").and_then(|jobs| jobs.as_array_mut());
    for job in jobs.into_iter().flatten().filter_map(|job| job.as_object_mut()) {
        job.remove("track_id");
        let track = job.get("id").and_then(|id| id.as_str()).and_then(|id| state.imports.track(importer_id, id));
        if let Some((library_id, track_id)) = track
            && user_can_access_library(&state.db, user, &library_id).unwrap_or(false)
        {
            job.insert("track_id".to_string(), track_id.into());
        }
    }
}

pub async fn proxy_jobs(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("load_importer", err),
    };

    let client = match sidecar_client() {
        Ok(c) => c,
        Err(err) => return internal_error("sidecar_client", err),
    };
    let mut req = client.get(format!("{}/jobs", imp.base_url));
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match remote_json::<serde_json::Value>(res).await {
            Ok(mut json) => {
                name_tracks(&state, &user, &id, &mut json);
                (StatusCode::OK, Json(json)).into_response()
            }
            Err(_) => StatusCode::BAD_GATEWAY.into_response(),
        },
        _ => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({ "error": "importer_jobs_failed" })),
        )
            .into_response(),
    }
}

/// Hands the export of another service to the importer that can read it, and takes in what is in it.
pub async fn proxy_library(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    headers: HeaderMap,
    body: Body,
) -> Response {
    let refuse = |status: StatusCode, error: &str| (status, Json(serde_json::json!({ "error": error }))).into_response();
    let size = headers.get(header::CONTENT_LENGTH).and_then(|v| v.to_str().ok()?.parse::<u64>().ok());
    let Some(size) = size else { return StatusCode::LENGTH_REQUIRED.into_response() };
    if size > MAX_EXPORT_BYTES {
        return refuse(StatusCode::PAYLOAD_TOO_LARGE, "payload_too_large");
    }
    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("load_importer", err),
    };

    let client = match sidecar_client() {
        Ok(c) => c,
        Err(err) => return internal_error("sidecar_client", err),
    };
    let mut req = client
        .post(format!("{}/library", imp.base_url))
        .timeout(LIBRARY_TIMEOUT)
        .header(header::CONTENT_TYPE, "application/octet-stream")
        .header(header::CONTENT_LENGTH, size)
        .body(reqwest::Body::wrap_stream(body.into_data_stream()));
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    let answer = match req.send().await {
        Ok(res) if res.status().is_success() => remote_body(res, MAX_LIBRARY_BYTES).await.ok(),
        // Only the importer knows what is wrong with the file.
        Ok(res) => {
            let answer = remote_json::<serde_json::Value>(res).await.unwrap_or_default();
            let error = answer["error"].as_str().filter(|text| (1..=200).contains(&text.len()));
            return refuse(StatusCode::BAD_GATEWAY, error.unwrap_or("importer_library_failed"));
        }
        Err(_) => return refuse(StatusCode::BAD_GATEWAY, "importer_library_failed"),
    };
    let db = state.db.clone();
    let import = move || {
        let data = answer.and_then(|answer| serde_json::from_slice::<Imported>(&answer).ok())?;
        Some(wanted::import(&db, &user.id, &data))
    };
    match tokio::task::spawn_blocking(import).await {
        Ok(Some(Ok(report))) => (StatusCode::OK, Json(report)).into_response(),
        Ok(None) => refuse(StatusCode::BAD_GATEWAY, "bad_response"),
        Ok(Some(Err(err))) => internal_error("proxy_library", err),
        Err(err) => internal_error("proxy_library", err),
    }
}

#[cfg(test)]
mod tests {
    use crate::tests::{json_body, register_member, send, setup_owner_bearer, test_state};
    use crate::{AppState, build_app};
    use axum::body::Body;
    use super::{PresetImporter, ensure_preset_importer};
    use axum::extract::ConnectInfo;
    use axum::http::{Request, StatusCode, header};
    use axum::response::Response;
    use axum::routing::{get, post};
    use axum::{Json, Router};
    use rusqlite::params;
    use serde_json::{Value, json};
    use std::net::SocketAddr;
    use tower::ServiceExt;

    /// Sidecar that answers with the request body it got.
    async fn echo_sidecar() -> String {
        let app = Router::new().route("/import", post(|Json(body): Json<Value>| async { Json(body) }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        format!("http://{addr}")
    }

    fn add_importer(state: &AppState, base_url: &str) {
        state
            .db
            .with_conn(|c| {
                c.execute(
                    "INSERT INTO importers VALUES ('side', 'Sidecar', ?1, NULL, 1, 0)",
                    params![base_url],
                )?;
                c.execute(
                    "INSERT INTO libraries VALUES ('lib', 'Music', '/music', (SELECT id FROM users LIMIT 1), 0, 0)",
                    [],
                )
            })
            .unwrap();
    }

    async fn trigger(app: &Router, token: &str, headers: &[(&str, &str)]) -> Response {
        let peer: SocketAddr = "127.0.0.1:40000".parse().unwrap();
        let mut req = Request::builder()
            .method("POST")
            .uri("/api/v1/importers/side/import")
            .extension(ConnectInfo(peer))
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json");
        for (name, value) in headers {
            req = req.header(*name, *value);
        }
        let body = Body::from(json!({ "id": "1", "library_id": "lib" }).to_string());
        app.clone().oneshot(req.body(body).unwrap()).await.unwrap()
    }

    fn callback_tokens(state: &AppState) -> i64 {
        state
            .db
            .with_conn(|c| c.query_row("SELECT COUNT(*) FROM sessions WHERE scope = 'upload'", [], |r| r.get(0)))
            .unwrap()
    }

    #[test]
    fn the_importer_of_the_installation_registers_itself_once() {
        let (_dir, state) = test_state();
        let preset = |url: &str, secret: &str| PresetImporter {
            url: url.into(),
            name: "Songs".into(),
            secret: Some(secret.into()),
        };
        let all = || -> Vec<(String, String, String, bool)> {
            state
                .db
                .with_conn(|c| {
                    c.prepare("SELECT name, base_url, COALESCE(shared_secret, ''), enabled FROM importers ORDER BY id")?
                        .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))?
                        .collect()
                })
                .unwrap()
        };
        ensure_preset_importer(&state.db, &preset("http://127.0.0.1:1000", "a")).unwrap();
        state.db.with_conn(|c| c.execute("UPDATE importers SET name = 'Mine', enabled = 0", [])).unwrap();
        ensure_preset_importer(&state.db, &preset("http://127.0.0.1:2000", "b")).unwrap();
        // A changed name and the switch stay.
        assert_eq!(all(), [("Mine".into(), "http://127.0.0.1:2000".into(), "b".into(), false)]);

        state.db.with_conn(|c| c.execute("DELETE FROM importers", [])).unwrap();
        let by_hand = "INSERT INTO importers VALUES ('side', 'By hand', 'http://127.0.0.1:2000', NULL, 1, 0)";
        state.db.with_conn(|c| c.execute(by_hand, [])).unwrap();
        ensure_preset_importer(&state.db, &preset("http://127.0.0.1:2000", "b")).unwrap();
        assert_eq!(all().len(), 1);
    }

    #[tokio::test]
    async fn callback_url_follows_the_request_when_bound_to_all_interfaces() {
        let (_dir, mut state) = test_state();
        state.config.bind_addr = "0.0.0.0:8080".parse().unwrap();
        let app = build_app(state.clone());
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        add_importer(&state, &echo_sidecar().await);

        for (headers, base) in [
            (vec![("host", "192.168.1.5:8080")], "http://192.168.1.5:8080"),
            (
                vec![("host", "music.lan"), ("x-forwarded-proto", "https"), ("x-forwarded-host", "music.lan:8443")],
                "https://music.lan:8443",
            ),
        ] {
            let res = trigger(&app, &tok, &headers).await;
            assert_eq!(res.status(), StatusCode::ACCEPTED);
            let sent = json_body(res).await;
            assert_eq!(sent["callback_upload_url"], format!("{base}/api/v1/libraries/lib/upload"));
        }

        let tokens = callback_tokens(&state);
        for headers in [vec![], vec![("host", "user@evil.example")]] {
            let res = trigger(&app, &tok, &headers).await;
            assert_eq!(res.status(), StatusCode::BAD_REQUEST);
            assert_eq!(json_body(res).await["error"], "public_url_not_configured");
        }
        assert_eq!(callback_tokens(&state), tokens);
    }

    #[tokio::test]
    async fn write_members_import_and_the_token_only_uploads_there() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let (member, member_id) = register_member(&app, &owner, "alice").await;
        add_importer(&state, &echo_sidecar().await);

        assert_eq!(trigger(&app, &member, &[]).await.status(), StatusCode::FORBIDDEN);
        state
            .db
            .with_conn(|c| c.execute("INSERT INTO library_members VALUES ('lib', ?1, 'write')", params![member_id]))
            .unwrap();
        let res = trigger(&app, &member, &[]).await;
        assert_eq!(res.status(), StatusCode::ACCEPTED);
        let token = json_body(res).await["callback_token"].as_str().unwrap().to_string();
        let me = crate::tests::send(&app, "GET", "/api/v1/auth/me", Some(&token), None, None).await;
        assert_eq!(me.status(), StatusCode::FORBIDDEN);
        assert_eq!(json_body(me).await["error"], "insufficient_scope");
    }

    #[tokio::test]
    async fn unreachable_sidecar_leaves_no_token_behind() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        add_importer(&state, "http://127.0.0.1:9");
        let res = trigger(&app, &tok, &[]).await;
        assert_eq!(res.status(), StatusCode::BAD_GATEWAY);
        assert_eq!(callback_tokens(&state), 0);
    }

    #[tokio::test]
    async fn redirects_and_endless_answers_of_a_sidecar_are_refused() {
        let elsewhere = echo_sidecar().await;
        let to = format!("{elsewhere}/import");
        let sidecar = Router::new()
            .route("/import", post(move || async move { axum::response::Redirect::temporary(&to) }))
            .route("/jobs", get(|| async { Json("x".repeat(crate::routes::MAX_REMOTE_JSON_BYTES)) }))
            .route("/search", get(|| async { Json("x".repeat(crate::routes::MAX_REMOTE_JSON_BYTES - 2)) }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, sidecar).await.unwrap() });

        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        add_importer(&state, &url);
        assert_eq!(trigger(&app, &tok, &[]).await.status(), StatusCode::BAD_GATEWAY);
        assert_eq!(callback_tokens(&state), 0);
        for (path, status) in [("jobs", StatusCode::BAD_GATEWAY), ("search?q=x", StatusCode::OK)] {
            let uri = format!("/api/v1/importers/side/{path}");
            assert_eq!(send(&app, "GET", &uri, Some(&tok), None, None).await.status(), status, "{path}");
        }
    }

    async fn serve(sidecar: Router) -> String {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, sidecar).await.unwrap() });
        format!("http://{addr}")
    }

    #[tokio::test]
    async fn a_finished_job_names_its_song_to_those_who_can_hear_it() {
        let sidecar = Router::new()
            .route(
                "/import",
                post(|Json(body): Json<Value>| async move {
                    Json(json!({ "job_id": "j1", "token": body["callback_token"] }))
                }),
            )
            .route(
                "/jobs",
                get(|| async {
                    Json(json!({ "jobs": [
                        { "id": "j1", "status": "done", "track_id": "made up" },
                        { "id": "j2", "status": "done", "track_id": "made up" },
                        "broken",
                    ]}))
                }),
            );
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let (member, member_id) = register_member(&app, &owner, "alice").await;
        add_importer(&state, &serve(sidecar).await);
        let music = tempfile::tempdir().unwrap();
        state
            .db
            .with_conn(|c| c.execute("UPDATE libraries SET root_path = ?1", params![music.path().to_str()]))
            .unwrap();
        let jobs = async |token: &str| {
            let res = send(&app, "GET", "/api/v1/importers/side/jobs", Some(token), None, None).await;
            json_body(res).await["jobs"].clone()
        };

        let res = trigger(&app, &owner, &[]).await;
        let callback = json_body(res).await["token"].as_str().unwrap().to_string();
        assert_eq!(jobs(&owner).await[0].get("track_id"), None);

        let song = crate::tests::minimal_wav_bytes();
        for status in [StatusCode::CREATED, StatusCode::OK] {
            let mut body = b"--XX\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n\r\n".to_vec();
            body.extend_from_slice(&song);
            body.extend_from_slice(b"\r\n--XX--\r\n");
            let req = Request::builder()
                .method("POST")
                .uri("/api/v1/libraries/lib/upload")
                .header(header::AUTHORIZATION, format!("Bearer {callback}"))
                .header(header::CONTENT_TYPE, "multipart/form-data; boundary=XX")
                .body(Body::from(body))
                .unwrap();
            assert_eq!(app.clone().oneshot(req).await.unwrap().status(), status);
        }

        let tracks = json_body(send(&app, "GET", "/api/v1/tracks", Some(&owner), None, None).await).await;
        let seen = jobs(&owner).await;
        assert_eq!(seen[0]["track_id"], tracks["tracks"][0]["id"]);
        assert!(seen[0]["track_id"].is_string());
        assert_eq!((seen[1].get("track_id"), &seen[2]), (None, &json!("broken")));
        assert_eq!(jobs(&member).await[0].get("track_id"), None);
        state
            .db
            .with_conn(|c| c.execute("INSERT INTO library_members VALUES ('lib', ?1, 'read')", params![member_id]))
            .unwrap();
        assert_eq!(jobs(&member).await[0]["track_id"], seen[0]["track_id"]);
    }

    #[tokio::test]
    async fn answers_without_a_list_of_jobs_pass_unchanged() {
        for answer in [json!("text"), json!([1]), json!({ "jobs": "none" }), Value::Null] {
            let sent = answer.clone();
            let (_dir, state) = test_state();
            let app = build_app(state.clone());
            let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
            add_importer(&state, &serve(Router::new().route("/jobs", get(move || async { Json(sent) }))).await);
            let res = send(&app, "GET", "/api/v1/importers/side/jobs", Some(&owner), None, None).await;
            assert_eq!((res.status(), json_body(res).await), (StatusCode::OK, answer));
        }
    }

    #[tokio::test]
    async fn an_importer_reads_the_export_of_its_service() {
        let sidecar = Router::new().route(
            "/library",
            post(|headers: axum::http::HeaderMap, body: axum::body::Bytes| async move {
                assert_eq!(headers[header::CONTENT_LENGTH], body.len().to_string());
                match &body[..] {
                    b"zip" => (
                        StatusCode::OK,
                        Json(json!({ "songs": [["Glass", "Vela", null], ["Iron", "Vela", "Ore"]],
                            "playlists": [{ "name": "Metal", "songs": [1, 0] }], "favorites": [], "plays": [] })),
                    ),
                    b"odd" => (StatusCode::OK, Json(json!({ "songs": "none" }))),
                    b"other" => (StatusCode::BAD_GATEWAY, Json(json!({ "error": "No Side data" }))),
                    _ => (StatusCode::NOT_FOUND, Json(json!("x"))),
                }
            }),
        );
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let (member, _) = register_member(&app, &owner, "alice").await;
        add_importer(&state, &serve(sidecar).await);
        let import = async |id: &str, token: &str, content: &'static str, size: Option<&str>| {
            let mut req = Request::builder()
                .method("POST")
                .uri(format!("/api/v1/importers/{id}/library"))
                .header(header::AUTHORIZATION, format!("Bearer {token}"));
            if let Some(size) = size {
                req = req.header(header::CONTENT_LENGTH, size);
            }
            let res = app.clone().oneshot(req.body(Body::from(content)).unwrap()).await.unwrap();
            (res.status(), json_body(res).await)
        };

        let (status, report) = import("side", &member, "zip", Some("3")).await;
        assert_eq!((status, &report["songs"], &report["playlists"]), (StatusCode::OK, &json!({ "matched": 0, "total": 2 }), &json!(1)));
        let wanted = json_body(send(&app, "GET", "/api/v1/wanted-songs", Some(&member), None, None).await).await;
        assert_eq!(wanted["songs"].as_array().unwrap().len(), 2);
        let wanted = json_body(send(&app, "GET", "/api/v1/wanted-songs", Some(&owner), None, None).await).await;
        assert_eq!(wanted["songs"], json!([]));

        for (content, error) in [("other", "No Side data"), ("odd", "bad_response"), ("old", "importer_library_failed")] {
            let size = content.len().to_string();
            assert_eq!(import("side", &owner, content, Some(&size)).await, (StatusCode::BAD_GATEWAY, json!({ "error": error })));
        }
        let too_large = (super::MAX_EXPORT_BYTES + 1).to_string();
        assert_eq!(import("side", &owner, "zip", Some(&too_large)).await.0, StatusCode::PAYLOAD_TOO_LARGE);
        for (id, size, status) in [("side", None, StatusCode::LENGTH_REQUIRED), ("none", Some("3"), StatusCode::NOT_FOUND)] {
            let mut req = Request::builder()
                .method("POST")
                .uri(format!("/api/v1/importers/{id}/library"))
                .header(header::AUTHORIZATION, format!("Bearer {owner}"));
            if let Some(size) = size {
                req = req.header(header::CONTENT_LENGTH, size);
            }
            assert_eq!(app.clone().oneshot(req.body(Body::from("zip")).unwrap()).await.unwrap().status(), status);
        }
    }

    #[tokio::test]
    async fn only_pictures_pass_as_covers() {
        const PNG: &[u8] = b"\x89PNG\r\n\x1a\n....";
        let sidecar = Router::new().route(
            "/cover",
            get(|axum::extract::RawQuery(query): axum::extract::RawQuery| async move {
                let html = (header::CONTENT_TYPE, "text/html");
                match query.as_deref() {
                    Some("id=a%26b") => (StatusCode::OK, [html], PNG.to_vec()),
                    Some("id=page") => (StatusCode::OK, [(header::CONTENT_TYPE, "image/png")], b"<script>".to_vec()),
                    Some("id=big") => (StatusCode::OK, [html], [PNG, &[0; super::MAX_ITEM_COVER_BYTES]].concat()),
                    _ => (StatusCode::NOT_FOUND, [html], PNG.to_vec()),
                }
            }),
        );
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        add_importer(&state, &serve(sidecar).await);
        let cover = async |id: &str, token: Option<&str>| {
            send(&app, "GET", &format!("/api/v1/importers/side/cover?id={id}"), token, None, None).await
        };
        let res = cover("a%26b", Some(&owner)).await;
        assert_eq!((res.status(), &res.headers()[header::CONTENT_TYPE]), (StatusCode::OK, &"image/png".parse().unwrap()));
        assert_eq!(axum::body::to_bytes(res.into_body(), 1024).await.unwrap(), PNG);
        for id in ["page", "big", "unknown"] {
            assert_eq!(cover(id, Some(&owner)).await.status(), StatusCode::NOT_FOUND, "{id}");
        }
        assert_eq!(cover("a%26b", None).await.status(), StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn only_admins_see_the_address_of_an_importer() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let (member, _) = register_member(&app, &owner, "alice").await;
        add_importer(&state, "http://127.0.0.1:9");
        for (token, address) in [(owner, "http://127.0.0.1:9"), (member, "")] {
            let list = json_body(send(&app, "GET", "/api/v1/importers", Some(&token), None, None).await).await;
            assert_eq!(list["importers"][0]["base_url"], address);
            assert_eq!(list["importers"][0]["name"], "Sidecar");
        }
    }
}
