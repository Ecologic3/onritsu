pub mod auth;
pub mod library;
pub mod stream;
pub mod tracks;

use crate::AppState;
use axum::extract::State;
use axum::http::{StatusCode, Uri, header};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use axum::{Json, Router};
use rust_embed::RustEmbed;
use serde::Serialize;

#[derive(RustEmbed)]
#[folder = "../../web/dist"]
struct WebAssets;

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
    name: &'static str,
    version: &'static str,
    setup_required: bool,
    track_count: i64,
}

async fn health(State(state): State<AppState>) -> Result<Json<HealthResponse>, StatusCode> {
    let users = state
        .db
        .user_count()
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
    let tracks = state
        .db
        .track_count()
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;

    Ok(Json(HealthResponse {
        status: "ok",
        name: "onritsu",
        version: env!("CARGO_PKG_VERSION"),
        setup_required: users == 0,
        track_count: tracks,
    }))
}

async fn api_not_found() -> impl IntoResponse {
    (
        StatusCode::NOT_FOUND,
        Json(serde_json::json!({ "error": "not_found" })),
    )
}

async fn serve_spa(uri: Uri) -> Response {
    let raw = uri.path().trim_start_matches('/');
    let path = if raw.is_empty() { "index.html" } else { raw };

    if let Some(file) = WebAssets::get(path) {
        let mime = mime_guess::from_path(path).first_or_octet_stream();
        return (
            [(header::CONTENT_TYPE, mime.as_ref().to_string())],
            file.data.into_owned(),
        )
            .into_response();
    }

    if let Some(index) = WebAssets::get("index.html") {
        return (
            [(header::CONTENT_TYPE, "text/html; charset=utf-8".to_string())],
            index.data.into_owned(),
        )
            .into_response();
    }

    (
        StatusCode::SERVICE_UNAVAILABLE,
        "Onritsu web assets are not built yet. Run: npm --prefix web run build",
    )
        .into_response()
}

pub fn api_router() -> Router<AppState> {
    Router::new()
        .route("/health", get(health))
        .route("/setup/status", get(auth::setup_status))
        .route("/setup", post(auth::post_setup))
        .route("/auth/login", post(auth::post_login))
        .route("/auth/logout", post(auth::post_logout))
        .route("/auth/me", get(auth::get_me))
        .route("/auth/register", post(auth::post_register))
        .route("/auth/api-keys", get(auth::list_api_keys).post(auth::create_api_key))
        .route("/auth/api-keys/{id}", delete(auth::revoke_api_key))
        .route("/admin/invites", get(auth::list_invites).post(auth::create_invite))
        .route("/admin/invites/{id}", delete(auth::delete_invite))
        .route("/admin/users", get(auth::list_users))
        .route("/libraries", get(library::get_libraries).post(library::post_library))
        .route("/libraries/{id}", delete(library::remove_library))
        .route("/libraries/{id}/scan", post(library::post_scan_library))
        .route("/tracks", get(tracks::list_tracks))
        .route("/tracks/{id}", get(tracks::get_track))
        .route("/tracks/{id}/stream", get(stream::stream_track))
        .route("/tracks/{id}/file", get(stream::download_track_file))
        .route("/tracks/{id}/cover", get(stream::get_track_cover))
        .route("/artists", get(tracks::list_artists))
        .route("/albums", get(tracks::list_albums))
        .route("/folders", get(tracks::list_folders))
        .fallback(api_not_found)
}

pub fn app_router(state: AppState) -> Router {
    Router::new()
        .nest("/api/v1", api_router())
        .fallback(serve_spa)
        .with_state(state)
}
