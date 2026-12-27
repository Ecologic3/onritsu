pub mod auth;
pub mod importers;
pub mod library;
pub mod lyrics;
pub mod playlists;
pub mod stats;
pub mod stream;
pub mod subsonic;
pub mod tracks;
pub mod wanted;

use crate::AppState;
use crate::auth::{AuthUser, sliding_cookie_middleware};
use axum::extract::{DefaultBodyLimit, Request, State};
use axum::http::{HeaderName, HeaderValue, StatusCode, Uri, header};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
use axum::{Json, Router};
use rust_embed::RustEmbed;
use serde::Serialize;
use serde::de::DeserializeOwned;

#[derive(RustEmbed)]
#[folder = "../../web/dist"]
struct WebAssets;

/// Goes up when an app needs something this server did not have before. Apps know the oldest one
/// they work with.
pub const API_VERSION: u32 = 2;
/// The oldest [`API_VERSION`] an app may be made for. Goes up when a change breaks older apps.
pub const MIN_APP_API_VERSION: u32 = 1;

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
    name: &'static str,
    version: &'static str,
    api_version: u32,
    min_app_api_version: u32,
    server_id: String,
    setup_required: bool,
}

const UPLOAD_BODY_LIMIT: usize = 256 * 1024 * 1024;
/// Tag edits carry the cover as base64.
const TRACK_PATCH_BODY_LIMIT: usize = 12 * 1024 * 1024;
/// Every play of many years.
const IMPORT_BODY_LIMIT: usize = 64 * 1024 * 1024;

