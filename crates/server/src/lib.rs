pub mod config;
pub mod db;
pub mod routes;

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
    use axum::http::{Request, StatusCode};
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
}
