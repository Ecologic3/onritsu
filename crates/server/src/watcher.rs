use crate::db::Database;
use crate::library::{
    ScanError, ScanReport, library_available, prune_unused_covers, root_identity, scan_library,
};
use notify::event::{CreateKind, Flag, ModifyKind, RemoveKind};
use notify::{ErrorKind, Event, EventKind, RecommendedWatcher, RecursiveMode, Watcher};
use onritsu_core::{AudioFormat, is_ignored_path, relative_path};
use rusqlite::{OptionalExtension, params};
use std::collections::{HashMap, HashSet};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::mpsc;
use std::time::{Duration, Instant, UNIX_EPOCH};

/// More changed paths than this are not compared one by one, the library is simply scanned.
const MAX_TRACKED_PATHS: usize = 64;
const COVER_CLEANUP_INTERVAL: Duration = Duration::from_secs(86_400);

struct Timing {
    /// Quiet time after the last change before a scan starts.
    debounce: Duration,
    /// Scan at the latest this long after the first change, even if files keep changing.
    max_wait: Duration,
    /// How often new, removed, lost and returned library folders are looked for.
    sync: Duration,
    /// Shortest and longest pause between attempts to read what the last scan could not.
    retry: (Duration, Duration),
    /// Scan interval for folders that cannot be watched completely, and for network drives.
    poll: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Self {
            debounce: Duration::from_millis(1500),
            max_wait: Duration::from_secs(30),
            sync: Duration::from_secs(10),
            retry: (Duration::from_secs(10), Duration::from_secs(3600)),
            poll: Duration::from_secs(600),
        }
    }
}

struct WatchedLibrary {
    root: PathBuf,
    /// `None` while the folder does not exist.
    identity: Option<(u64, u64)>,
    /// What the last scan could not read, and when to look again.
    unreadable: Vec<PathBuf>,
    retry_at: Instant,
    retry_delay: Duration,
    /// Set when some folders have no watch, or when it would miss changes of other machines.
    poll_at: Option<Instant>,
}

/// Changes seen in one library since its last scan.
struct PendingScan {
    first: Instant,
    last: Instant,
    /// `None` when a scan is needed whatever the paths look like.
    paths: Option<HashSet<PathBuf>>,
    immediate: bool,
}

struct LibraryWatcher {
    db: Database,
    cache_dir: PathBuf,
    timing: Timing,
    libraries: HashMap<String, WatchedLibrary>,
    pending: HashMap<String, PendingScan>,
    scans: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
}

/// Spawns a lightweight background thread that scans all registered libraries once, watches them
/// for filesystem changes, and follows libraries that are added, removed, or come and go.
pub fn spawn_library_watcher(db: Database, cache_dir: PathBuf) {
    std::thread::Builder::new()
        .name("onritsu-watcher".into())
        .spawn(move || LibraryWatcher::new(db, cache_dir, Timing::default()).run())
        .ok();
}

/// Whether an event can change what a scan finds. Opening and reading files, which a scan does
/// itself, and metadata changes never do.
fn is_relevant_kind(event: &Event) -> bool {
    match event.kind {
        EventKind::Any | EventKind::Create(_) | EventKind::Remove(_) => true,
        EventKind::Modify(kind) => !matches!(kind, ModifyKind::Metadata(_)),
        EventKind::Access(_) => false,
        EventKind::Other => event.flag() == Some(Flag::Rescan),
    }
}

/// Whether a changed path below a library root can hold audio. Removed and renamed paths may
/// have been folders, whatever their name looks like.
fn is_relevant_path(kind: EventKind, root: &Path, path: &Path) -> bool {
    let Ok(rel) = path.strip_prefix(root) else {
        return false;
    };
    if is_ignored_path(rel) {
        return false;
    }
    match kind {
        EventKind::Create(CreateKind::Folder)
        | EventKind::Remove(RemoveKind::Folder | RemoveKind::Any | RemoveKind::Other)
        | EventKind::Modify(ModifyKind::Name(_)) => true,
        // Windows also reports the folder around a change. What is in it has an event of its own.
        EventKind::Modify(_) => AudioFormat::from_path(path).is_some(),
        _ => AudioFormat::from_path(path).is_some() || path.is_dir(),
    }
}

