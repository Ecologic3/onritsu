use crate::AppState;
use crate::auth::{AuthUser, user_can_manage_library};
use crate::library::{
    create_library, delete_library, list_libraries_for_user, scan_library,
};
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
    #[serde(default)]
    pub is_shared: bool,
}

pub async fn get_libraries(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    match list_libraries_for_user(&state.db, &user.id) {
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
    user: AuthUser,
    Json(body): Json<CreateLibraryRequest>,
) -> impl IntoResponse {
    if body.name.trim().is_empty() || body.root_path.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "name and root_path are required" })),
        )
            .into_response();
    }

    if body.is_shared && !user.is_admin() {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "only admins can create shared libraries" })),
        )
            .into_response();
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let name = body.name;
    let root = PathBuf::from(body.root_path);
    let is_shared = body.is_shared;
    let owner_id = user.id.clone();

    let res = tokio::task::spawn_blocking(move || -> anyhow::Result<_> {
        let lib = create_library(&db, &name, &root, Some(&owner_id), is_shared)?;
        let report = scan_library(&db, &cache_dir, &lib.id)?;
        let updated = list_libraries_for_user(&db, &owner_id)?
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
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match user_can_manage_library(&state.db, &user, &id) {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::FORBIDDEN,
                Json(serde_json::json!({ "error": "forbidden" })),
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
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match user_can_manage_library(&state.db, &user, &id) {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::FORBIDDEN,
                Json(serde_json::json!({ "error": "forbidden" })),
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
