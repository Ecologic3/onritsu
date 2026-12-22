use crate::AppState;
use crate::auth::{AdminUser, AuthUser, create_session, user_can_manage_library};
use crate::library::now_unix;
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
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
pub struct TriggerImportRequest {
    pub id: Option<String>,
    pub url: Option<String>,
    pub library_id: String,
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
        .build()?)
}

pub async fn list_importers(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let only_enabled = !user.is_admin();
    let res = state.db.with_conn(|c| {
        let sql = if only_enabled {
            "SELECT id, name, base_url, enabled, shared_secret IS NOT NULL, created_at
             FROM importers WHERE enabled = 1 ORDER BY created_at ASC"
        } else {
            "SELECT id, name, base_url, enabled, shared_secret IS NOT NULL, created_at
             FROM importers ORDER BY created_at ASC"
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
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
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let Ok(client) = sidecar_client() else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    let mut req = client.get(format!("{}/capabilities", imp.base_url));
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match res.json::<serde_json::Value>().await {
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
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let Ok(client) = sidecar_client() else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    let mut req = client
        .get(format!("{}/search", imp.base_url))
        .query(&[("q", query.q.as_str())]);
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match res.json::<serde_json::Value>().await {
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

pub async fn proxy_trigger_import(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    headers: HeaderMap,
    Json(body): Json<TriggerImportRequest>,
) -> impl IntoResponse {
    if !user_can_manage_library(&state.db, &user, &body.library_id).unwrap_or(false) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "cannot_write_to_library" })),
        )
            .into_response();
    }

    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let Ok((callback_token, _)) =
        create_session(&state.db, &user.id, "bearer", Some("importer-callback"))
    else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };

    let host = headers
        .get("host")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("127.0.0.1:8080");
    let scheme = headers
        .get("x-forwarded-proto")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("http");
    let callback_upload_url = format!(
        "{scheme}://{host}/api/v1/libraries/{}/upload",
        body.library_id
    );

    let Ok(client) = sidecar_client() else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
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
        Ok(res) if res.status().is_success() => match res.json::<serde_json::Value>().await {
            Ok(json) => (StatusCode::ACCEPTED, Json(json)).into_response(),
            Err(_) => StatusCode::BAD_GATEWAY.into_response(),
        },
        _ => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({ "error": "importer_trigger_failed" })),
        )
            .into_response(),
    }
}

pub async fn proxy_jobs(
    State(state): State<AppState>,
    _user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let imp = match load_importer(&state, &id) {
        Ok(Some(i)) if i.enabled => i,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let Ok(client) = sidecar_client() else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    let mut req = client.get(format!("{}/jobs", imp.base_url));
    if let Some(secret) = imp.shared_secret {
        req = req.bearer_auth(secret);
    }

    match req.send().await {
        Ok(res) if res.status().is_success() => match res.json::<serde_json::Value>().await {
            Ok(json) => (StatusCode::OK, Json(json)).into_response(),
            Err(_) => StatusCode::BAD_GATEWAY.into_response(),
        },
        _ => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({ "error": "importer_jobs_failed" })),
        )
            .into_response(),
    }
}