/// Watches `dir` and everything below it. An unreadable folder ends a recursive watch early, so
/// the folders next to it are added one by one. Returns `false` if some of them have no watch.
fn watch_tree(watcher: &mut RecommendedWatcher, dir: &Path) -> bool {
    let Err(err) = watcher.watch(dir, RecursiveMode::Recursive) else {
        return true;
    };
    if matches!(err.kind, ErrorKind::MaxFilesWatch) {
        tracing::warn!(
            "Too many folders to watch in '{}', raise fs.inotify.max_user_watches",
            dir.display()
        );
        return false;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return true; // The scan reports it, and it is tried again later.
    };
    let mut complete = true;
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_dir() || is_ignored_path(Path::new(&entry.file_name())) {
            continue;
        }
        // Linked folders may lead back here.
        let is_link = entry.file_type().is_ok_and(|t| t.is_symlink());
        complete &= !is_link && watch_tree(watcher, &path);
    }
    complete
}

/// Filesystems on which changes made by another machine cause no event here.
const NETWORK_FILESYSTEMS: &[&str] = &[
    "nfs", "nfs4", "cifs", "smb3", "smbfs", "ceph", "9p", "afs", "glusterfs", "fuse.sshfs", "fuse.rclone",
    "fuse.glusterfs", "fuse.s3fs", "fuse.davfs", "davfs",
];

/// Whether `root` or a folder in it is on a network drive. Always false where Linux does not tell.
fn is_on_network(root: &Path) -> bool {
    std::fs::read_to_string("/proc/self/mountinfo").is_ok_and(|mounts| has_network_mount(&mounts, root))
}

fn has_network_mount(mountinfo: &str, root: &Path) -> bool {
    // "36 35 98:0 / /mnt/music rw - nfs4 nas:/music rw", with octal escapes in the path.
    let mounts: Vec<(PathBuf, bool)> = mountinfo
        .lines()
        .filter_map(|line| {
            let (mount, filesystem) = line.split_once(" - ")?;
            let point = mount.split(' ').nth(4)?;
            let point = point.replace("\\040", " ").replace("\\011", "\t").replace("\\012", "\n").replace("\\134", "\\");
            Some((PathBuf::from(point), NETWORK_FILESYSTEMS.contains(&filesystem.split(' ').next()?)))
        })
        .collect();
    // Of mounts at the same place, the last one is on top.
    let below = mounts.iter().any(|(point, network)| *network && point.starts_with(root));
    let own = mounts
        .iter()
        .filter(|(point, _)| root.starts_with(point))
        .max_by_key(|(point, _)| point.components().count());
    below || own.is_some_and(|(_, network)| *network)
}

fn is_readable(path: &Path) -> bool {
    match std::fs::metadata(path) {
        Ok(meta) if meta.is_dir() => std::fs::read_dir(path).is_ok(),
        Ok(_) => std::fs::File::open(path).is_ok(),
        Err(_) => false,
    }
}

impl LibraryWatcher {
    fn new(db: Database, cache_dir: PathBuf, timing: Timing) -> Self {
        Self {
            db,
            cache_dir,
            timing,
            libraries: HashMap::new(),
            pending: HashMap::new(),
            scans: Arc::default(),
            stop: Arc::default(),
        }
    }

