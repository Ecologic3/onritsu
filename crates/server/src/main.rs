use anyhow::Context;
use onritsu_server::analysis::{spawn_analysis_worker, stop_ffmpeg};
use onritsu_server::auth::{LoginGuard, spawn_session_cleanup};
use onritsu_server::config::Config;
use onritsu_server::db::Database;
use onritsu_server::library::ensure_default_library;
use onritsu_server::migrate::migrate_legacy_db;
use onritsu_server::watcher::spawn_library_watcher;
use onritsu_server::{AppState, build_app};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tracing_subscriber::EnvFilter;

/// How long open connections (audio streams can last for minutes) may finish after a stop signal.
/// Docker kills the process 10 s after SIGTERM.
const SHUTDOWN_GRACE: Duration = Duration::from_secs(5);

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    let config = Config::from_env()?;
    for dir in [config.data_dir.clone(), config.cache_dir()] {
        std::fs::create_dir_all(&dir).with_context(|| format!("cannot create {}", dir.display()))?;
    }

    let db = Database::open(&config.db_path())?;

    // CLI subcommand: onritsu-server migrate-legacy <legacy_music.db> <username> [library_id]
    let args: Vec<String> = std::env::args().collect();
    if args.get(1).map(String::as_str) == Some("migrate-legacy") {
        let Some(legacy_path) = args.get(2) else {
            anyhow::bail!("usage: onritsu-server migrate-legacy <legacy_music.db> <username> [library_id]");
        };
        let Some(username) = args.get(3) else {
            anyhow::bail!("usage: onritsu-server migrate-legacy <legacy_music.db> <username> [library_id]");
        };
        let lib_id = args.get(4).map(String::as_str);
        let report = migrate_legacy_db(&db, &PathBuf::from(legacy_path), username, lib_id)?;
        println!("{}", serde_json::to_string_pretty(&report)?);
        return Ok(());
    }

    if let Some(ref music_dir) = config.default_music_dir
        && let Err(err) = ensure_default_library(&db, music_dir)
    {
        tracing::warn!("Could not register ONRITSU_MUSIC_DIR '{}': {err}", music_dir.display());
    }

    // Watcher scans all registered libraries once on startup and watches them live.
    spawn_library_watcher(db.clone(), config.cache_dir());
    spawn_analysis_worker(db.clone());
    spawn_session_cleanup(db.clone());

    let bind_addr = config.bind_addr;
    let state = AppState {
        config,
        db: db.clone(),
        login_guard: LoginGuard::default(),
    };

    let app = build_app(state);
    let listener = TcpListener::bind(bind_addr).await?;
    tracing::info!("onritsu-server listening on http://{bind_addr}");

    let (stopping_tx, stopping_rx) = oneshot::channel::<()>();
    let server = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(async move {
        shutdown_signal().await;
        let _ = stopping_tx.send(());
    });
    let grace_over = async {
        let _ = stopping_rx.await;
        tokio::time::sleep(SHUTDOWN_GRACE).await;
    };
    tokio::select! {
        res = async { server.await } => res?,
        () = grace_over => tracing::info!("closing connections that are still open"),
    }

    stop_ffmpeg().await;
    if let Err(err) = db.checkpoint() {
        tracing::warn!("WAL checkpoint failed: {err}");
    }
    // Scans and transcodes on blocking threads would keep the runtime alive past the grace period.
    std::process::exit(0);
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
    tracing::info!("shutting down onritsu-server");
}
