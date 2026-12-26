pub mod analysis;
pub mod artists;
pub mod auth;
pub mod config;
pub mod db;
pub mod lan;
pub mod library;
pub mod migrate;
pub mod routes;
pub mod update;
pub mod watcher;

use auth::LoginGuard;
use axum::Router;
use axum::extract::Request;
use axum::middleware::Next;
use config::Config;
use db::Database;
use routes::importers::Imports;
use routes::subsonic::Catalogs;
use tower_http::trace::TraceLayer;
use update::Updates;

#[derive(Clone)]
pub struct AppState {
    pub config: Config,
    pub db: Database,
    pub login_guard: LoginGuard,
    pub subsonic_catalogs: Catalogs,
    pub imports: Imports,
    pub updates: Updates,
}

pub fn build_app(state: AppState) -> Router {
    // Without the query, where the apps of the Subsonic API put their key.
    let trace = TraceLayer::new_for_http().make_span_with(
        |req: &Request| tracing::debug_span!("request", method = %req.method(), path = req.uri().path()),
    );
    let updates = state.updates.clone();
    routes::app_router(state)
        .layer(axum::middleware::from_fn(move |req: Request, next: Next| updates.clone().watch(req, next)))
        .layer(trace)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::{Request, StatusCode, header};
    use tempfile::tempdir;
    use tower::ServiceExt;

    pub(crate) fn test_state() -> (tempfile::TempDir, AppState) {
        let dir = tempdir().unwrap();
        let config = Config {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            data_dir: dir.path().to_path_buf(),
            default_music_dir: None,
            public_url: None,
            transcode_cache_mb: 1024,
            trusted_proxies: config::loopback_proxies(),
            auto_update: true,
            importer: None,
            discovery: false,
            local_setup: false,
        };
        let db = Database::open(&config.db_path()).unwrap();
        (
            dir,
            AppState {
                config,
                db,
                login_guard: LoginGuard::default(),
                subsonic_catalogs: Default::default(),
                imports: Default::default(),
                updates: Default::default(),
            },
        )
    }

    /// Files that changed a moment ago count as still being written, and cannot be edited.
    pub(crate) fn set_age(path: &std::path::Path, secs: u64) {
        let file = std::fs::File::options().append(true).open(path).unwrap();
        file.set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(secs)).unwrap();
    }

    pub(crate) fn minimal_wav_bytes() -> Vec<u8> {
        let sample_rate: u32 = 8000;
        let num_samples: u32 = 800;
        let data_size: u32 = num_samples * 2;
        let file_size: u32 = 36 + data_size;
        let mut buf = Vec::with_capacity((44 + data_size) as usize);
        buf.extend_from_slice(b"RIFF");
        buf.extend_from_slice(&file_size.to_le_bytes());
        buf.extend_from_slice(b"WAVE");
        buf.extend_from_slice(b"fmt ");
        buf.extend_from_slice(&16u32.to_le_bytes());
        buf.extend_from_slice(&1u16.to_le_bytes());
        buf.extend_from_slice(&1u16.to_le_bytes());
        buf.extend_from_slice(&sample_rate.to_le_bytes());
        buf.extend_from_slice(&(sample_rate * 2).to_le_bytes());
        buf.extend_from_slice(&2u16.to_le_bytes());
        buf.extend_from_slice(&16u16.to_le_bytes());
        buf.extend_from_slice(b"data");
        buf.extend_from_slice(&data_size.to_le_bytes());
        buf.resize(44 + data_size as usize, 0);
        buf
    }

    /// A tiny PNG whose header claims 8000 x 8000 pixels.
    pub(crate) fn huge_png_bytes() -> Vec<u8> {
        let mut png = std::io::Cursor::new(Vec::new());
        image::DynamicImage::new_rgb8(1, 1).write_to(&mut png, image::ImageFormat::Png).unwrap();
        let mut png = png.into_inner();
        for size in [16, 20] {
            png[size..size + 4].copy_from_slice(&8000u32.to_be_bytes());
        }
        let crc = !png[12..29].iter().fold(!0u32, |crc, byte| {
            (0..8).fold(crc ^ u32::from(*byte), |c, _| (c >> 1) ^ if c & 1 == 1 { 0xedb8_8320 } else { 0 })
        });
        png[29..33].copy_from_slice(&crc.to_be_bytes());
        png
    }

    pub(crate) async fn setup_owner_bearer(app: &Router, username: &str, password: &str) -> String {
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/setup")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "username": username,
                            "password": password,
                            "mode": "bearer"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::CREATED);
        let json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        json["token"].as_str().unwrap().to_string()
    }

    /// Sends a JSON request straight to the router. `peer` is the socket address the server sees.
    pub(crate) async fn send(
        app: &Router,
        method: &str,
        uri: &str,
        token: Option<&str>,
        peer: Option<&str>,
        body: Option<serde_json::Value>,
    ) -> axum::response::Response {
        let mut req = Request::builder().method(method).uri(uri);
        if let Some(token) = token {
            req = req.header(header::AUTHORIZATION, format!("Bearer {token}"));
        }
        if let Some(peer) = peer {
            let addr: std::net::SocketAddr = format!("{peer}:40000").parse().unwrap();
            req = req.extension(axum::extract::ConnectInfo(addr));
        }
        let body = match body {
            Some(json) => {
                req = req.header(header::CONTENT_TYPE, "application/json");
                Body::from(json.to_string())
            }
            None => Body::empty(),
        };
        app.clone().oneshot(req.body(body).unwrap()).await.unwrap()
    }

    /// Registers `username` through a fresh invite and returns (token, user id).
    pub(crate) async fn register_member(app: &Router, admin: &str, username: &str) -> (String, String) {
        let invite = send(
            app,
            "POST",
            "/api/v1/admin/invites",
            Some(admin),
            None,
            Some(serde_json::json!({ "role": "member" })),
        )
        .await;
        let code = json_body(invite).await["code"].as_str().unwrap().to_string();
        let res = send(
            app,
            "POST",
            "/api/v1/auth/register",
            None,
            None,
            Some(serde_json::json!({
                "invite_code": code, "username": username, "password": "memberpassword1", "mode": "bearer"
            })),
        )
        .await;
        assert_eq!(res.status(), StatusCode::CREATED);
        let json = json_body(res).await;
        (
            json["token"].as_str().unwrap().to_string(),
            json["user"]["id"].as_str().unwrap().to_string(),
        )
    }

    #[tokio::test]
    async fn health_endpoint_reports_ok_and_setup_required() {
        let (_dir, state) = test_state();
        let app = build_app(state.clone());

        let res = app
            .oneshot(
                Request::builder()
                    .uri("/api/v1/health")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();

        assert_eq!(res.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(res.into_body(), 1024 * 64)
            .await
            .unwrap();
        let json: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(json["status"], "ok");
        assert_eq!(json["name"], "onritsu");
        assert_eq!(json["setup_required"], true);
        assert_eq!(json["api_version"], 1);
        assert_eq!(json["min_app_api_version"], 1);
        assert!(json.get("track_count").is_none());
        assert_eq!(json["server_id"], state.db.server_id().unwrap());
    }

    #[tokio::test]
    async fn unknown_api_route_returns_json_404() {
        let (_dir, state) = test_state();
        let app = build_app(state);

        let res = app
            .oneshot(
                Request::builder()
                    .uri("/api/v1/does-not-exist")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();

        assert_eq!(res.status(), StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn unauthenticated_tracks_rejected_and_setup_is_one_time() {
        let (_dir, state) = test_state();
        let app = build_app(state);

        let unauth = app
            .clone()
            .oneshot(Request::builder().uri("/api/v1/tracks").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(unauth.status(), StatusCode::UNAUTHORIZED);

        let _tok = setup_owner_bearer(&app, "adam", "supersecret123").await;

        // Second setup attempt must fail with 409 Conflict
        let second = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/setup")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "username": "intruder",
                            "password": "password123"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(second.status(), StatusCode::CONFLICT);
    }

    #[tokio::test]
    async fn login_locks_out_after_five_failures() {
        let (_dir, state) = test_state();
        let app = build_app(state);
        let _tok = setup_owner_bearer(&app, "adam", "supersecret123").await;

        for attempt in 1..=5 {
            let res = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/api/v1/auth/login")
                        .header(header::CONTENT_TYPE, "application/json")
                        .body(Body::from(
                            serde_json::json!({
                                "username": "adam",
                                "password": "wrongpassword"
                            })
                            .to_string(),
                        ))
                        .unwrap(),
                )
                .await
                .unwrap();
            if attempt < 5 {
                assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
            } else {
                assert_eq!(res.status(), StatusCode::TOO_MANY_REQUESTS);
            }
        }
    }

    #[tokio::test]
    async fn invite_registration_private_library_isolation_and_api_keys() {
        let (_data_dir, state) = test_state();
        let shared_dir = tempdir().unwrap();
        let private_dir = tempdir().unwrap();
        std::fs::write(shared_dir.path().join("shared.wav"), minimal_wav_bytes()).unwrap();
        std::fs::write(private_dir.path().join("secret.wav"), minimal_wav_bytes()).unwrap();

        let app = build_app(state.clone());
        let owner_tok = setup_owner_bearer(&app, "adam", "supersecret123").await;

        // Owner creates shared library + private library
        let res_shared = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/libraries")
                    .header(header::AUTHORIZATION, format!("Bearer {owner_tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "name": "Family Shared",
                            "root_path": shared_dir.path(),
                            "is_shared": true
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res_shared.status(), StatusCode::CREATED);

        let res_priv = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/libraries")
                    .header(header::AUTHORIZATION, format!("Bearer {owner_tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "name": "Adam Private",
                            "root_path": private_dir.path(),
                            "is_shared": false
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res_priv.status(), StatusCode::CREATED);

        // Owner creates invite code
        let inv_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/admin/invites")
                    .header(header::AUTHORIZATION, format!("Bearer {owner_tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::json!({ "role": "member", "max_uses": 1 }).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(inv_res.status(), StatusCode::CREATED);
        let inv_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(inv_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        let code = inv_json["code"].as_str().unwrap();

        // Guest registers via invite
        let reg_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/register")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "invite_code": code,
                            "username": "guest",
                            "password": "guestpassword1",
                            "mode": "bearer"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(reg_res.status(), StatusCode::CREATED);
        let reg_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(reg_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        let guest_tok = reg_json["token"].as_str().unwrap().to_string();

        // Guest sees ONLY the shared track (1), NOT Adam's private track
        let guest_tracks = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {guest_tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let gt_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(guest_tracks.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(gt_json["count"], 1);
        assert_eq!(gt_json["tracks"][0]["title"], "shared");

        // Personal API key creation, use, and revocation
        let key_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/api-keys")
                    .header(header::AUTHORIZATION, format!("Bearer {guest_tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::json!({ "label": "Discord RPC" }).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(key_res.status(), StatusCode::CREATED);
        let key_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(key_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        let api_key = key_json["token"].as_str().unwrap().to_string();
        let api_key_id = key_json["id"].as_str().unwrap().to_string();

        let me_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/auth/me")
                    .header(header::AUTHORIZATION, format!("Bearer {api_key}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(me_res.status(), StatusCode::OK);

        let rev_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri(format!("/api/v1/auth/api-keys/{api_key_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {guest_tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(rev_res.status(), StatusCode::NO_CONTENT);

        let after_rev = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/auth/me")
                    .header(header::AUTHORIZATION, format!("Bearer {api_key}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(after_rev.status(), StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn scans_library_browses_folders_and_streams_http_ranges() {
        let (_data_dir, state) = test_state();
        let music_dir = tempdir().unwrap();
        let sub = music_dir.path().join("Synthwave/Neon Nights");
        std::fs::create_dir_all(&sub).unwrap();
        let wav = minimal_wav_bytes();
        let wav_len = wav.len();
        std::fs::write(sub.join("01-overdrive.wav"), &wav).unwrap();

        let lib = library::create_library(&state.db, "Test Music", music_dir.path(), None, true).unwrap();
        let report1 = library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
        assert_eq!(report1.added, 1);
        assert_eq!(report1.errors, 0);

        let report2 = library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
        assert_eq!(report2.added, 0);
        assert_eq!(report2.skipped, 1);

        let app = build_app(state);
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;

        let tracks_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(tracks_res.status(), StatusCode::OK);
        let tracks_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(tracks_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(tracks_json["count"], 1);
        let track_id = tracks_json["tracks"][0]["id"].as_str().unwrap().to_string();
        assert_eq!(tracks_json["tracks"][0]["title"], "01-overdrive");

        let folder_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/folders")
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let folder_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(folder_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(folder_json["folders"][0]["name"], "Synthwave");

        let range_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/v1/tracks/{track_id}/stream"))
                    .header(header::AUTHORIZATION, format!("Bearer {token}"))
                    .header(header::RANGE, "bytes=0-99")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(range_res.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            range_res.headers().get(header::CONTENT_RANGE).unwrap().to_str().unwrap(),
            format!("bytes 0-99/{wav_len}")
        );
        let chunk = axum::body::to_bytes(range_res.into_body(), 1024 * 64)
            .await
            .unwrap();
        assert_eq!(chunk.len(), 100);
        assert_eq!(&chunk[0..4], b"RIFF");
    }

    #[tokio::test]
    async fn playlists_m3u8_favorites_smart_playlists_stats_and_now_playing() {
        let (_data_dir, state) = test_state();
        let music_dir = tempdir().unwrap();
        std::fs::write(music_dir.path().join("alpha.wav"), minimal_wav_bytes()).unwrap();
        std::fs::write(music_dir.path().join("beta.wav"), minimal_wav_bytes()).unwrap();

        let lib = library::create_library(&state.db, "Music", music_dir.path(), None, true).unwrap();
        library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();

        let app = build_app(state);
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;

        let tracks_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let tjson: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(tracks_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        let t1 = tjson["tracks"][0]["id"].as_str().unwrap().to_string();

        // Favorite track 1
        let fav_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(format!("/api/v1/favorites/{t1}"))
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(fav_res.status(), StatusCode::NO_CONTENT);

        // Smart playlist "favorites" returns track 1
        let sp_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/smart-playlists/favorites")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let sp_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(sp_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(sp_json["tracks"].as_array().unwrap().len(), 1);

        // Import M3U8 playlist
        let m3u_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/playlists/import-m3u8")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "name": "Roadtrip",
                            "content": "#EXTM3U\nalpha.wav\nmissing.opus\nbeta.wav\n"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(m3u_res.status(), StatusCode::CREATED);
        let m3u_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(m3u_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(m3u_json["matched"], 2);
        assert_eq!(m3u_json["unmatched"], 1);

        // Record play event + check stats
        let play_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/plays")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "plays": [{
                                "id": "play-evt-1",
                                "track_id": t1,
                                "started_at": library::now_unix(),
                                "listened_ms": 180000,
                                "duration_ms": 185000,
                                "completed": true,
                                "skipped": false,
                                "source": "web"
                            }]
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(play_res.status(), StatusCode::OK);

        let stats_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/stats?range=week")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let st_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(stats_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(st_json["total_plays"], 1);
        assert_eq!(st_json["completed_plays"], 1);

        // Now playing report & readback
        let np_post = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/now-playing")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "track_id": t1,
                            "position_ms": 42000,
                            "speed": 1.25,
                            "playing": true,
                            "source": "web"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(np_post.status(), StatusCode::NO_CONTENT);

        let np_get = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/now-playing")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let np_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(np_get.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(np_json["playing"], true);
        assert_eq!(np_json["track_id"], t1);
    }

    #[tokio::test]
    async fn local_lrc_lyrics_tag_editing_upload_and_importer_crud() {
        let (_data_dir, state) = test_state();
        let music_dir = tempdir().unwrap();
        let wav_path = music_dir.path().join("track.wav");
        std::fs::write(&wav_path, minimal_wav_bytes()).unwrap();
        set_age(&wav_path, 3600);
        std::fs::write(
            music_dir.path().join("track.lrc"),
            "[00:01.00]Hello Onritsu\n[00:04.50]Second line\n",
        )
        .unwrap();

        let lib = library::create_library(&state.db, "Music", music_dir.path(), None, true).unwrap();
        library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();

        let app = build_app(state);
        let tok = setup_owner_bearer(&app, "adam", "supersecret123").await;

        let tracks_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let tjson: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(tracks_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        let tid = tjson["tracks"][0]["id"].as_str().unwrap().to_string();

        // Local .lrc lyrics returned even with allow_lrclib=false
        let lyr_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/v1/tracks/{tid}/lyrics?allow_lrclib=false"))
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(lyr_res.status(), StatusCode::OK);
        let lyr_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(lyr_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(lyr_json["found"], true);
        assert_eq!(lyr_json["source"], "local_lrc");
        assert_eq!(lyr_json["synced"].as_array().unwrap().len(), 2);

        // In-app tag edit writes directly to disk & updates DB
        let patch_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/tracks/{tid}"))
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "title": "Edited Title",
                            "artist": "Edited Artist",
                            "album": "Edited Album"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(patch_res.status(), StatusCode::OK);
        let patched: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(patch_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(patched["title"], "Edited Title");
        assert_eq!(patched["artist"], "Edited Artist");
        // Verify lofty wrote directly back to the file on disk
        let reread = onritsu_core::read_track_metadata(&wav_path).unwrap();
        assert_eq!(reread.title, "Edited Title");
        assert_eq!(reread.artist, "Edited Artist");

        // Generic HTTP Sidecar Importer registration + list + delete
        let imp_create = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/importers")
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "name": "Local Bridge",
                            "base_url": "http://127.0.0.1:9999",
                            "shared_secret": "s3cr3t"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(imp_create.status(), StatusCode::CREATED);
        let imp_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(imp_create.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        let imp_id = imp_json["importer"]["id"].as_str().unwrap();

        let imp_del = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri(format!("/api/v1/importers/{imp_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(imp_del.status(), StatusCode::NO_CONTENT);
    }

    pub(crate) async fn json_body(res: axum::response::Response) -> serde_json::Value {
        let bytes = axum::body::to_bytes(res.into_body(), 1024 * 1024)
            .await
            .unwrap();
        serde_json::from_slice(&bytes).unwrap()
    }

    #[tokio::test]
    async fn hardening_member_library_authz_playlists_stats_non_ascii_and_cover_validation() {
        use base64::Engine;
        use rusqlite::params;

        let (_data_dir, state) = test_state();
        let music_dir = tempdir().unwrap();
        let private_dir = tempdir().unwrap();
        let wav = minimal_wav_bytes();
        std::fs::write(music_dir.path().join("shared.wav"), &wav).unwrap();
        std::fs::write(music_dir.path().join("02 - Pieseň.wav"), &wav).unwrap();
        std::fs::write(private_dir.path().join("secret.wav"), &wav).unwrap();
        set_age(&music_dir.path().join("shared.wav"), 3600);
        set_age(&music_dir.path().join("02 - Pieseň.wav"), 3600);

        let expected_today: String = state
            .db
            .with_conn(|c| {
                c.query_row(
                    "SELECT strftime('%Y-%m-%d', ?1, 'unixepoch')",
                    params![library::now_unix()],
                    |r| r.get(0),
                )
            })
            .unwrap();

        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;

        // Shared library at music_dir and owner private library at private_dir.
        for (name, path, shared) in [
            ("Music", music_dir.path(), true),
            ("Private", private_dir.path(), false),
        ] {
            let res = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/api/v1/libraries")
                        .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                        .header(header::CONTENT_TYPE, "application/json")
                        .body(Body::from(
                            serde_json::json!({
                                "name": name,
                                "root_path": path,
                                "is_shared": shared
                            })
                            .to_string(),
                        ))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(res.status(), StatusCode::CREATED);
        }
        let inv = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/admin/invites")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"role":"member","max_uses":1}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        let code = json_body(inv).await["code"].as_str().unwrap().to_string();
        let reg = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/register")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "invite_code": code,
                            "username": "guest",
                            "password": "guestpassword1",
                            "mode": "bearer"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(reg.status(), StatusCode::CREATED);
        let member = json_body(reg).await["token"].as_str().unwrap().to_string();

        // Member cannot register a library at an arbitrary server path.
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/libraries")
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "name": "Borrowed",
                            "root_path": private_dir.path(),
                            "is_shared": false
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::FORBIDDEN);

        // Owner sees both tracks in the shared/test library and the private track.
        let owner_tracks = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let owner_json = json_body(owner_tracks).await;
        let tracks = owner_json["tracks"].as_array().unwrap();
        let non_ascii_id = tracks
            .iter()
            .find(|t| t["rel_path"] == "02 - Pieseň.wav")
            .unwrap()["id"]
            .as_str()
            .unwrap()
            .to_string();
        let private_id = tracks
            .iter()
            .find(|t| t["rel_path"] == "secret.wav")
            .unwrap()["id"]
            .as_str()
            .unwrap()
            .to_string();
        let shared_id = tracks
            .iter()
            .find(|t| t["rel_path"] == "shared.wav")
            .unwrap()["id"]
            .as_str()
            .unwrap()
            .to_string();

        // Non-ASCII download works and uses RFC 5987 filename*.
        let dl = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/v1/tracks/{non_ascii_id}/file"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(dl.status(), StatusCode::OK);
        let cd = dl
            .headers()
            .get(header::CONTENT_DISPOSITION)
            .unwrap()
            .to_str()
            .unwrap()
            .to_string();
        assert!(cd.contains("filename*=UTF-8''"), "unexpected header: {cd}");
        assert!(cd.contains("Piese%C5%88"), "unexpected header: {cd}");

        // Member cannot add/view/play record owner's private track.
        let pl = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/playlists")
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"name":"Poison"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        let pl_id = json_body(pl).await["playlist"]["id"]
            .as_str()
            .unwrap()
            .to_string();
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(format!("/api/v1/playlists/{pl_id}/tracks"))
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({ "track_ids": [private_id] }).to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        assert_eq!(json_body(res).await, serde_json::json!({ "added": 0, "skipped": [private_id] }));
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/plays")
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "plays": [{
                                "id": "foreign-play",
                                "track_id": private_id,
                                "started_at": library::now_unix(),
                                "listened_ms": 1000,
                                "duration_ms": 1000,
                                "completed": true
                            }]
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        assert_eq!(json_body(res).await["recorded"], 0);
        let stats = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/stats?range=all")
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let stats_json = json_body(stats).await;
        assert_eq!(stats_json["total_plays"], 0);
        assert_eq!(stats_json["top_tracks"].as_array().unwrap().len(), 0);

        // Stats daily keeps the latest 60 days, not the oldest.
        let plays: Vec<serde_json::Value> = (0..65)
            .map(|i| {
                serde_json::json!({
                    "id": format!("day-{i}"),
                    "track_id": shared_id,
                    "started_at": library::now_unix() - (64 - i) * 86_400,
                    "listened_ms": 1000,
                    "duration_ms": 1000,
                    "completed": true
                })
            })
            .collect();
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/plays")
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::json!({ "plays": plays }).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(json_body(res).await["recorded"], 65);
        let stats = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/stats?range=all")
                    .header(header::AUTHORIZATION, format!("Bearer {member}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let daily = json_body(stats).await["daily"].as_array().unwrap().clone();
        assert_eq!(daily.len(), 60);
        assert_eq!(daily.last().unwrap()["day"], expected_today);

        // Invalid cover rejected, valid PNG accepted and thumbnail served.
        let bad = base64::engine::general_purpose::STANDARD.encode(b"not an image");
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/tracks/{shared_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({ "cover_base64": bad, "cover_mime": "image/jpeg" })
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::BAD_REQUEST);
        let mut png = Vec::new();
        image::DynamicImage::new_rgb8(8, 8)
            .write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
            .unwrap();
        let good = base64::engine::general_purpose::STANDARD.encode(&png);
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/tracks/{shared_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({ "cover_base64": good }).to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/v1/tracks/{shared_id}/cover?size=128"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
    }

    #[test]
    fn transcode_cache_prunes_oldest_files_to_cap() {
        let dir = tempdir().unwrap();
        let f1 = dir.path().join("a.ogg");
        let f2 = dir.path().join("b.ogg");
        let f3 = dir.path().join("c.ogg");
        std::fs::write(&f1, vec![1u8; 400]).unwrap();
        std::fs::write(&f2, vec![2u8; 400]).unwrap();
        std::fs::write(&f3, vec![3u8; 400]).unwrap();

        let now = std::time::SystemTime::now();
        let set_age = |p: &std::path::Path, secs_ago: u64| {
            let f = std::fs::OpenOptions::new().write(true).open(p).unwrap();
            f.set_modified(now - std::time::Duration::from_secs(secs_ago))
                .unwrap();
        };
        set_age(&f1, 300);
        set_age(&f2, 200);
        set_age(&f3, 10);

        routes::stream::prune_transcode_cache(dir.path(), 850, Some(&f3));
        assert!(!f1.exists(), "oldest transcode should be evicted");
        assert!(f2.exists(), "second newest should fit under cap");
        assert!(f3.exists(), "protected newest transcode must remain");
    }

    #[tokio::test]
    async fn concurrent_scans_streamed_upload_is_singles_noop_patch_404_assets_and_tokens() {
        use rusqlite::params;

        let (_data_dir, state) = test_state();
        let music_dir = tempdir().unwrap();
        let wav = minimal_wav_bytes();
        std::fs::write(music_dir.path().join("untagged.wav"), &wav).unwrap();
        let real_singles_path = music_dir.path().join("titled_singles.wav");
        std::fs::write(&real_singles_path, &wav).unwrap();
        onritsu_core::write_track_tags(
            &real_singles_path,
            &onritsu_core::TagUpdate {
                title: Some("Track One".into()),
                artist: Some("Unknown Artist".into()),
                album: Some("Singles".into()),
                ..Default::default()
            },
        )
        .unwrap();

        let lib = library::create_library(&state.db, "Music", music_dir.path(), None, true).unwrap();

        // Concurrent library scans serialize cleanly without UNIQUE conflicts.
        let mut handles = Vec::new();
        for _ in 0..4 {
            let db = state.db.clone();
            let cache = state.config.cache_dir();
            let lib_id = lib.id.clone();
            handles.push(tokio::task::spawn_blocking(move || {
                library::scan_library(&db, &cache, &lib_id)
            }));
        }
        for h in handles {
            h.await.unwrap().expect("concurrent scan must succeed");
        }
        assert_eq!(state.db.track_count().unwrap(), 2);

        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;

        // Real album named "Singles" and null-album tracks stay distinct via `is_singles`.
        let albums_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/albums")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let albums_json = json_body(albums_res).await;
        let albums = albums_json["albums"].as_array().unwrap();
        assert_eq!(albums.len(), 2);
        assert!(albums.iter().any(|a| a["name"] == "Singles" && a["is_singles"] == false));
        assert!(albums.iter().any(|a| a["name"] == "Singles" && a["is_singles"] == true));

        // Streamed multipart upload where `subfolder` arrives AFTER the file field.
        let boundary = "----onritsuTestBoundary";
        let mut body_bytes = Vec::new();
        body_bytes.extend_from_slice(
            format!(
                "--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"streamed.wav\"\r\nContent-Type: audio/wav\r\n\r\n"
            )
            .as_bytes(),
        );
        body_bytes.extend_from_slice(&wav);
        body_bytes.extend_from_slice(
            format!(
                "\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"subfolder\"\r\n\r\nUploads/Live\r\n--{boundary}--\r\n"
            )
            .as_bytes(),
        );
        let up_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(format!("/api/v1/libraries/{}/upload", lib.id))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(
                        header::CONTENT_TYPE,
                        format!("multipart/form-data; boundary={boundary}"),
                    )
                    .body(Body::from(body_bytes))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(up_res.status(), StatusCode::CREATED);
        let up_json = json_body(up_res).await;
        assert_eq!(up_json["uploaded"][0], "Uploads/Live/streamed.wav");
        assert!(music_dir.path().join("Uploads/Live/streamed.wav").is_file());

        // Missing static asset under /assets/ returns 404 (not SPA index.html).
        let missing_asset = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/assets/nonexistent-bundle.js")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(missing_asset.status(), StatusCode::NOT_FOUND);

        // No-op PATCH returns 200 without modifying file mtime.
        let tracks_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let tid = json_body(tracks_res).await["tracks"][0]["id"]
            .as_str()
            .unwrap()
            .to_string();
        let noop_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/tracks/{tid}"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from("{}"))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(noop_res.status(), StatusCode::OK);

        // Importer callback token does not slide its expires_at.
        let owner_id: String = state
            .db
            .with_conn(|c| c.query_row("SELECT id FROM users WHERE username = 'adam'", [], |r| r.get(0)))
            .unwrap();
        let (cb_tok, cb_hash) =
            auth::create_importer_callback_token(&state.db, &owner_id, &lib.id, 60).unwrap();
        let initial_exp: i64 = state
            .db
            .with_conn(|c| {
                c.query_row(
                    "SELECT expires_at FROM sessions WHERE token_hash = ?1",
                    params![cb_hash],
                    |r| r.get(0),
                )
            })
            .unwrap();
        let me_cb = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/auth/me")
                    .header(header::AUTHORIZATION, format!("Bearer {cb_tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(me_cb.status(), StatusCode::FORBIDDEN);
        let after_exp: i64 = state
            .db
            .with_conn(|c| {
                c.query_row(
                    "SELECT expires_at FROM sessions WHERE token_hash = ?1",
                    params![cb_hash],
                    |r| r.get(0),
                )
            })
            .unwrap();
        assert_eq!(initial_exp, after_exp, "callback token must not slide");

        // Cookie login slides Set-Cookie Max-Age on subsequent API calls, and logout sets Secure on HTTPS.
        let login_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/login")
                    .header("x-forwarded-proto", "https")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"username":"adam","password":"supersecret123"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(login_res.status(), StatusCode::OK);
        let set_cookie = login_res
            .headers()
            .get(header::SET_COOKIE)
            .unwrap()
            .to_str()
            .unwrap()
            .to_string();
        assert!(set_cookie.contains("; Secure"));
        let cookie_pair = set_cookie.split(';').next().unwrap().to_string();

        let slid_me = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/auth/me")
                    .header("x-forwarded-proto", "https")
                    .header(header::COOKIE, &cookie_pair)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(slid_me.status(), StatusCode::OK);
        let refreshed_cookie = slid_me
            .headers()
            .get(header::SET_COOKIE)
            .expect("sliding cookie session should refresh Set-Cookie")
            .to_str()
            .unwrap();
        assert!(refreshed_cookie.contains("; Secure"));

        let logout_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/logout")
                    .header("x-forwarded-proto", "https")
                    .header(header::COOKIE, &cookie_pair)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(logout_res.status(), StatusCode::NO_CONTENT);
        let cleared = logout_res
            .headers()
            .get(header::SET_COOKIE)
            .unwrap()
            .to_str()
            .unwrap();
        assert!(cleared.contains("Max-Age=0") && cleared.contains("; Secure"));

        // Non-hex wildcard prefix for API key revocation is rejected with 400.
        let bad_revoke = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri("/api/v1/auth/api-keys/%%%%%%%%")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(bad_revoke.status(), StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn account_management_library_member_sharing_and_status_endpoint() {
        let (_data_dir, state) = test_state();
        assert_eq!(state.db.schema_version().unwrap(), 5);

        let priv_dir = tempdir().unwrap();
        std::fs::write(priv_dir.path().join("private_song.wav"), minimal_wav_bytes()).unwrap();

        let app = build_app(state.clone());
        let owner = setup_owner_bearer(&app, "adam", "supersecret123").await;

        // Owner creates a private library.
        let lib_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/libraries")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "name": "Adam Vault",
                            "root_path": priv_dir.path(),
                            "is_shared": false
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(lib_res.status(), StatusCode::CREATED);
        let lib_id = json_body(lib_res).await["library"]["id"]
            .as_str()
            .unwrap()
            .to_string();

        // Create invite & register member "alice".
        let inv = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/admin/invites")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"role":"member","max_uses":1}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        let code = json_body(inv).await["code"].as_str().unwrap().to_string();
        let reg = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/register")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        serde_json::json!({
                            "invite_code": code,
                            "username": "alice",
                            "password": "alicepassword1",
                            "mode": "bearer"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(reg.status(), StatusCode::CREATED);
        let reg_json = json_body(reg).await;
        let alice_tok = reg_json["token"].as_str().unwrap().to_string();
        let alice_id = reg_json["user"]["id"].as_str().unwrap().to_string();

        // Before sharing, alice sees 0 tracks.
        let t0 = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {alice_tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(json_body(t0).await["count"], 0);

        // Owner shares private library with alice (read).
        let share = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(format!("/api/v1/libraries/{lib_id}/members"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"username":"alice","permission":"read"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(share.status(), StatusCode::OK);

        // Now alice sees the 1 track in Adam Vault!
        let t1 = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {alice_tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(json_body(t1).await["count"], 1);

        // Revoke alice's membership -> 0 tracks again.
        let unshare = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri(format!("/api/v1/libraries/{lib_id}/members/{alice_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(unshare.status(), StatusCode::NO_CONTENT);
        let t2 = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/tracks")
                    .header(header::AUTHORIZATION, format!("Bearer {alice_tok}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(json_body(t2).await["count"], 0);

        // Alice changes her password; old password fails, new succeeds.
        let chpw = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/change-password")
                    .header(header::AUTHORIZATION, format!("Bearer {alice_tok}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        r#"{"current_password":"alicepassword1","new_password":"alicenewpass99"}"#,
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(chpw.status(), StatusCode::OK);
        let login_new = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/auth/login")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        r#"{"username":"alice","password":"alicenewpass99","mode":"bearer"}"#,
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(login_new.status(), StatusCode::OK);
        let alice_tok2 = json_body(login_new).await["token"].as_str().unwrap().to_string();

        // Admin disables alice -> her token is immediately revoked (401).
        let disable = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("PATCH")
                    .uri(format!("/api/v1/admin/users/{alice_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(r#"{"disabled":true}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(disable.status(), StatusCode::OK);
        let after_disable = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/auth/me")
                    .header(header::AUTHORIZATION, format!("Bearer {alice_tok2}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(after_disable.status(), StatusCode::UNAUTHORIZED);

        // Status endpoint returns live counts and schema version.
        let status_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/status")
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(status_res.status(), StatusCode::OK);
        let st = json_body(status_res).await;
        assert_eq!(st["schema_version"], 5);
        assert_eq!(st["total_tracks"], 1);
        assert_eq!(st["user_count"], 2);

        // Admin deletes alice cleanly.
        let del_u = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri(format!("/api/v1/admin/users/{alice_id}"))
                    .header(header::AUTHORIZATION, format!("Bearer {owner}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(del_u.status(), StatusCode::NO_CONTENT);
    }
}
