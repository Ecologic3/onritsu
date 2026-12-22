pub mod auth;
pub mod importers;
pub mod library;
pub mod lyrics;
pub mod playlists;
pub mod stats;
pub mod stream;
pub mod tracks;

use crate::AppState;
use crate::auth::{AuthUser, sliding_cookie_middleware};
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{StatusCode, Uri, header};
use axum::middleware;
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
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

#[derive(Serialize)]
struct ServerStatusResponse {
    version: &'static str,
    schema_version: i64,
    total_tracks: i64,
    analyzed_loudness: i64,
    analyzed_waveform: i64,
    library_count: i64,
    user_count: i64,
    transcode_cache_bytes: u64,
    transcode_cache_max_bytes: u64,
}

async fn server_status(
    State(state): State<AppState>,
    _user: AuthUser,
) -> Result<Json<ServerStatusResponse>, StatusCode> {
    let schema_version = state.db.schema_version().unwrap_or(1);
    let (total_tracks, analyzed_loudness, analyzed_waveform, library_count, user_count) = state
        .db
        .with_conn(|c| {
            let total: i64 = c.query_row("SELECT COUNT(*) FROM tracks", [], |r| r.get(0))?;
            let loudness: i64 = c.query_row(
                "SELECT COUNT(*) FROM tracks WHERE replay_gain_db IS NOT NULL",
                [],
                |r| r.get(0),
            )?;
            let wave: i64 = c.query_row(
                "SELECT COUNT(*) FROM tracks WHERE waveform_blob IS NOT NULL",
                [],
                |r| r.get(0),
            )?;
            let libs: i64 = c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get(0))?;
            let users: i64 = c.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))?;
            Ok((total, loudness, wave, libs, users))
        })
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;

    let cache_dir = state.config.cache_dir();
    let transcode_cache_bytes =
        tokio::task::spawn_blocking(move || stream::transcode_cache_size_bytes(&cache_dir))
            .await
            .unwrap_or(0);

    Ok(Json(ServerStatusResponse {
        version: env!("CARGO_PKG_VERSION"),
        schema_version,
        total_tracks,
        analyzed_loudness,
        analyzed_waveform,
        library_count,
        user_count,
        transcode_cache_bytes,
        transcode_cache_max_bytes: state.config.transcode_cache_max_bytes(),
    }))
}

async fn api_not_found() -> impl IntoResponse {
    (
        StatusCode::NOT_FOUND,
        Json(serde_json::json!({ "error": "not_found" })),
    )
}

fn looks_like_static_file(path: &str) -> bool {
    if path.starts_with("assets/") {
        return true;
    }
    path.rsplit('/').next().is_some_and(|seg| seg.contains('.'))
}

