pub mod config;
pub mod db;
pub mod library;
pub mod routes;
pub mod watcher;

use axum::Router;
use config::Config;
use db::Database;
use tower_http::trace::TraceLayer;

#[derive(Clone)]
pub struct AppState {
    pub config: Config,
    pub db: Database,
}

pub fn build_app(state: AppState) -> Router {
    routes::app_router(state).layer(TraceLayer::new_for_http())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::{Request, StatusCode, header};
    use tempfile::tempdir;
    use tower::ServiceExt;

    fn test_state() -> (tempfile::TempDir, AppState) {
        let dir = tempdir().unwrap();
        let config = Config {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            data_dir: dir.path().to_path_buf(),
            default_music_dir: None,
        };
        let db = Database::open(&config.db_path()).unwrap();
        (dir, AppState { config, db })
    }

    /// Generates a minimal valid 16-bit mono PCM WAV file (~0.1s) for self-contained tests.
    fn minimal_wav_bytes() -> Vec<u8> {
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
        buf.extend_from_slice(&1u16.to_le_bytes()); // PCM
        buf.extend_from_slice(&1u16.to_le_bytes()); // mono
        buf.extend_from_slice(&sample_rate.to_le_bytes());
        buf.extend_from_slice(&(sample_rate * 2).to_le_bytes());
        buf.extend_from_slice(&2u16.to_le_bytes());
        buf.extend_from_slice(&16u16.to_le_bytes());
        buf.extend_from_slice(b"data");
        buf.extend_from_slice(&data_size.to_le_bytes());
        buf.resize(44 + data_size as usize, 0);
        buf
    }

    #[tokio::test]
    async fn health_endpoint_reports_ok_and_setup_required() {
        let (_dir, state) = test_state();
        let app = build_app(state);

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
        assert_eq!(json["track_count"], 0);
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
    async fn scans_library_browses_folders_and_streams_http_ranges() {
        let (_data_dir, state) = test_state();
        let music_dir = tempdir().unwrap();
        let sub = music_dir.path().join("Synthwave/Neon Nights");
        std::fs::create_dir_all(&sub).unwrap();
        let wav = minimal_wav_bytes();
        let wav_len = wav.len();
        std::fs::write(sub.join("01-overdrive.wav"), &wav).unwrap();

        // Register & scan library
        let lib = library::create_library(&state.db, "Test Music", music_dir.path(), None, true).unwrap();
        let report1 = library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
        assert_eq!(report1.added, 1);
        assert_eq!(report1.errors, 0);

        // Incremental second scan skips unchanged file
        let report2 = library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
        assert_eq!(report2.added, 0);
        assert_eq!(report2.skipped, 1);

        let app = build_app(state);

        // List tracks
        let tracks_res = app
            .clone()
            .oneshot(Request::builder().uri("/api/v1/tracks").body(Body::empty()).unwrap())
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

        // Folder browse at root -> Synthwave subfolder
        let folder_res = app
            .clone()
            .oneshot(Request::builder().uri("/api/v1/folders").body(Body::empty()).unwrap())
            .await
            .unwrap();
        let folder_json: serde_json::Value = serde_json::from_slice(
            &axum::body::to_bytes(folder_res.into_body(), 1024 * 64).await.unwrap(),
        )
        .unwrap();
        assert_eq!(folder_json["folders"][0]["name"], "Synthwave");

        // HTTP Range streaming (206 Partial Content)
        let range_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/v1/tracks/{track_id}/stream"))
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
}