const SECURITY_HEADERS: [(HeaderName, &str); 4] = [
    (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
    (header::X_FRAME_OPTIONS, "DENY"),
    (header::REFERRER_POLICY, "same-origin"),
    // Inline styles: Svelte writes style attributes. data and blob images: extracted artwork and
    // cover previews.
    (
        header::CONTENT_SECURITY_POLICY,
        "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; \
         img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self'; \
         worker-src 'self'; manifest-src 'self'; object-src 'none'; base-uri 'none'; \
         form-action 'self'; frame-ancestors 'none'",
    ),
];

/// Logs the real error and answers `500 {"error":"internal_error"}`, so no SQLite or path text
/// reaches clients.
pub fn internal_error(context: &str, err: impl std::fmt::Display) -> Response {
    tracing::error!("{context}: {err:#}");
    (
        StatusCode::INTERNAL_SERVER_ERROR,
        Json(serde_json::json!({ "error": "internal_error" })),
    )
        .into_response()
}

/// Longest JSON answer read from importers and LRCLIB.
const MAX_REMOTE_JSON_BYTES: usize = 2 * 1024 * 1024;

/// Reads the answer of another service, which may be broken or hostile.
async fn remote_body(mut res: reqwest::Response, max_bytes: usize) -> anyhow::Result<Vec<u8>> {
    let mut body = Vec::new();
    while let Some(chunk) = res.chunk().await? {
        if body.len() + chunk.len() > max_bytes {
            anyhow::bail!("answer is longer than {max_bytes} bytes");
        }
        body.extend_from_slice(&chunk);
    }
    Ok(body)
}

async fn remote_json<T: DeserializeOwned>(res: reqwest::Response) -> anyhow::Result<T> {
    Ok(serde_json::from_slice(&remote_body(res, MAX_REMOTE_JSON_BYTES).await?)?)
}

async fn security_headers_middleware(req: Request, next: Next) -> Response {
    let mut res = next.run(req).await;
    for (name, value) in SECURITY_HEADERS {
        res.headers_mut().insert(name, HeaderValue::from_static(value));
    }
    res
}

/// Gives bodies to the errors axum and bare status codes answer without JSON.
async fn json_error_middleware(req: Request, next: Next) -> Response {
    let res = next.run(req).await;
    let error = match res.status() {
        StatusCode::PAYLOAD_TOO_LARGE => "payload_too_large",
        StatusCode::INTERNAL_SERVER_ERROR => "internal_error",
        _ => return res,
    };
    let is_json = res
        .headers()
        .get(header::CONTENT_TYPE)
        .is_some_and(|v| v.as_bytes().starts_with(b"application/json"));
    if is_json {
        return res;
    }
    (res.status(), Json(serde_json::json!({ "error": error }))).into_response()
}

async fn health(State(state): State<AppState>) -> Result<Json<HealthResponse>, Response> {
    let users = state.db.user_count().map_err(|err| internal_error("health", err))?;

    Ok(Json(HealthResponse {
        status: "ok",
        name: "onritsu",
        version: env!("CARGO_PKG_VERSION"),
        api_version: API_VERSION,
        min_app_api_version: MIN_APP_API_VERSION,
        server_id: state.db.server_id().map_err(|err| internal_error("health", err))?,
        setup_required: users == 0,
    }))
}

#[derive(Serialize)]
struct ServerStatusResponse {
    version: &'static str,
    /// For phones in the same network.
    address: Option<String>,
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
) -> Result<Json<ServerStatusResponse>, Response> {
    let schema_version = state.db.schema_version().unwrap_or(1);
    let (total_tracks, analyzed_loudness, analyzed_waveform, library_count, user_count) = state
        .db
        .with_conn(|c| {
            let total: i64 = c.query_row(
                "SELECT COUNT(*) FROM tracks WHERE missing_since IS NULL",
                [],
                |r| r.get(0),
            )?;
            let loudness: i64 = c.query_row(
                "SELECT COUNT(*) FROM tracks WHERE replay_gain_db IS NOT NULL AND missing_since IS NULL",
                [],
                |r| r.get(0),
            )?;
            let wave: i64 = c.query_row(
                "SELECT COUNT(*) FROM tracks WHERE waveform_blob IS NOT NULL AND missing_since IS NULL",
                [],
                |r| r.get(0),
            )?;
            let libs: i64 = c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get(0))?;
            let users: i64 = c.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))?;
            Ok((total, loudness, wave, libs, users))
        })
        .map_err(|err| internal_error("server_status", err))?;

    let cache_dir = state.config.cache_dir();
    let transcode_cache_bytes =
        tokio::task::spawn_blocking(move || stream::transcode_cache_size_bytes(&cache_dir))
            .await
            .unwrap_or(0);

    Ok(Json(ServerStatusResponse {
        version: env!("CARGO_PKG_VERSION"),
        address: crate::lan::url(&state.config),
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
            post(library::upload_to_library).layer(DefaultBodyLimit::max(UPLOAD_BODY_LIMIT)),
        )
        .route("/tracks", get(tracks::list_tracks))
        .route(
            "/tracks/{id}",
            get(tracks::get_track)
                .patch(tracks::patch_track)
                .delete(tracks::delete_track)
                .layer(DefaultBodyLimit::max(TRACK_PATCH_BODY_LIMIT)),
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
        .route("/importers/{id}/cover", get(importers::proxy_cover))
        .route("/importers/{id}/import", post(importers::proxy_trigger_import))
        .route("/importers/{id}/jobs", get(importers::proxy_jobs))
        .route("/importers/{id}/library", post(importers::proxy_library).layer(DefaultBodyLimit::disable()))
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
        .route("/import", post(wanted::import).layer(DefaultBodyLimit::max(IMPORT_BODY_LIMIT)))
        .route("/wanted-songs", get(wanted::list_wanted))
        .route("/wanted-songs/{id}", delete(wanted::remove_wanted))
        .route("/wanted-songs/{id}/track", post(wanted::take_track))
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
            api_router()
                .layer(middleware::from_fn(json_error_middleware))
                .layer(middleware::from_fn(sliding_cookie_middleware)),
        )
        .merge(subsonic::router())
        .fallback(serve_spa)
        .layer(middleware::from_fn(security_headers_middleware))
        .with_state(state)
}

#[cfg(test)]
mod tests {
    use crate::build_app;
    use crate::tests::{json_body, minimal_wav_bytes, send, setup_owner_bearer, test_state};
    use axum::http::{StatusCode, header};
    use serde_json::json;

    #[tokio::test]
    async fn every_response_has_security_headers() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        for uri in ["/", "/assets/missing.js", "/api/v1/health", "/api/v1/tracks", "/api/v1/nope"] {
            let res = send(&app, "GET", uri, None, None, None).await;
            let headers = res.headers();
            assert_eq!(headers[header::X_CONTENT_TYPE_OPTIONS], "nosniff", "{uri}");
            assert_eq!(headers[header::X_FRAME_OPTIONS], "DENY", "{uri}");
            assert_eq!(headers[header::REFERRER_POLICY], "same-origin", "{uri}");
            let csp = headers[header::CONTENT_SECURITY_POLICY].to_str().unwrap();
            assert!(csp.contains("script-src 'self';") && csp.contains("frame-ancestors 'none'"), "{csp}");
            assert!(!csp.contains("  "), "{csp}");
        }
    }

    #[tokio::test]
    async fn oversized_bodies_get_a_json_413_and_covers_fit() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let patch = async |mib: usize| {
            let body = json!({ "cover_base64": "A".repeat(mib * 1024 * 1024) });
            send(&app, "PATCH", "/api/v1/tracks/x", Some(&tok), None, Some(body)).await
        };
        assert_eq!(patch(6).await.status(), StatusCode::NOT_FOUND);

        let playlist = json!({ "name": "A".repeat(3 * 1024 * 1024) });
        for res in [
            patch(13).await,
            send(&app, "POST", "/api/v1/playlists", Some(&tok), None, Some(playlist)).await,
        ] {
            assert_eq!(res.status(), StatusCode::PAYLOAD_TOO_LARGE);
            assert_eq!(json_body(res).await, json!({ "error": "payload_too_large" }));
        }
    }

    #[tokio::test]
    async fn internal_errors_do_not_leak_details() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        state
            .db
            .with_conn(|c| c.execute_batch("DROP TABLE importers; DROP TABLE invites; DROP TABLE play_events;"))
            .unwrap();
        for uri in ["/api/v1/importers", "/api/v1/importers/x/jobs", "/api/v1/admin/invites"] {
            let res = send(&app, "GET", uri, Some(&tok), None, None).await;
            assert_eq!(res.status(), StatusCode::INTERNAL_SERVER_ERROR, "{uri}");
            assert_eq!(json_body(res).await, json!({ "error": "internal_error" }), "{uri}");
        }
    }

    #[tokio::test]
    async fn status_counts_skip_missing_tracks() {
        let (_dir, state) = test_state();
        let music = tempfile::tempdir().unwrap();
        for name in ["a.wav", "b.wav"] {
            std::fs::write(music.path().join(name), minimal_wav_bytes()).unwrap();
        }
        let lib = crate::library::create_library(&state.db, "Music", music.path(), None, true).unwrap();
        crate::library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
        state
            .db
            .with_conn(|c| {
                c.execute_batch(
                    "UPDATE tracks SET replay_gain_db = 1.0, waveform_blob = x'00';
                     UPDATE tracks SET missing_since = 1 WHERE rel_path = 'b.wav';",
                )
            })
            .unwrap();
        let app = build_app(state);
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let status = json_body(send(&app, "GET", "/api/v1/status", Some(&tok), None, None).await).await;
        for field in ["total_tracks", "analyzed_loudness", "analyzed_waveform"] {
            assert_eq!(status[field], 1, "{field}");
        }
    }
}