async fn serve_spa(uri: Uri) -> Response {
    let raw = uri.path().trim_start_matches('/');
    let path = if raw.is_empty() { "index.html" } else { raw };

    if let Some(file) = WebAssets::get(path) {
        let mime = mime_guess::from_path(path).first_or_octet_stream();
        let cache = if path.starts_with("assets/") {
            "public, max-age=31536000, immutable"
        } else {
            "no-cache"
        };
        return (
            [
                (header::CONTENT_TYPE, mime.as_ref().to_string()),
                (header::CACHE_CONTROL, cache.to_string()),
            ],
            file.data.into_owned(),
        )
            .into_response();
    }

    if looks_like_static_file(path) {
        return StatusCode::NOT_FOUND.into_response();
    }

    if let Some(index) = WebAssets::get("index.html") {
        return (
            [
                (header::CONTENT_TYPE, "text/html; charset=utf-8".to_string()),
                (header::CACHE_CONTROL, "no-cache".to_string()),
            ],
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
        .route("/status", get(server_status))
        .route("/setup/status", get(auth::setup_status))
        .route("/setup", post(auth::post_setup))
        .route("/auth/login", post(auth::post_login))
        .route("/auth/logout", post(auth::post_logout))
        .route("/auth/me", get(auth::get_me))
        .route("/auth/change-password", post(auth::post_change_password))
        .route("/auth/register", post(auth::post_register))
        .route("/auth/api-keys", get(auth::list_api_keys).post(auth::create_api_key))
        .route("/auth/api-keys/{id}", delete(auth::revoke_api_key))
        .route("/admin/invites", get(auth::list_invites).post(auth::create_invite))
        .route("/admin/invites/{id}", delete(auth::delete_invite))
        .route("/admin/users", get(auth::list_users))
        .route(
            "/admin/users/{id}",
            patch(auth::patch_admin_user).delete(auth::delete_admin_user),
        )
        .route("/libraries", get(library::get_libraries).post(library::post_library))
        .route("/libraries/{id}", delete(library::remove_library))
        .route("/libraries/{id}/scan", post(library::post_scan_library))
        .route(
            "/libraries/{id}/members",
            get(library::list_library_members).post(library::upsert_library_member),
        )
        .route(
            "/libraries/{id}/members/{user_id}",
            delete(library::remove_library_member),
        )
        .route(
            "/libraries/{id}/upload",
            post(library::upload_to_library).layer(DefaultBodyLimit::max(256 * 1024 * 1024)),
        )
        .route("/tracks", get(tracks::list_tracks))
        .route(
            "/tracks/{id}",
            get(tracks::get_track)
                .patch(tracks::patch_track)
                .delete(tracks::delete_track),
        )
        .route("/tracks/{id}/stream", get(stream::stream_track))
        .route("/tracks/{id}/file", get(stream::download_track_file))
        .route("/tracks/{id}/cover", get(stream::get_track_cover))
        .route("/tracks/{id}/waveform", get(stream::get_track_waveform))
        .route("/tracks/{id}/lyrics", get(lyrics::get_track_lyrics))
        .route("/importers", get(importers::list_importers).post(importers::create_importer))
        .route("/importers/{id}", delete(importers::delete_importer))
        .route("/importers/{id}/capabilities", get(importers::proxy_capabilities))
        .route("/importers/{id}/search", get(importers::proxy_search))
        .route("/importers/{id}/import", post(importers::proxy_trigger_import))
        .route("/importers/{id}/jobs", get(importers::proxy_jobs))
        .route("/artists", get(tracks::list_artists))
        .route("/albums", get(tracks::list_albums))
        .route("/folders", get(tracks::list_folders))
        .route("/playlists", get(playlists::list_playlists).post(playlists::create_playlist))
        .route("/playlists/order", put(playlists::reorder_playlists))
        .route("/playlists/import-m3u8", post(playlists::import_m3u8))
        .route(
            "/playlists/{id}",
            get(playlists::get_playlist)
                .patch(playlists::rename_playlist)
                .delete(playlists::delete_playlist),
        )
        .route(
            "/playlists/{id}/tracks",
            put(playlists::replace_playlist_tracks)
                .post(playlists::append_playlist_tracks)
                .delete(playlists::remove_playlist_tracks),
        )
        .route("/smart-playlists", get(playlists::list_smart_playlists))
        .route("/smart-playlists/{kind}", get(playlists::get_smart_playlist))
        .route(
            "/favorites/{track_id}",
            post(playlists::add_favorite).delete(playlists::remove_favorite),
        )
        .route("/plays", post(stats::record_plays))
        .route("/stats", get(stats::get_stats))
        .route("/stats/tracks/{id}", get(stats::get_track_stats))
        .route(
            "/now-playing",
            get(stats::get_now_playing).post(stats::post_now_playing),
        )
        .fallback(api_not_found)
}

pub fn app_router(state: AppState) -> Router {
    Router::new()
        .nest(
            "/api/v1",
            api_router().layer(middleware::from_fn(sliding_cookie_middleware)),
        )
        .fallback(serve_spa)
        .with_state(state)
}