    fn run(mut self) {
        let (tx, rx) = mpsc::channel::<notify::Result<Event>>();
        let handler = move |event: notify::Result<Event>| {
            if event.as_ref().map_or(true, is_relevant_kind) {
                let _ = tx.send(event);
            }
        };
        let mut watcher = match RecommendedWatcher::new(handler, notify::Config::default()) {
            Ok(w) => w,
            Err(err) => {
                tracing::warn!("Could not initialize filesystem watcher: {err}");
                return;
            }
        };

        self.sync_libraries(&mut watcher);
        let mut last_sync = Instant::now();
        let mut last_cleanup: Option<Instant> = None;
        let tick = (self.timing.debounce / 3).min(Duration::from_millis(400));

        while !self.stop.load(Ordering::Relaxed) {
            if last_sync.elapsed() >= self.timing.sync {
                self.sync_libraries(&mut watcher);
                last_sync = Instant::now();
            }
            match rx.recv_timeout(tick) {
                Ok(first) => {
                    self.note_event(first);
                    for event in rx.try_iter() {
                        self.note_event(event);
                    }
                }
                Err(mpsc::RecvTimeoutError::Timeout) => {}
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
            self.run_due_scans();
            if self.pending.is_empty()
                && last_cleanup.is_none_or(|t| t.elapsed() >= COVER_CLEANUP_INTERVAL)
            {
                prune_unused_covers(&self.db, &self.cache_dir);
                last_cleanup = Some(Instant::now());
            }
        }
    }

    fn registered_libraries(&self) -> rusqlite::Result<Vec<(String, PathBuf)>> {
        self.db.with_conn(|c| {
            let mut stmt = c.prepare("SELECT id, root_path FROM libraries ORDER BY created_at ASC")?;
            let rows =
                stmt.query_map([], |r| Ok((r.get(0)?, PathBuf::from(r.get::<_, String>(1)?))))?;
            rows.collect()
        })
    }

    /// Follows changes of the library list and of the library folders themselves.
    fn sync_libraries(&mut self, watcher: &mut RecommendedWatcher) {
        let registered = match self.registered_libraries() {
            Ok(libs) => libs,
            Err(err) => {
                tracing::warn!("Watcher could not list libraries: {err}");
                return;
            }
        };

        let removed: Vec<String> = self
            .libraries
            .keys()
            .filter(|id| !registered.iter().any(|(r, _)| r == *id))
            .cloned()
            .collect();
        for id in removed {
            self.unwatch(watcher, &id);
            self.pending.remove(&id);
        }

        for (id, root) in &registered {
            let identity = root_identity(root);
            if !self.needs_new_watch(id, root, identity) {
                continue;
            }
            let retry_delay = self.libraries.get(id).map_or(self.timing.retry.0, |l| l.retry_delay);
            self.unwatch(watcher, id);
            let now = Instant::now();
            let complete = identity.is_none() || watch_tree(watcher, root);
            self.libraries.insert(
                id.clone(),
                WatchedLibrary {
                    root: root.clone(),
                    identity,
                    unreadable: Vec::new(),
                    retry_at: now,
                    retry_delay,
                    poll_at: (!complete || is_on_network(root)).then(|| now + self.timing.poll),
                },
            );
            if identity.is_some() {
                tracing::info!("Watching library folder '{}'", root.display());
                self.request_scan(id);
            }
        }
    }

    /// Whether a library is new, its folder appeared, disappeared or was exchanged, or something
    /// the last scan could not read is readable again.
    fn needs_new_watch(&mut self, id: &str, root: &Path, identity: Option<(u64, u64)>) -> bool {
        let now = Instant::now();
        let Some(lib) = self.libraries.get_mut(id) else {
            if identity.is_none() {
                tracing::warn!("Library folder '{}' does not exist", root.display());
            }
            return true;
        };
        if lib.identity != identity {
            if identity.is_none() {
                tracing::warn!("Library folder '{}' is gone, keeping its tracks", root.display());
            }
            return true;
        }
        if lib.poll_at.is_some_and(|at| now >= at) {
            lib.poll_at = Some(now + self.timing.poll);
            self.request_scan(id);
            return false;
        }
        if lib.unreadable.is_empty() || now < lib.retry_at {
            return false;
        }
        lib.retry_at = now + lib.retry_delay;
        let db = &self.db;
        lib.unreadable.iter().any(|path| {
            if path == root {
                library_available(db, id, path)
            } else {
                is_readable(path)
            }
        })
    }

    fn unwatch(&mut self, watcher: &mut RecommendedWatcher, id: &str) {
        let Some(old) = self.libraries.remove(id) else {
            return;
        };
        if old.identity.is_some() {
            let _ = watcher.unwatch(&old.root);
            // Older versions allowed overlapping libraries. They lost their watches as well.
            self.libraries
                .retain(|_, l| !l.root.starts_with(&old.root) && !old.root.starts_with(&l.root));
        }
    }

    fn request_scan(&mut self, id: &str) {
        let now = Instant::now();
        self.pending.insert(
            id.to_string(),
            PendingScan {
                first: now,
                last: now,
                paths: None,
                immediate: true,
            },
        );
    }

    fn note_event(&mut self, event: notify::Result<Event>) {
        let now = Instant::now();
        let event = match event {
            Ok(event) => event,
            Err(err) => {
                tracing::debug!("Watcher error: {err}");
                if matches!(err.kind, ErrorKind::MaxFilesWatch) {
                    for lib in self.libraries.values_mut() {
                        if err.paths.iter().any(|p| p.starts_with(&lib.root)) {
                            lib.poll_at.get_or_insert(now + self.timing.poll);
                        }
                    }
                }
                return;
            }
        };
        if event.need_rescan() {
            // The queue overflowed, so changes were lost.
            let ids: Vec<String> = self.libraries.keys().cloned().collect();
            for id in ids {
                self.request_scan(&id);
            }
            return;
        }
        for (id, lib) in &self.libraries {
            for path in &event.paths {
                if !is_relevant_path(event.kind, &lib.root, path) {
                    continue;
                }
                let pending = self.pending.entry(id.clone()).or_insert_with(|| PendingScan {
                    first: now,
                    last: now,
                    paths: Some(HashSet::new()),
                    immediate: false,
                });
                pending.last = now;
                if let Some(ref mut paths) = pending.paths {
                    paths.insert(path.clone());
                    if paths.len() > MAX_TRACKED_PATHS {
                        pending.paths = None;
                    }
                }
            }
        }
    }

    fn run_due_scans(&mut self) {
        let due: Vec<String> = self
            .pending
            .iter()
            .filter(|(_, p)| {
                p.immediate
                    || p.last.elapsed() >= self.timing.debounce
                    || p.first.elapsed() >= self.timing.max_wait
            })
            .map(|(id, _)| id.clone())
            .collect();
        for id in due {
            let pending = self.pending.remove(&id);
            let Some(root) = self.libraries.get(&id).map(|l| l.root.clone()) else {
                continue;
            };
            if let Some(paths) = pending.and_then(|p| p.paths)
                && paths.iter().all(|p| self.is_indexed(&id, &root, p))
            {
                continue;
            }
            self.scan(&id, &root);
        }
    }

    /// Whether the database already matches a changed path, as after our own uploads, tag edits
    /// and deletions.
    fn is_indexed(&self, id: &str, root: &Path, path: &Path) -> bool {
        if !path.starts_with(root) || path.to_str().is_none() || AudioFormat::from_path(path).is_none() {
            return false;
        }
        let rel = relative_path(root, path);
        let on_disk = match std::fs::metadata(path) {
            Ok(meta) if meta.is_file() => Some((
                meta.len() as i64,
                meta.modified()
                    .ok()
                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                    .map_or(0, |d| d.as_secs() as i64),
            )),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => None,
            _ => return false,
        };
        let in_db: rusqlite::Result<Option<(i64, i64)>> = self.db.with_conn(|c| {
            c.query_row(
                "SELECT file_size, mtime FROM tracks
                 WHERE library_id = ?1 AND rel_path = ?2 AND missing_since IS NULL",
                params![id, rel],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
        });
        in_db.is_ok_and(|known| known == on_disk)
    }

    fn scan(&mut self, id: &str, root: &Path) {
        self.scans.fetch_add(1, Ordering::Relaxed);
        let started = Instant::now();
        let result = catch_unwind(AssertUnwindSafe(|| scan_library(&self.db, &self.cache_dir, id)))
            .unwrap_or_else(|_| Err(anyhow::anyhow!("scan panicked")));
        let unreadable = match result {
            Ok(report) => {
                log_scan(root, &report, started.elapsed());
                report.unreadable
            }
            Err(err) if err.downcast_ref() == Some(&ScanError::Unavailable) => {
                tracing::warn!(
                    "Library folder '{}' is not available, keeping its tracks",
                    root.display()
                );
                vec![root.to_path_buf()]
            }
            Err(err) => {
                // The disk with the database is full, for example.
                tracing::warn!("Scan of '{}' failed: {err}", root.display());
                vec![root.to_path_buf()]
            }
        };
        if let Some(lib) = self.libraries.get_mut(id) {
            // Back off while the same problem persists after a retry.
            let (shortest, longest) = self.timing.retry;
            lib.retry_at = Instant::now() + lib.retry_delay;
            lib.retry_delay = if unreadable.is_empty() {
                shortest
            } else {
                (lib.retry_delay * 2).min(longest)
            };
            lib.unreadable = unreadable;
        }
    }
}

fn log_scan(root: &Path, report: &ScanReport, took: Duration) {
    let ScanReport {
        added,
        updated,
        removed,
        moved,
        restored,
        skipped,
        errors,
        ..
    } = report;
    let summary = format!(
        "Scanned '{}' in {:.1}s: {added} added, {updated} updated, {moved} moved, \
         {restored} restored, {removed} missing, {skipped} unchanged, {errors} errors",
        root.display(),
        took.as_secs_f32()
    );
    if report.has_changes() {
        tracing::info!("{summary}");
    } else {
        tracing::debug!("{summary}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::library::create_library;
    use crate::tests::{minimal_wav_bytes, test_state};
    use onritsu_core::{TagUpdate, write_track_tags};
    use std::fs;
    use tempfile::{TempDir, tempdir};

    struct Running {
        _data: TempDir,
        db: Database,
        scans: Arc<AtomicUsize>,
        stop: Arc<AtomicBool>,
    }

    impl Drop for Running {
        fn drop(&mut self) {
            self.stop.store(true, Ordering::Relaxed);
        }
    }

    impl Running {
        fn start(roots: &[&Path]) -> Self {
            let (data, state) = test_state();
            for root in roots {
                create_library(&state.db, "Music", root, None, true).unwrap();
            }
            let timing = Timing {
                debounce: Duration::from_millis(150),
                max_wait: Duration::from_millis(1500),
                sync: Duration::from_millis(100),
                retry: (Duration::from_millis(100), Duration::from_secs(1)),
                poll: Duration::from_secs(600),
            };
            let watcher = LibraryWatcher::new(state.db.clone(), state.config.cache_dir(), timing);
            let (scans, stop) = (watcher.scans.clone(), watcher.stop.clone());
            std::thread::spawn(move || watcher.run());
            Self {
                _data: data,
                db: state.db,
                scans,
                stop,
            }
        }

        fn scans(&self) -> usize {
            self.scans.load(Ordering::Relaxed)
        }

        /// Visible tracks as (path, id), sorted by path.
        fn tracks(&self) -> Vec<(String, String)> {
            self.db
                .with_conn(|c| {
                    let mut stmt = c.prepare(
                        "SELECT rel_path, id FROM tracks WHERE missing_since IS NULL ORDER BY rel_path",
                    )?;
                    stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?.collect()
                })
                .unwrap()
        }

        fn wait_for(&self, what: &str, done: impl Fn(&Self) -> bool) {
            let start = Instant::now();
            while !done(self) {
                assert!(start.elapsed() < Duration::from_secs(20), "timed out: {what}");
                std::thread::sleep(Duration::from_millis(20));
            }
        }

        fn wait_for_paths(&self, paths: &[&str]) {
            self.wait_for(&format!("{paths:?}"), |r| {
                r.tracks().iter().map(|(p, _)| p.as_str()).eq(paths.iter().copied())
            });
        }

        /// Lets everything that is already on its way happen, then counts further scans.
        fn scans_while_idle(&self) -> usize {
            std::thread::sleep(Duration::from_millis(600));
            let before = self.scans();
            std::thread::sleep(Duration::from_millis(1200));
            self.scans() - before
        }
    }

    fn add(path: &Path) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, minimal_wav_bytes()).unwrap();
    }

    #[test]
    fn idle_library_is_scanned_once_even_when_files_are_read() {
        let root = tempdir().unwrap();
        add(&root.path().join("Artist/Album/a.wav"));
        add(&root.path().join("b.wav"));
        let w = Running::start(&[root.path()]);
        w.wait_for_paths(&["Artist/Album/a.wav", "b.wav"]);
        assert_eq!(w.scans_while_idle(), 0);

        // What a scan, a player or a backup does: list, open, read, touch metadata.
        for _ in 0..3 {
            fs::read(root.path().join("b.wav")).unwrap();
            assert_eq!(fs::read_dir(root.path().join("Artist")).unwrap().count(), 1);
        }
        let file = fs::File::options().append(true).open(root.path().join("b.wav")).unwrap();
        let mtime = file.metadata().unwrap().modified().unwrap();
        file.set_modified(mtime).unwrap();
        fs::write(root.path().join("notes.txt"), "x").unwrap();
        fs::create_dir(root.path().join(".stversions")).unwrap();
        add(&root.path().join(".stversions/b.wav"));
        assert_eq!(w.scans_while_idle(), 0);
        assert_eq!(w.scans(), 1);
    }

    #[test]
    fn follows_created_renamed_and_removed_files_in_the_affected_library_only() {
        let (root, other) = (tempdir().unwrap(), tempdir().unwrap());
        add(&root.path().join("a.wav"));
        add(&other.path().join("quiet.wav"));
        let w = Running::start(&[root.path(), other.path()]);
        w.wait_for_paths(&["a.wav", "quiet.wav"]);
        assert_eq!((w.scans_while_idle(), w.scans()), (0, 2));

        fs::rename(root.path().join("a.wav"), root.path().join("renamed.wav")).unwrap();
        let id = w.tracks()[0].1.clone();
        w.wait_for_paths(&["quiet.wav", "renamed.wav"]);
        assert_eq!(w.tracks()[1].1, id);
        assert_eq!((w.scans_while_idle(), w.scans()), (0, 3));

        // A new folder is watched as well.
        add(&root.path().join("New/b.wav"));
        w.wait_for_paths(&["New/b.wav", "quiet.wav", "renamed.wav"]);
        assert_eq!(w.scans_while_idle(), 0);
        add(&root.path().join("New/c.wav"));
        w.wait_for_paths(&["New/b.wav", "New/c.wav", "quiet.wav", "renamed.wav"]);
        fs::remove_dir_all(root.path().join("New")).unwrap();
        w.wait_for_paths(&["quiet.wav", "renamed.wav"]);
    }

    #[test]
    fn network_drives_are_found_in_the_list_of_mounts() {
        let mounts = "22 1 8:1 / / rw,relatime shared:1 - ext4 /dev/sda1 rw\n\
                      40 22 0:45 / /mnt/my\\040nas rw shared:2 - cifs //nas/music rw\n\
                      41 22 0:46 / /srv/music/remote rw - fuse.sshfs me@host: rw\n\
                      42 40 8:2 / /mnt/my\\040nas/usb rw - ext4 /dev/sdb1 rw\n";
        for (root, network) in [
            ("/mnt/my nas", true),
            ("/mnt/my nas/Albums", true),
            ("/mnt/my nas/usb/Music", false),
            ("/mnt/my nasty", false),
            ("/srv/music", true),
            ("/home/user/Music", false),
        ] {
            assert_eq!(has_network_mount(mounts, Path::new(root)), network, "{root}");
        }
    }

    #[test]
    fn own_writes_that_are_already_in_the_database_cause_no_scan() {
        let root = tempdir().unwrap();
        let path = root.path().join("a.wav");
        add(&path);
        let w = Running::start(&[root.path()]);
        w.wait_for_paths(&["a.wav"]);
        assert_eq!((w.scans_while_idle(), w.scans()), (0, 1));

        let tags = TagUpdate {
            title: Some("Edited".into()),
            ..Default::default()
        };
        write_track_tags(&path, &tags).unwrap();
        let meta = fs::metadata(&path).unwrap();
        let mtime = meta.modified().unwrap().duration_since(UNIX_EPOCH).unwrap().as_secs();
        w.db.with_conn(|c| {
            c.execute(
                "UPDATE tracks SET file_size = ?1, mtime = ?2",
                params![meta.len() as i64, mtime as i64],
            )
        })
        .unwrap();
        assert_eq!((w.scans_while_idle(), w.scans()), (0, 1));

        // The same edit by another program is picked up.
        let tags = TagUpdate {
            title: Some("Edited elsewhere".into()),
            ..Default::default()
        };
        write_track_tags(&path, &tags).unwrap();
        w.wait_for("external edit", |w| w.scans() == 2);
    }

    #[test]
    fn recovers_when_the_root_disappears_and_comes_back() {
        let parent = tempdir().unwrap();
        let (root, away) = (parent.path().join("music"), parent.path().join("away"));
        add(&root.join("a.wav"));
        add(&root.join("b.wav"));
        let w = Running::start(&[&root]);
        w.wait_for_paths(&["a.wav", "b.wav"]);
        let before = w.tracks();

        fs::rename(&root, &away).unwrap();
        std::thread::sleep(Duration::from_millis(500));
        assert_eq!(w.tracks(), before);

        // Only an empty mount point, then the real folder again.
        fs::create_dir(&root).unwrap();
        std::thread::sleep(Duration::from_millis(500));
        assert_eq!(w.tracks(), before);
        assert_eq!(w.scans_while_idle(), 0);
        fs::remove_dir(&root).unwrap();
        fs::rename(&away, &root).unwrap();
        add(&root.join("c.wav"));
        w.wait_for_paths(&["a.wav", "b.wav", "c.wav"]);
        assert_eq!(w.tracks()[..2], before);

        // The new watch works.
        w.scans_while_idle();
        add(&root.join("d.wav"));
        w.wait_for_paths(&["a.wav", "b.wav", "c.wav", "d.wav"]);
    }

    #[test]
    fn scans_libraries_added_later_and_forgets_removed_ones() {
        let (first, second) = (tempdir().unwrap(), tempdir().unwrap());
        add(&first.path().join("a.wav"));
        add(&second.path().join("b.wav"));
        let w = Running::start(&[first.path()]);
        w.wait_for_paths(&["a.wav"]);
        let lib = create_library(&w.db, "Later", second.path(), None, true).unwrap();
        w.wait_for_paths(&["a.wav", "b.wav"]);
        add(&second.path().join("c.wav"));
        w.wait_for_paths(&["a.wav", "b.wav", "c.wav"]);

        crate::library::delete_library(&w.db, &lib.id).unwrap();
        w.scans_while_idle();
        add(&second.path().join("d.wav"));
        assert_eq!(w.scans_while_idle(), 0);
        w.wait_for_paths(&["a.wav"]);
    }

    #[cfg(unix)]
    #[test]
    fn an_unreadable_folder_is_scanned_and_watched_once_it_can_be_read() {
        use std::os::unix::fs::PermissionsExt;
        let root = tempdir().unwrap();
        add(&root.path().join("A/a.wav"));
        add(&root.path().join("Locked/b.wav"));
        add(&root.path().join("Z/z.wav"));
        let locked = root.path().join("Locked");
        fs::set_permissions(&locked, fs::Permissions::from_mode(0o000)).unwrap();
        if fs::read_dir(&locked).is_ok() {
            return; // root ignores permission bits
        }
        let w = Running::start(&[root.path()]);
        w.wait_for_paths(&["A/a.wav", "Z/z.wav"]);
        assert_eq!((w.scans_while_idle(), w.scans()), (0, 1));

        // The folders next to it are watched.
        add(&root.path().join("Z/y.wav"));
        w.wait_for_paths(&["A/a.wav", "Z/y.wav", "Z/z.wav"]);
        fs::set_permissions(&locked, fs::Permissions::from_mode(0o755)).unwrap();
        w.wait_for_paths(&["A/a.wav", "Locked/b.wav", "Z/y.wav", "Z/z.wav"]);
        assert_eq!(w.scans_while_idle(), 0);
        add(&locked.join("c.wav"));
        w.wait_for_paths(&["A/a.wav", "Locked/b.wav", "Locked/c.wav", "Z/y.wav", "Z/z.wav"]);
    }

    #[test]
    fn a_scan_that_failed_is_repeated() {
        let root = tempdir().unwrap();
        let w = Running::start(&[root.path()]);
        w.wait_for("first scan", |w| w.scans() == 1);
        w.db.with_conn(|c| {
            c.execute_batch("CREATE TRIGGER full BEFORE INSERT ON tracks BEGIN SELECT RAISE(ABORT, 'disk is full'); END")
        })
        .unwrap();
        add(&root.path().join("a.wav"));
        w.wait_for("failed scan", |w| w.scans() >= 2);
        assert!(w.tracks().is_empty());
        w.db.with_conn(|c| c.execute_batch("DROP TRIGGER full")).unwrap();
        w.wait_for_paths(&["a.wav"]);
        assert_eq!(w.scans_while_idle(), 0);
    }

    #[test]
    fn a_folder_that_never_rests_is_scanned_all_the_same() {
        let root = tempdir().unwrap();
        add(&root.path().join("a.wav"));
        let w = Running::start(&[root.path()]);
        w.wait_for_paths(&["a.wav"]);
        w.scans_while_idle();
        let busy = root.path().join("copying.wav");
        fs::write(&busy, b"").unwrap();
        let start = Instant::now();
        let before = w.scans();
        add(&root.path().join("b.wav"));
        while w.scans() == before {
            assert!(start.elapsed() < Duration::from_secs(20));
            let mut file = fs::File::options().append(true).open(&busy).unwrap();
            std::io::Write::write_all(&mut file, b"x").unwrap();
            std::thread::sleep(Duration::from_millis(30));
        }
        assert!(start.elapsed() >= Duration::from_millis(1000), "did not wait for the debounce");
        w.wait_for("b.wav", |w| w.tracks().iter().any(|(p, _)| p == "b.wav"));
    }
}
