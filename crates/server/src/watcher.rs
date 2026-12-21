use crate::db::Database;
use crate::library::{list_libraries, scan_library};
use notify::{Event, RecommendedWatcher, RecursiveMode, Watcher};
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::mpsc;
use std::time::{Duration, Instant};

/// Spawns a lightweight background thread watching all registered library folders
/// and triggering debounced incremental rescans on file changes.
pub fn spawn_library_watcher(db: Database, cache_dir: PathBuf) {
    std::thread::Builder::new()
        .name("onritsu-watcher".into())
        .spawn(move || {
            let (tx, rx) = mpsc::channel::<notify::Result<Event>>();
            let mut watcher = match RecommendedWatcher::new(tx, notify::Config::default()) {
                Ok(w) => w,
                Err(err) => {
                    tracing::warn!("Could not initialize filesystem watcher: {err}");
                    return;
                }
            };

            let mut watched: Vec<(String, PathBuf)> = Vec::new();
            let mut last_sync = Instant::now() - Duration::from_secs(60);
            let mut pending_libs: HashSet<String> = HashSet::new();
            let mut last_event: Option<Instant> = None;

            loop {
                // Refresh watched library paths every 15s so newly added libraries get watched.
                if last_sync.elapsed() >= Duration::from_secs(15) {
                    if let Ok(libs) = list_libraries(&db) {
                        for lib in libs {
                            let path = PathBuf::from(&lib.root_path);
                            if !watched.iter().any(|(id, _)| id == &lib.id) && path.is_dir() {
                                if let Err(err) = watcher.watch(&path, RecursiveMode::Recursive) {
                                    tracing::warn!("Failed watching '{}': {err}", path.display());
                                } else {
                                    tracing::info!("Watching library '{}' ({})", lib.name, path.display());
                                    watched.push((lib.id, path));
                                }
                            }
                        }
                    }
                    last_sync = Instant::now();
                }

                match rx.recv_timeout(Duration::from_millis(400)) {
                    Ok(Ok(event)) => {
                        for p in &event.paths {
                            for (lib_id, root) in &watched {
                                if p.starts_with(root) {
                                    pending_libs.insert(lib_id.clone());
                                    last_event = Some(Instant::now());
                                }
                            }
                        }
                    }
                    Ok(Err(err)) => {
                        tracing::debug!("Watcher error: {err}");
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => {}
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                }

                if let Some(ev_time) = last_event
                    && ev_time.elapsed() >= Duration::from_millis(1500)
                    && !pending_libs.is_empty()
                {
                    let to_scan: Vec<String> = pending_libs.drain().collect();
                    last_event = None;
                    for lib_id in to_scan {
                        match scan_library(&db, &cache_dir, &lib_id) {
                            Ok(rep) if rep.added + rep.updated + rep.removed > 0 => {
                                tracing::info!(
                                    "Watcher rescanned library {}: +{} ~{} -{}",
                                    lib_id,
                                    rep.added,
                                    rep.updated,
                                    rep.removed
                                );
                            }
                            Ok(_) => {}
                            Err(err) => {
                                tracing::warn!("Watcher rescan failed for {lib_id}: {err}");
                            }
                        }
                    }
                }
            }
        })
        .ok();
}
