use crate::db::Database;
use crate::library::{list_libraries, scan_library};
use notify::{Event, RecommendedWatcher, RecursiveMode, Watcher};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::mpsc;
use std::time::{Duration, Instant};

/// Spawns a lightweight background thread that performs an initial incremental scan of all
/// registered libraries, watches them for filesystem changes, and unwatches deleted libraries.
pub fn spawn_library_watcher(db: Database, cache_dir: PathBuf) {
    std::thread::Builder::new()
        .name("onritsu-watcher".into())
        .spawn(move || {
            // Startup incremental scan across all registered libraries.
            if let Ok(libs) = list_libraries(&db) {
                for lib in libs {
                    match scan_library(&db, &cache_dir, &lib.id) {
                        Ok(rep) => tracing::info!(
                            "Initial scan complete for '{}': +{} ~{} -{} (skipped {}, errors {})",
                            lib.name,
                            rep.added,
                            rep.updated,
                            rep.removed,
                            rep.skipped,
                            rep.errors
                        ),
                        Err(err) => {
                            tracing::warn!("Initial scan failed for '{}': {err}", lib.name);
                        }
                    }
                }
            }

            let (tx, rx) = mpsc::channel::<notify::Result<Event>>();
            let mut watcher = match RecommendedWatcher::new(tx, notify::Config::default()) {
                Ok(w) => w,
                Err(err) => {
                    tracing::warn!("Could not initialize filesystem watcher: {err}");
                    return;
                }
            };

            let mut watched: HashMap<String, PathBuf> = HashMap::new();
            let mut last_sync = Instant::now() - Duration::from_secs(60);
            let mut pending_libs: HashSet<String> = HashSet::new();
            let mut last_event: Option<Instant> = None;

            loop {
                // Refresh watched library paths every 15s: watch new ones, unwatch deleted ones.
                if last_sync.elapsed() >= Duration::from_secs(15) {
                    if let Ok(libs) = list_libraries(&db) {
                        let active_ids: HashSet<String> =
                            libs.iter().map(|l| l.id.clone()).collect();
                        let stale_ids: Vec<String> = watched
                            .keys()
                            .filter(|id| !active_ids.contains(*id))
                            .cloned()
                            .collect();
                        for stale_id in stale_ids {
                            if let Some(old_path) = watched.remove(&stale_id) {
                                // Only unwatch if no other active library shares the same path.
                                if !watched.values().any(|p| p == &old_path) {
                                    let _ = watcher.unwatch(&old_path);
                                }
                                pending_libs.remove(&stale_id);
                                tracing::info!(
                                    "Stopped watching removed library {} ({})",
                                    stale_id,
                                    old_path.display()
                                );
                            }
                        }

                        for lib in libs {
                            let path = PathBuf::from(&lib.root_path);
                            if !watched.contains_key(&lib.id) && path.is_dir() {
                                if let Err(err) = watcher.watch(&path, RecursiveMode::Recursive) {
                                    tracing::warn!("Failed watching '{}': {err}", path.display());
                                } else {
                                    tracing::info!(
                                        "Watching library '{}' ({})",
                                        lib.name,
                                        path.display()
                                    );
                                    watched.insert(lib.id, path);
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
