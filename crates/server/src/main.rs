use anyhow::Context;
use axum::serve::ListenerExt;
use onritsu_server::analysis::{spawn_analysis_worker, stop_ffmpeg};
use onritsu_server::auth::{LoginGuard, reset_password, spawn_session_cleanup};
use onritsu_server::config::Config;
use onritsu_server::db::Database;
use onritsu_server::lan;
use onritsu_server::library::ensure_default_library;
use onritsu_server::migrate::migrate_legacy_db;
use onritsu_server::routes::importers::ensure_preset_importer;
use onritsu_server::update;
use onritsu_server::watcher::spawn_library_watcher;
use onritsu_server::{AppState, build_app};
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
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
    let args: Vec<String> = std::env::args().skip(1).collect();
    if !args.is_empty() {
        // `check-database` is how a server tries the very program it calls.
        if ["reset-password", "migrate-legacy", "version", "--version", "-V"].contains(&args[0].as_str()) {
            update::enter_command(&config, &args);
        }
        return run_command(&config, &args.iter().map(String::as_str).collect::<Vec<_>>());
    }
    for dir in [config.data_dir.clone(), config.cache_dir()] {
        std::fs::create_dir_all(&dir).with_context(|| format!("cannot create {}", dir.display()))?;
    }

    update::enter(&config);
    let db = Database::open(&config.db_path())?;

    if let Some(ref music_dir) = config.default_music_dir
        && let Err(err) = ensure_default_library(&db, music_dir)
    {
        tracing::warn!("Could not register ONRITSU_MUSIC_DIR '{}': {err}", music_dir.display());
    }

    if let Some(ref importer) = config.importer {
        ensure_preset_importer(&db, importer)?;
    }

    // Watcher scans all registered libraries once on startup and watches them live.
    spawn_library_watcher(db.clone(), config.cache_dir());
    spawn_analysis_worker(db.clone());
    spawn_session_cleanup(db.clone());

    let bind_addr = config.bind_addr;
    let announced = config.clone();
    let state = AppState {
        config,
        db: db.clone(),
        login_guard: LoginGuard::default(),
        subsonic_catalogs: Default::default(),
        imports: Default::default(),
        updates: Default::default(),
    };
    let updates = state.updates.clone();
    update::spawn_updater(&state);

    let app = build_app(state);
    // Otherwise the last part of a short answer waits 40 ms for the client.
    let listener = TcpListener::bind(bind_addr).await?.tap_io(|tcp| {
        let _ = tcp.set_nodelay(true);
    });
    tracing::info!("onritsu-server listening on http://{bind_addr}");
    lan::announce(&announced, &db.server_id()?);

    let (stopping_tx, stopping_rx) = oneshot::channel::<()>();
    let restarts = Arc::new(AtomicBool::new(false));
    let restarting = restarts.clone();
    let server = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(async move {
        tokio::select! {
            () = shutdown_signal() => {}
            () = updates.restart_wanted() => restarting.store(true, Ordering::Relaxed),
        }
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
    if restarts.load(Ordering::Relaxed) {
        tracing::error!("the new version was not started: {}", update::restart());
    }
    // Scans and transcodes on blocking threads would keep the runtime alive past the grace period.
    std::process::exit(0);
}

const USAGE: &str = "usage:
  onritsu-server                     start the server
  onritsu-server reset-password <username>
  onritsu-server migrate-legacy <legacy_music.db> <username> [library_id]
  onritsu-server check-database <file>
  onritsu-server version";

/// Commands work on the database of `ONRITSU_DATA_DIR`, also while the server runs.
fn run_command(config: &Config, args: &[&str]) -> anyhow::Result<()> {
    let open = || {
        let path = config.db_path();
        // Opening would create an empty one, and the command would seem to have worked.
        anyhow::ensure!(path.is_file(), "no database at {}, set ONRITSU_DATA_DIR", path.display());
        Database::open(&path)
    };
    match args {
        ["reset-password", username] => {
            let password = reset_password(&open()?, username)?;
            println!("New password: {password}");
        }
        ["migrate-legacy", legacy_path, username, rest @ ..] if rest.len() <= 1 => {
            let report = migrate_legacy_db(&open()?, Path::new(legacy_path), username, rest.first().copied())?;
            println!("{}", serde_json::to_string_pretty(&report)?);
        }
        // How a server tries a new version on a copy, see update.rs. It is brought up to date.
        ["check-database", path] => {
            anyhow::ensure!(Path::new(path).is_file(), "no database at {path}");
            Database::open(Path::new(path))?.user_count()?;
        }
        ["version" | "--version" | "-V"] => println!("onritsu-server {}", env!("CARGO_PKG_VERSION")),
        ["help" | "--help" | "-h"] => println!("{USAGE}"),
        _ => anyhow::bail!("{USAGE}"),
    }
    Ok(())
}

/// A program that starts the server can hold its input open, and the server stops when it is closed.
/// Works on every system, also when the program crashes.
async fn starter_gone() {
    if std::env::var_os("ONRITSU_STOP_WITH_STDIN").is_none() {
        return std::future::pending().await;
    }
    // Not on a thread of the runtime, which would wait for it.
    let (gone, wait) = oneshot::channel();
    std::thread::spawn(move || {
        let _ = std::io::copy(&mut std::io::stdin(), &mut std::io::sink());
        let _ = gone.send(());
    });
    let _ = wait.await;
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

    #[cfg(windows)]
    let terminate = async {
        use tokio::signal::windows::{ctrl_close, ctrl_shutdown};
        if let (Ok(mut close), Ok(mut shutdown)) = (ctrl_close(), ctrl_shutdown()) {
            tokio::select! {
                _ = close.recv() => {}
                _ = shutdown.recv() => {}
            }
        }
    };

    tokio::select! {
        () = ctrl_c => {}
        () = terminate => {}
        () = starter_gone() => {}
    }
    tracing::info!("shutting down onritsu-server");
}
