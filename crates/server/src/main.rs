use onritsu_server::analysis::spawn_analysis_worker;
use onritsu_server::auth::LoginGuard;
use onritsu_server::config::Config;
use onritsu_server::db::Database;
use onritsu_server::library::{ensure_default_library, scan_library};
use onritsu_server::migrate::migrate_legacy_db;
use onritsu_server::watcher::spawn_library_watcher;
use onritsu_server::{AppState, build_app};
use std::path::PathBuf;
use tokio::net::TcpListener;
use tracing_subscriber::EnvFilter;

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    let config = Config::from_env()?;
    std::fs::create_dir_all(&config.data_dir)?;
    std::fs::create_dir_all(config.cache_dir())?;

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
        && let Ok(Some(lib)) = ensure_default_library(&db, music_dir)
    {
        let db_scan = db.clone();
        let cache_dir = config.cache_dir();
        let lib_id = lib.id.clone();
        tokio::task::spawn_blocking(move || match scan_library(&db_scan, &cache_dir, &lib_id) {
            Ok(rep) => tracing::info!(
                "Initial scan complete for '{}': +{} ~{} -{} (skipped {}, errors {})",
                lib.name,
                rep.added,
                rep.updated,
                rep.removed,
                rep.skipped,
                rep.errors
            ),
            Err(err) => tracing::warn!("Initial scan failed: {err}"),
        });
    }

    spawn_library_watcher(db.clone(), config.cache_dir());
    spawn_analysis_worker(db.clone());

    let bind_addr = config.bind_addr;
    let state = AppState {
        config,
        db,
        login_guard: LoginGuard::default(),
    };

    let app = build_app(state);
    let listener = TcpListener::bind(bind_addr).await?;
    tracing::info!("onritsu-server listening on http://{bind_addr}");

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await?;

    Ok(())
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
