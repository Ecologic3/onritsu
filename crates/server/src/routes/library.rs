use crate::AppState;
use crate::library::{create_library, delete_library, list_libraries, scan_library};
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use serde::Deserialize;
use std::path::PathBuf;

#[derive(Deserialize)]
pub struct CreateLibraryRequest {
    pub name: String,
    pub root_path: String,
    #[serde(default = "default_true")]
    pub is_shared: bool,
}

fn default_true() -> bool {
    true
}

pub async fn get_libraries(State(state): State<AppState>) -> impl IntoResponse {
    match list_libraries(&state.db) {
        Ok(libs) => (StatusCode::OK, Json(serde_json::json!({ "libraries": libs }))).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn post_library(
    State(state): State<AppState>,
    Json(body): Json<CreateLibraryRequest>,
) -> impl IntoResponse {
    if body.name.trim().is_empty() || body.root_path.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "name and root_path are required" })),
        )
            .into_response();
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let name = body.name;
    let root = PathBuf::from(body.root_path);
    let is_shared = body.is_shared;

    let res = tokio::task::spawn_blocking(move || -> anyhow::Result<_> {
        let lib = create_library(&db, &name, &root, None, is_shared)?;
        let report = scan_library(&db, &cache_dir, &lib.id)?;
        let updated = list_libraries(&db)?
            .into_iter()
            .find(|l| l.id == lib.id)
            .unwrap_or(lib);
        Ok((updated, report))
    })
    .await;

    match res {
        Ok(Ok((library, scan))) => (
            StatusCode::CREATED,
            Json(serde_json::json!({ "library": library, "scan": scan })),
        )
            .into_response(),
        Ok(Err(err)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn post_scan_library(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();

    let res = tokio::task::spawn_blocking(move || scan_library(&db, &cache_dir, &id)).await;

    match res {
        Ok(Ok(report)) => (StatusCode::OK, Json(report)).into_response(),
        Ok(Err(err)) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn remove_library(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match delete_library(&state.db, &id) {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "library_not_found" })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}
