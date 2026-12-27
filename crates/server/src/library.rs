use crate::db::Database;
use crate::wanted;
use image::imageops::FilterType;
use onritsu_core::{
    AudioFormat, CoverArt, MetadataError, ScannedFile, TrackMetadata, UNKNOWN_ARTIST,
    is_ignored_path, read_track_metadata, root_is_empty, scan_audio_files,
};
use rusqlite::{OptionalExtension, Transaction, params};
use serde::Serialize;
use std::collections::{HashMap, HashSet};
use std::ffi::OsString;
use std::fs;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, LazyLock, Mutex, OnceLock, PoisonError, RwLock, TryLockError};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use uuid::Uuid;

/// Tracks written per transaction, so other requests get the database in between.
const SCAN_BATCH: usize = 200;
/// A track indexed this recently may be the new copy of a file that was moved by copy and delete.
const FRESH_COPY_SECS: i64 = 86_400;
/// Folder in the library root that receives uploads until they are complete.
pub const UPLOAD_STAGING_PREFIX: &str = ".onritsu-upload-";

static SCAN_LOCKS: LazyLock<Mutex<HashMap<String, Arc<Mutex<()>>>>> = LazyLock::new(Mutex::default);

fn library_scan_lock(library_id: &str) -> Arc<Mutex<()>> {
    let mut guard = SCAN_LOCKS.lock().unwrap_or_else(PoisonError::into_inner);
    guard
        .entry(library_id.to_string())
        .or_insert_with(|| Arc::new(Mutex::new(())))
        .clone()
}

pub fn is_scanning() -> bool {
    let locks = SCAN_LOCKS.lock().unwrap_or_else(PoisonError::into_inner);
    locks.values().any(|lock| matches!(lock.try_lock(), Err(TryLockError::WouldBlock)))
}

/// How long a file must have been left alone before its tags are edited. Something may still be
/// writing it.
const SETTLED_AFTER: Duration = Duration::from_secs(3);

/// What an audio file was like when this server wrote it last, if that was a moment ago.
#[derive(Default)]
pub(crate) struct OwnWrite(Option<(u64, SystemTime)>);

impl OwnWrite {
    pub(crate) fn remember(&mut self, meta: &fs::Metadata) {
        self.0 = meta.modified().ok().map(|t| (meta.len(), t));
    }

    /// Whether another program changed the file a moment ago.
    pub(crate) fn is_unsettled(&self, meta: &fs::Metadata) -> bool {
        let modified = meta.modified().ok();
        modified.is_some_and(is_fresh) && self.0 != modified.map(|t| (meta.len(), t))
    }
}

fn is_fresh(written: SystemTime) -> bool {
    written.elapsed().is_ok_and(|age| age < SETTLED_AFTER)
}

/// Held from the first look at an audio file until its changes are in the database.
pub(crate) fn file_lock(path: &Path) -> Arc<Mutex<OwnWrite>> {
    static LOCKS: OnceLock<Mutex<HashMap<PathBuf, Arc<Mutex<OwnWrite>>>>> = OnceLock::new();
    let map = LOCKS.get_or_init(|| Mutex::new(HashMap::new()));
    let path = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    let mut guard = map.lock().unwrap_or_else(PoisonError::into_inner);
    guard.retain(|_, lock| {
        Arc::strong_count(lock) > 1
            || lock.try_lock().is_ok_and(|write| write.0.is_some_and(|(_, t)| is_fresh(t)))
    });
    guard.entry(path).or_default().clone()
}

/// Size and modification time as the database stores them.
pub(crate) fn file_version(meta: &fs::Metadata) -> (i64, i64) {
    let mtime = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs() as i64);
    (meta.len() as i64, mtime)
}

/// Held for reading while a cover file is stored and until its hash is in the database,
/// so that the cleanup (which needs it for writing) never removes it in between.
pub(crate) fn cover_lock(cache_dir: &Path) -> Arc<RwLock<()>> {
    static LOCKS: OnceLock<Mutex<HashMap<PathBuf, Arc<RwLock<()>>>>> = OnceLock::new();
    let map = LOCKS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut guard = map.lock().unwrap_or_else(PoisonError::into_inner);
    guard
        .entry(cache_dir.to_path_buf())
        .or_insert_with(|| Arc::new(RwLock::new(())))
        .clone()
}

/// Expected outcomes of a scan request, to be told apart from internal errors.
#[derive(Debug, PartialEq, Eq)]
pub enum ScanError {
    LibraryNotFound,
    /// The root is missing, unreadable, or empty although tracks are known.
    Unavailable,
}

impl std::fmt::Display for ScanError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ScanError::LibraryNotFound => write!(f, "library not found"),
            ScanError::Unavailable => write!(f, "library folder is not available"),
        }
    }
}

impl std::error::Error for ScanError {}

#[derive(Debug, Clone, Serialize)]
pub struct LibraryRecord {
    pub id: String,
    pub name: String,
    pub root_path: String,
    pub owner_user_id: Option<String>,
    pub is_shared: bool,
    pub track_count: i64,
    pub created_at: i64,
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct ScanReport {
    pub library_id: String,
    pub added: usize,
    pub updated: usize,
    /// Tracks hidden because their file is gone.
    pub removed: usize,
    pub moved: usize,
    pub restored: usize,
    pub skipped: usize,
    pub errors: usize,
    /// Paths that could not be read, to be retried by the watcher.
    #[serde(skip)]
    pub unreadable: Vec<PathBuf>,
}

pub fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

pub fn list_libraries(db: &Database) -> rusqlite::Result<Vec<LibraryRecord>> {
    db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT l.id, l.name, l.root_path, l.owner_user_id, l.is_shared, l.created_at,
                    (SELECT COUNT(*) FROM tracks t WHERE t.library_id = l.id AND t.missing_since IS NULL) AS track_count
             FROM libraries l
             ORDER BY l.created_at ASC",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(LibraryRecord {
                id: r.get(0)?,
                name: r.get(1)?,
                root_path: r.get(2)?,
                owner_user_id: r.get(3)?,
                is_shared: r.get::<_, i64>(4)? != 0,
                created_at: r.get(5)?,
                track_count: r.get(6)?,
            })
        })?;
        rows.collect()
    })
}

pub fn list_libraries_for_user(db: &Database, user_id: &str) -> rusqlite::Result<Vec<LibraryRecord>> {
    db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT l.id, l.name, l.root_path, l.owner_user_id, l.is_shared, l.created_at,
                    (SELECT COUNT(*) FROM tracks t WHERE t.library_id = l.id AND t.missing_since IS NULL) AS track_count
             FROM libraries l
             WHERE l.is_shared = 1
                OR l.owner_user_id = ?1
                OR EXISTS (
                    SELECT 1 FROM library_members lm
                    WHERE lm.library_id = l.id AND lm.user_id = ?1
                )
             ORDER BY l.created_at ASC",
        )?;
        let rows = stmt.query_map(params![user_id], |r| {
            Ok(LibraryRecord {
                id: r.get(0)?,
                name: r.get(1)?,
                root_path: r.get(2)?,
                owner_user_id: r.get(3)?,
                is_shared: r.get::<_, i64>(4)? != 0,
                created_at: r.get(5)?,
                track_count: r.get(6)?,
            })
        })?;
        rows.collect()
    })
}

/// Whether the library folder can be used. An empty folder counts as unavailable once tracks
/// are known: it is most likely the mount point of a drive that is not there.
pub fn library_available(db: &Database, library_id: &str, root: &Path) -> bool {
    match root_is_empty(root) {
        Ok(false) => true,
        Ok(true) => !has_tracks(db, library_id).unwrap_or(true),
        Err(_) => false,
    }
}

fn has_tracks(db: &Database, library_id: &str) -> rusqlite::Result<bool> {
    db.with_conn(|c| {
        c.query_row(
            "SELECT EXISTS(SELECT 1 FROM tracks WHERE library_id = ?1)",
            params![library_id],
            |r| r.get(0),
        )
    })
}

pub fn create_library(
    db: &Database,
    name: &str,
    root_path: &Path,
    owner_user_id: Option<&str>,
    is_shared: bool,
) -> anyhow::Result<LibraryRecord> {
    let canonical = match onritsu_core::real_path(root_path) {
        Ok(path) if path.is_dir() => path,
        Err(err) if !matches!(err.kind(), ErrorKind::NotFound | ErrorKind::NotADirectory) => {
            anyhow::bail!("library path '{}' is not accessible: {err}", root_path.display());
        }
        _ => anyhow::bail!("Folder not found"),
    };
    let path_str = canonical.to_string_lossy().to_string();

    // Overlapping libraries would index, move and delete the same files twice.
    for existing in list_libraries(db)? {
        let other = Path::new(&existing.root_path);
        if other == canonical {
            anyhow::bail!("a library for '{}' already exists", canonical.display());
        }
        if canonical.starts_with(other) {
            anyhow::bail!("'{}' is inside the folder of another library", canonical.display());
        }
        if other.starts_with(&canonical) {
            anyhow::bail!("'{}' contains the folder of another library", canonical.display());
        }
    }

    let id = Uuid::now_v7().to_string();
    let created_at = now_unix();

    db.with_conn(|c| {
        c.execute(
            "INSERT INTO libraries (id, name, root_path, owner_user_id, is_shared, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![
                id,
                name.trim(),
                path_str,
                owner_user_id,
                if is_shared { 1 } else { 0 },
                created_at
            ],
        )
    })?;

    Ok(LibraryRecord {
        id,
        name: name.trim().to_string(),
        root_path: path_str,
        owner_user_id: owner_user_id.map(str::to_string),
        is_shared,
        track_count: 0,
        created_at,
    })
}

pub fn ensure_default_library(db: &Database, music_dir: &Path) -> anyhow::Result<Option<LibraryRecord>> {
    if !music_dir.exists() {
        tracing::warn!(
            "ONRITSU_MUSIC_DIR '{}' does not exist yet; skipping auto-register",
            music_dir.display()
        );
        return Ok(None);
    }
    let canonical = onritsu_core::real_path(music_dir)?;
    let path_str = canonical.to_string_lossy().to_string();

    let existing: Option<String> = db.with_conn(|c| {
        c.query_row(
            "SELECT id FROM libraries WHERE root_path = ?1 LIMIT 1",
            params![path_str],
            |r| r.get(0),
        )
        .optional()
    })?;

    if let Some(id) = existing {
        let libs = list_libraries(db)?;
        return Ok(libs.into_iter().find(|l| l.id == id));
    }

    let name = canonical
        .file_name()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("Music");

    let lib = create_library(db, name, &canonical, None, true)?;
    tracing::info!("Registered default library '{}' at {}", lib.name, lib.root_path);
    Ok(Some(lib))
}

pub fn delete_library(db: &Database, library_id: &str) -> rusqlite::Result<bool> {
    let changed = db.with_conn(|c| {
        c.execute("DELETE FROM libraries WHERE id = ?1", params![library_id])
    })?;
    Ok(changed > 0)
}

/// A track row as it was when the scan started.
struct KnownTrack {
    id: String,
    rel_path: String,
    file_size: i64,
    mtime: i64,
    format: String,
    duration_ms: i64,
    title: String,
    artist: String,
    album: Option<String>,
    cover_hash: Option<String>,
    missing_since: Option<i64>,
    created_at: i64,
}

impl KnownTrack {
    fn is_unchanged(&self, file: &ScannedFile) -> bool {
        self.file_size == file.file_size as i64
            && self.mtime == file.mtime
            // Older versions stored raw AAC as M4A.
            && !(file.format == AudioFormat::Aac && self.format != "aac")
    }
}

/// A file whose tags were read during this scan. The cover itself is already in the cache.
struct ReadFile {
    file: ScannedFile,
    meta: TrackMetadata,
    cover_hash: Option<String>,
}

enum TrackWrite {
    Insert(ReadFile),
    Update { id: String, read: ReadFile },
    Move { id: String, read: ReadFile },
    Restore { id: String },
    Hide { id: String },
}

fn load_known_tracks(db: &Database, library_id: &str) -> rusqlite::Result<Vec<KnownTrack>> {
    db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT id, rel_path, file_size, mtime, format, duration_ms, title, artist, album,
                    cover_hash, missing_since, created_at
             FROM tracks WHERE library_id = ?1",
        )?;
        let rows = stmt.query_map(params![library_id], |r| {
            Ok(KnownTrack {
                id: r.get(0)?,
                rel_path: r.get(1)?,
                file_size: r.get(2)?,
                mtime: r.get(3)?,
                format: r.get(4)?,
                duration_ms: r.get(5)?,
                title: r.get(6)?,
                artist: r.get(7)?,
                album: r.get(8)?,
                cover_hash: r.get(9)?,
                missing_since: r.get(10)?,
                created_at: r.get(11)?,
            })
        })?;
        rows.collect()
    })
}

/// Rewrites everything read from the file. Analysis results stay, see [`reset_analysis`]. The public
/// cover link belongs to the old cover, so it goes with it.
fn update_track(tx: &Transaction<'_>, id: &str, read: &ReadFile, ts: i64) -> rusqlite::Result<()> {
    let ReadFile { file, meta, cover_hash } = read;
    tx.execute(
        "UPDATE tracks SET
            rel_path = ?1, file_size = ?2, mtime = ?3, format = ?4, duration_ms = ?5,
            bitrate_kbps = ?6, sample_rate = ?7, channels = ?8,
            title = ?9, artist = ?10, album_artist = ?11, album = ?12,
            track_number = ?13, disc_number = ?14, year = ?15, genre = ?16,
            public_cover_url = CASE WHEN cover_hash IS ?17 THEN public_cover_url END,
            cover_hash = ?17, updated_at = ?18, missing_since = NULL
         WHERE id = ?19",
        params![
            file.rel_path,
            file.file_size as i64,
            file.mtime,
            meta.format.as_str(),
            meta.duration_ms as i64,
            meta.bitrate_kbps.map(i64::from),
            meta.sample_rate.map(i64::from),
            meta.channels.map(i64::from),
            meta.title,
            meta.artist,
            meta.album_artist,
            meta.album,
            meta.track_number.map(i64::from),
            meta.disc_number.map(i64::from),
            meta.year.map(i64::from),
            meta.genre,
            cover_hash,
            ts,
            id,
        ],
    )?;
    Ok(())
}

fn reset_analysis(tx: &Transaction<'_>, id: &str) -> rusqlite::Result<()> {
    tx.execute(
        "UPDATE tracks SET lufs = NULL, true_peak_db = NULL, replay_gain_db = NULL,
                waveform_blob = NULL, loudness_failed_at = NULL, waveform_failed_at = NULL
         WHERE id = ?1",
        params![id],
    )?;
    Ok(())
}

fn insert_track(
    tx: &Transaction<'_>,
    library_id: &str,
    read: &ReadFile,
    ts: i64,
) -> rusqlite::Result<()> {
    let ReadFile { file, meta, cover_hash } = read;
    tx.execute(
        "INSERT INTO tracks (
            id, library_id, rel_path, file_size, mtime, format, duration_ms,
            bitrate_kbps, sample_rate, channels, title, artist, album_artist, album,
            track_number, disc_number, year, genre, cover_hash, created_at, updated_at
        ) VALUES (
            ?1, ?2, ?3, ?4, ?5, ?6, ?7,
            ?8, ?9, ?10, ?11, ?12, ?13, ?14,
            ?15, ?16, ?17, ?18, ?19, ?20, ?20
        )",
        params![
            Uuid::now_v7().to_string(),
            library_id,
            file.rel_path,
            file.file_size as i64,
            file.mtime,
            meta.format.as_str(),
            meta.duration_ms as i64,
            meta.bitrate_kbps.map(i64::from),
            meta.sample_rate.map(i64::from),
            meta.channels.map(i64::from),
            meta.title,
            meta.artist,
            meta.album_artist,
            meta.album,
            meta.track_number.map(i64::from),
            meta.disc_number.map(i64::from),
            meta.year.map(i64::from),
            meta.genre,
            cover_hash,
            ts,
        ],
    )?;
    Ok(())
}

/// Collects the writes of one scan and commits them in batches between the file reads.
struct ScanWriter<'a> {
    db: &'a Database,
    library_id: &'a str,
    ts: i64,
    batch: Vec<TrackWrite>,
}

impl ScanWriter<'_> {
    fn push(&mut self, write: TrackWrite) -> rusqlite::Result<()> {
        self.batch.push(write);
        if self.batch.len() >= SCAN_BATCH {
            self.flush()?;
        }
        Ok(())
    }

    fn flush(&mut self) -> rusqlite::Result<()> {
        if self.batch.is_empty() {
            return Ok(());
        }
        let batch = std::mem::take(&mut self.batch);
        self.db.with_tx(|tx| {
            for write in &batch {
                match write {
                    TrackWrite::Insert(read) => insert_track(tx, self.library_id, read, self.ts)?,
                    TrackWrite::Update { id, read } => {
                        update_track(tx, id, read, self.ts)?;
                        reset_analysis(tx, id)?;
                    }
                    TrackWrite::Move { id, read } => update_track(tx, id, read, self.ts)?,
                    TrackWrite::Restore { id } => {
                        tx.execute(
                            "UPDATE tracks SET missing_since = NULL WHERE id = ?1",
                            params![id],
                        )?;
                    }
                    TrackWrite::Hide { id } => {
                        tx.execute(
                            "UPDATE tracks SET missing_since = ?1 WHERE id = ?2 AND missing_since IS NULL",
                            params![self.ts, id],
                        )?;
                    }
                }
            }
            Ok(())
        })
    }

    /// Commits moves that trade paths with each other, all at once. Tracks in `evicted` lost
    /// their file and their path to another track. They are hidden under a path that no file has.
    /// `merged` holds hidden tracks and the ones that come in their place and take over their
    /// playlists, favorites and plays.
    fn swap(
        &self,
        moves: &[(&KnownTrack, ReadFile)],
        evicted: &[&KnownTrack],
        merged: &[(&KnownTrack, &KnownTrack)],
    ) -> rusqlite::Result<()> {
        self.db.with_tx(|tx| {
            for (old, new) in merged {
                for table in ["playlist_tracks", "favorites", "play_events"] {
                    tx.execute(
                        &format!("UPDATE OR IGNORE {table} SET track_id = ?1 WHERE track_id = ?2"),
                        params![new.id, old.id],
                    )?;
                }
                // Entries that the new track had already go with the old one.
                tx.execute("DELETE FROM tracks WHERE id = ?1", params![old.id])?;
            }
            for track in moves.iter().map(|(t, _)| *t).chain(evicted.iter().copied()) {
                let file_name = track.rel_path.rsplit('/').next().unwrap_or_default();
                tx.execute(
                    "UPDATE tracks SET rel_path = '.replaced/' || id || '/' || ?1,
                            missing_since = COALESCE(missing_since, ?2)
                     WHERE id = ?3",
                    params![file_name, self.ts, track.id],
                )?;
            }
            for (track, read) in moves {
                update_track(tx, &track.id, read, self.ts)?;
            }
            Ok(())
        })
    }

    /// Gives `track` the path of `copy`, a row created for the same file a moment ago.
    /// Does nothing when something already refers to the copy.
    fn merge_fresh_copy(&self, track: &KnownTrack, copy: &KnownTrack) -> rusqlite::Result<bool> {
        self.db.with_tx(|tx| {
            let deleted = tx.execute(
                "DELETE FROM tracks WHERE id = ?1
                   AND NOT EXISTS (SELECT 1 FROM playlist_tracks WHERE track_id = ?1)
                   AND NOT EXISTS (SELECT 1 FROM favorites WHERE track_id = ?1)
                   AND NOT EXISTS (SELECT 1 FROM play_events WHERE track_id = ?1)",
                params![copy.id],
            )?;
            if deleted == 0 {
                return Ok(false);
            }
            tx.execute(
                "UPDATE tracks SET rel_path = ?1, file_size = ?2, mtime = ?3, title = ?4,
                        updated_at = ?5, missing_since = NULL
                 WHERE id = ?6",
                params![copy.rel_path, copy.file_size, copy.mtime, copy.title, self.ts, track.id],
            )?;
            Ok(true)
        })
    }
}

/// One side of a possible move: a track whose file is gone or was replaced, or a file that is
/// new or replaced another one. `in_place` marks the replaced ones.
struct MoveCandidate<'a> {
    rel_path: &'a str,
    file_size: i64,
    mtime: i64,
    duration_ms: i64,
    title: &'a str,
    artist: &'a str,
    album: Option<&'a str>,
    in_place: bool,
    /// The file of the track was gone before this scan. Always false for files.
    missing: bool,
}

impl<'a> MoveCandidate<'a> {
    fn from_track(track: &'a KnownTrack, in_place: bool) -> Self {
        Self {
            rel_path: &track.rel_path,
            file_size: track.file_size,
            mtime: track.mtime,
            duration_ms: track.duration_ms,
            title: &track.title,
            artist: &track.artist,
            album: track.album.as_deref(),
            in_place,
            missing: track.missing_since.is_some(),
        }
    }

    fn from_file(read: &'a ReadFile, in_place: bool) -> Self {
        Self {
            rel_path: &read.file.rel_path,
            file_size: read.file.file_size as i64,
            mtime: read.file.mtime,
            duration_ms: read.meta.duration_ms as i64,
            title: &read.meta.title,
            artist: &read.meta.artist,
            album: read.meta.album.as_deref(),
            in_place,
            missing: false,
        }
    }

    /// Whether a changed file at the same path is still a version of this track: the same
    /// recording with other tags, or the same song in another encoding.
    fn is_version_of(&self, other: &Self) -> bool {
        self.duration_ms == other.duration_ms
            || (self.title == other.title
                && self.artist == other.artist
                && self.artist != UNKNOWN_ARTIST)
    }

    /// The title is only the file name, so it changes with a rename.
    fn is_untitled(&self) -> bool {
        Path::new(self.rel_path).file_stem().and_then(|s| s.to_str()) == Some(self.title)
    }
}

const MOVE_RANKS: u8 = 14;

/// How well a file fits a track, lower is better. `None` when it is not the same recording.
/// Size and length are equal already. A track that lost its file just now comes before one that has
/// been missing for longer, even if that one was at the same path.
fn move_rank(track: &MoveCandidate<'_>, file: &MoveCandidate<'_>) -> Option<u8> {
    let same_title = track.title == file.title;
    if track.artist != file.artist
        || track.album != file.album
        || !(same_title || (track.is_untitled() && file.is_untitled()))
    {
        return None;
    }
    let missing = if track.missing { MOVE_RANKS / 2 } else { 0 };
    if track.rel_path == file.rel_path {
        return Some(missing);
    }
    // The modification time survives a rename. Without it, only real tags are proof enough.
    let strong = track.mtime == file.mtime;
    let tagged = same_title && track.artist != UNKNOWN_ARTIST;
    if !strong && (!tagged || track.in_place || file.in_place) {
        return None;
    }
    let common_tail = track
        .rel_path
        .rsplit('/')
        .zip(file.rel_path.rsplit('/'))
        .take_while(|(a, b)| a == b)
        .count();
    let by_path = match common_tail {
        0 => 3,
        1 => 2,
        _ => 1,
    };
    Some(missing + if strong { by_path } else { by_path + 3 })
}

/// Pairs tracks with the files they moved to, as indices. Only pairs that are unique at their
/// rank count: identical copies without anything to tell them apart are not guessed.
fn match_moves(tracks: &[MoveCandidate<'_>], files: &[MoveCandidate<'_>]) -> Vec<(usize, usize)> {
    const MAX_PAIRS: usize = 250_000;
    let mut buckets: HashMap<(i64, i64), (Vec<usize>, Vec<usize>)> = HashMap::new();
    for (i, t) in tracks.iter().enumerate() {
        buckets.entry((t.file_size, t.duration_ms)).or_default().0.push(i);
    }
    for (i, f) in files.iter().enumerate() {
        if let Some(bucket) = buckets.get_mut(&(f.file_size, f.duration_ms)) {
            bucket.1.push(i);
        }
    }

    let mut file_of: HashMap<usize, usize> = HashMap::new();
    let mut track_of: HashMap<usize, usize> = HashMap::new();
    for (bucket_tracks, bucket_files) in buckets.values() {
        if bucket_tracks.len() * bucket_files.len() > MAX_PAIRS {
            continue;
        }
        let mut ranked: Vec<Vec<(usize, usize)>> = vec![Vec::new(); usize::from(MOVE_RANKS)];
        for &t in bucket_tracks {
            for &f in bucket_files {
                if let Some(rank) = move_rank(&tracks[t], &files[f]) {
                    ranked[usize::from(rank)].push((t, f));
                }
            }
        }
        for mut pairs in ranked {
            pairs.retain(|(t, f)| !file_of.contains_key(t) && !track_of.contains_key(f));
            let mut per_track: HashMap<usize, usize> = HashMap::new();
            let mut per_file: HashMap<usize, usize> = HashMap::new();
            for (t, f) in &pairs {
                *per_track.entry(*t).or_default() += 1;
                *per_file.entry(*f).or_default() += 1;
            }
            for (t, f) in pairs {
                if per_track[&t] == 1 && per_file[&f] == 1 {
                    file_of.insert(t, f);
                    track_of.insert(f, t);
                }
            }
        }
    }

    // Where a file was replaced by a version of the same track, the track stays with its path
    // and does not follow a copy elsewhere, unless both are accounted for by other pairs.
    let track_at: HashMap<&str, usize> = tracks
        .iter()
        .enumerate()
        .filter(|(_, t)| t.in_place)
        .map(|(i, t)| (t.rel_path, i))
        .collect();
    let file_at: HashMap<&str, usize> = files
        .iter()
        .enumerate()
        .filter(|(_, f)| f.in_place)
        .map(|(i, f)| (f.rel_path, i))
        .collect();
    loop {
        let open: Vec<(usize, usize)> = file_of
            .iter()
            .map(|(t, f)| (*t, *f))
            .filter(|(t, f)| {
                let (track, file) = (&tracks[*t], &files[*f]);
                let takes_path_of = track_at.get(file.rel_path).filter(|_| file.in_place);
                let leaves_behind = file_at.get(track.rel_path).filter(|_| track.in_place);
                takes_path_of.is_some_and(|o| {
                    !file_of.contains_key(o) && file.is_version_of(&tracks[*o])
                }) || leaves_behind.is_some_and(|o| {
                    !track_of.contains_key(o) && files[*o].is_version_of(track)
                })
            })
            .collect();
        if open.is_empty() {
            break;
        }
        for (t, f) in open {
            file_of.remove(&t);
            track_of.remove(&f);
        }
    }
    file_of.into_iter().collect()
}

/// Second look at files the walk did not return, to be sure that they are gone.
struct GoneCheck<'a> {
    root: &'a Path,
    unreadable: HashSet<&'a str>,
    /// File names per folder. `None` when the folder exists but cannot be listed.
    folders: HashMap<PathBuf, Option<HashSet<OsString>>>,
}

impl GoneCheck<'_> {
    fn is_gone(&mut self, rel_path: &str) -> bool {
        let rel = Path::new(rel_path);
        if is_ignored_path(rel) {
            return true;
        }
        if rel
            .ancestors()
            .any(|p| p.to_str().is_some_and(|p| self.unreadable.contains(p)))
        {
            return false;
        }
        let abs = self.root.join(rel);
        let (Some(folder), Some(name)) = (abs.parent(), abs.file_name()) else {
            return false;
        };
        let names = self.folders.entry(folder.to_path_buf()).or_insert_with(|| {
            let listed: std::io::Result<HashSet<OsString>> = fs::read_dir(folder)
                .and_then(|entries| entries.map(|e| e.map(|e| e.file_name())).collect());
            match listed {
                Ok(names) => Some(names),
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => Some(HashSet::new()),
                Err(_) => None,
            }
        });
        match names {
            None => false,
            Some(names) if !names.contains(name) => true,
            // Still there but not listed as audio: a video, or a file that came back just now.
            Some(_) => matches!(read_track_metadata(&abs), Err(MetadataError::ContainsVideo)),
        }
    }
}

/// Identity of the root folder, to notice a drive that is mounted or unmounted in between.
#[cfg(unix)]
pub(crate) fn root_identity(root: &Path) -> Option<(u64, u64)> {
    use std::os::unix::fs::MetadataExt;
    let meta = fs::metadata(root).ok().filter(|m| m.is_dir())?;
    Some((meta.dev(), meta.ino()))
}

#[cfg(not(unix))]
pub(crate) fn root_identity(root: &Path) -> Option<(u64, u64)> {
    root.is_dir().then_some((0, 0))
}

fn remove_stale_uploads(root: &Path) {
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    for entry in entries.flatten() {
        if entry.file_name().to_string_lossy().starts_with(UPLOAD_STAGING_PREFIX)
            && is_older_than(&entry.path(), Duration::from_secs(86_400))
        {
            let _ = fs::remove_dir_all(entry.path());
        }
    }
}

/// Brings the database in line with the library folder. Fails with [`ScanError::Unavailable`]
/// and changes nothing when the folder is missing, unreadable, or unexpectedly empty.
pub fn scan_library(db: &Database, cache_dir: &Path, library_id: &str) -> anyhow::Result<ScanReport> {
    let lock = library_scan_lock(library_id);
    let _scan_guard = lock.lock().unwrap_or_else(PoisonError::into_inner);

    let root_path_str: Option<String> = db.with_conn(|c| {
        c.query_row(
            "SELECT root_path FROM libraries WHERE id = ?1",
            params![library_id],
            |r| r.get(0),
        )
        .optional()
    })?;
    let root = match root_path_str {
        Some(p) => PathBuf::from(p),
        None => return Err(ScanError::LibraryNotFound.into()),
    };

    let (report, covers_changed) = {
        let covers = cover_lock(cache_dir);
        let _cover_guard = covers.read().unwrap_or_else(PoisonError::into_inner);
        scan_root(db, cache_dir, library_id, &root)?
    };
    if covers_changed {
        prune_unused_covers(db, cache_dir);
    }
    if report.has_changes() {
        wanted::fill(db, library_id);
    }
    Ok(report)
}

fn scan_root(
    db: &Database,
    cache_dir: &Path,
    library_id: &str,
    root: &Path,
) -> anyhow::Result<(ScanReport, bool)> {
    let identity = root_identity(root);
    let scan = scan_audio_files(root).map_err(|err| {
        tracing::debug!("Library folder '{}' cannot be read: {err}", root.display());
        ScanError::Unavailable
    })?;
    let known = load_known_tracks(db, library_id)?;
    let is_available =
        || root_identity(root) == identity && root_is_empty(root).is_ok_and(|e| !e || known.is_empty());
    if !is_available() {
        return Err(ScanError::Unavailable.into());
    }
    remove_stale_uploads(root);
    for copy in scan.edit_copies.iter().filter(|p| is_older_than(p, Duration::from_secs(3600))) {
        let _ = fs::remove_file(copy);
    }

    let mut report = ScanReport {
        library_id: library_id.to_string(),
        unreadable: scan.unreadable.iter().map(|p| root.join(p)).collect(),
        ..Default::default()
    };
    for path in &report.unreadable {
        tracing::warn!("Cannot read '{}', keeping its tracks as they are", path.display());
    }
    report.errors = report.unreadable.len();

    let seen: HashSet<&str> = scan.files.iter().map(|f| f.rel_path.as_str()).collect();
    let by_path: HashMap<&str, &KnownTrack> =
        known.iter().map(|t| (t.rel_path.as_str(), t)).collect();
    let mut gone_check = GoneCheck {
        root,
        unreadable: scan.unreadable.iter().map(String::as_str).collect(),
        folders: HashMap::new(),
    };
    let gone: Vec<&KnownTrack> = known
        .iter()
        .filter(|t| !seen.contains(t.rel_path.as_str()) && gone_check.is_gone(&t.rel_path))
        .collect();
    let just_gone: HashSet<(i64, i64)> =
        gone.iter().filter(|t| t.missing_since.is_none()).map(|t| (t.file_size, t.mtime)).collect();
    // A file at the path of a missing track is not that track's when it was just moved there.
    let is_unchanged = |track: &KnownTrack, file: &ScannedFile| {
        track.is_unchanged(file)
            && (track.missing_since.is_none() || !just_gone.contains(&(track.file_size, track.mtime)))
    };
    let mut replaced: Vec<&KnownTrack> = Vec::new();
    let mut unsettled: HashSet<(i64, i64)> = HashSet::new();
    for file in &scan.files {
        let track = by_path.get(file.rel_path.as_str()).copied();
        if track.is_none_or(|t| !is_unchanged(t, file)) {
            replaced.extend(track);
            unsettled.insert((file.file_size as i64, file.mtime));
        }
    }

    // Files that could be one of these tracks in a new place wait until all candidates are read.
    let gone_sizes: HashSet<i64> = gone.iter().map(|t| t.file_size).collect();
    let displaced: HashSet<(i64, i64)> =
        gone.iter().chain(&replaced).map(|t| (t.file_size, t.mtime)).collect();
    let mut waiting: Vec<(ReadFile, bool)> = Vec::new();

    let cached = cached_covers(cache_dir);
    let mut covers_changed = false;
    let mut writer = ScanWriter {
        db,
        library_id,
        ts: now_unix(),
        batch: Vec::new(),
    };

    for file in &scan.files {
        let track = by_path.get(file.rel_path.as_str()).copied();
        let unchanged = track.filter(|t| is_unchanged(t, file));
        if let Some(track) = unchanged {
            if track.missing_since.is_some() {
                writer.push(TrackWrite::Restore { id: track.id.clone() })?;
                report.restored += 1;
            } else {
                report.skipped += 1;
            }
            // The cache may have been deleted: fetch the cover again.
            if track.cover_hash.as_ref().is_none_or(|h| cached.contains(h)) {
                continue;
            }
        }

        let mut meta = match read_track_metadata(&file.abs_path) {
            Ok(meta) => meta,
            Err(MetadataError::ContainsVideo) => {
                tracing::debug!("Skipping video '{}'", file.abs_path.display());
                continue;
            }
            Err(err) => {
                tracing::warn!("Failed reading metadata for '{}': {err}", file.abs_path.display());
                if unchanged.is_none() {
                    report.errors += 1;
                    if fs::File::open(&file.abs_path).is_err() {
                        report.unreadable.push(file.abs_path.clone());
                    }
                }
                continue;
            }
        };
        let cover_hash = match meta.cover.take().map(|cover| persist_cover(cache_dir, &cover)) {
            None => None,
            Some(Ok(hash)) => hash,
            // Stored without its cover, the song would never get it back.
            Some(Err(err)) if err.kind() == ErrorKind::StorageFull => return Err(err.into()),
            Some(Err(err)) => {
                tracing::warn!("Failed caching cover for '{}': {err}", file.rel_path);
                None
            }
        };
        if unchanged.is_some() {
            continue;
        }

        let read = ReadFile {
            file: file.clone(),
            meta,
            cover_hash,
        };
        let evidence = (file.file_size as i64, file.mtime);
        // Nothing is replaced where the file was missing.
        let in_place = track.is_some_and(|t| t.missing_since.is_none());
        if displaced.contains(&evidence)
            || track.is_some_and(|t| unsettled.contains(&(t.file_size, t.mtime)))
            || (!in_place && gone_sizes.contains(&evidence.0))
        {
            waiting.push((read, in_place));
            continue;
        }
        match track {
            Some(track) => {
                covers_changed |= track.cover_hash != read.cover_hash;
                writer.push(TrackWrite::Update { id: track.id.clone(), read })?;
                report.count_update(track);
            }
            None => {
                writer.push(TrackWrite::Insert(read))?;
                report.added += 1;
            }
        }
    }
    writer.flush()?;

    // Reading may have taken a while. Do not hide anything because the drive went away meanwhile.
    if !is_available() {
        return Err(ScanError::Unavailable.into());
    }

    let mut found: HashSet<&str> = HashSet::new();
    if !waiting.is_empty() {
        let tracks: Vec<(&KnownTrack, bool)> = gone
            .iter()
            .map(|t| (*t, false))
            .chain(replaced.iter().map(|t| (*t, true)))
            .collect();
        let track_candidates: Vec<_> =
            tracks.iter().map(|(t, in_place)| MoveCandidate::from_track(t, *in_place)).collect();
        let file_candidates: Vec<_> =
            waiting.iter().map(|(r, in_place)| MoveCandidate::from_file(r, *in_place)).collect();
        let track_of: HashMap<usize, usize> = match_moves(&track_candidates, &file_candidates)
            .into_iter()
            .map(|(t, f)| (f, t))
            .collect();

        for t in track_of.values() {
            found.insert(tracks[*t].0.id.as_str());
        }
        let mut swaps = Vec::new();
        let mut evicted = Vec::new();
        let mut merged = Vec::new();
        let mut others = Vec::new();
        for (i, (read, _)) in waiting.into_iter().enumerate() {
            let own = by_path.get(read.file.rel_path.as_str()).copied();
            let Some((track, leaves_file)) = track_of.get(&i).map(|t| tracks[*t]) else {
                // The path may have lost its track to another file.
                match own.filter(|t| !found.contains(t.id.as_str())) {
                    Some(track) => {
                        covers_changed |= track.cover_hash != read.cover_hash;
                        report.count_update(track);
                        others.push(TrackWrite::Update { id: track.id.clone(), read });
                    }
                    None => {
                        report.added += 1;
                        others.push(TrackWrite::Insert(read));
                    }
                }
                continue;
            };
            covers_changed |= track.cover_hash != read.cover_hash;
            if track.rel_path == read.file.rel_path {
                report.count_update(track);
                others.push(TrackWrite::Update { id: track.id.clone(), read });
                continue;
            }
            report.moved += 1;
            if let Some(own) = own.filter(|t| !found.contains(t.id.as_str())) {
                let is_same_song = MoveCandidate::from_file(&read, false)
                    .is_version_of(&MoveCandidate::from_track(own, false));
                if own.missing_since.is_none() {
                    report.removed += 1;
                    evicted.push(own);
                } else if is_same_song {
                    merged.push((own, track));
                } else {
                    evicted.push(own);
                }
            }
            if leaves_file || own.is_some() {
                swaps.push((track, read));
            } else {
                others.push(TrackWrite::Move { id: track.id.clone(), read });
            }
        }
        // Swaps free the paths that some of the other writes need.
        if !swaps.is_empty() {
            writer.swap(&swaps, &evicted, &merged)?;
        }
        for write in others {
            writer.push(write)?;
        }
        writer.flush()?;
    }

    // Moved by copy and delete: the copy got its own row before the original disappeared.
    let vanished: Vec<&KnownTrack> = gone
        .iter()
        .copied()
        .filter(|t| t.missing_since.is_none() && !found.contains(t.id.as_str()))
        .collect();
    if !vanished.is_empty() {
        let vanished_sizes: HashSet<i64> = vanished.iter().map(|t| t.file_size).collect();
        let copies: Vec<&KnownTrack> = scan
            .files
            .iter()
            .filter_map(|f| by_path.get(f.rel_path.as_str()).copied().filter(|t| t.is_unchanged(f)))
            .filter(|t| {
                vanished_sizes.contains(&t.file_size)
                    && t.missing_since.is_none()
                    && t.created_at >= writer.ts - FRESH_COPY_SECS
            })
            .collect();
        let track_candidates: Vec<_> =
            vanished.iter().map(|t| MoveCandidate::from_track(t, false)).collect();
        let copy_candidates: Vec<_> =
            copies.iter().map(|t| MoveCandidate::from_track(t, false)).collect();
        for (t, c) in match_moves(&track_candidates, &copy_candidates) {
            if vanished[t].created_at <= copies[c].created_at
                && writer.merge_fresh_copy(vanished[t], copies[c])?
            {
                found.insert(vanished[t].id.as_str());
                report.moved += 1;
                report.skipped = report.skipped.saturating_sub(1);
            }
        }
    }

    for track in vanished.iter().filter(|t| !found.contains(t.id.as_str())) {
        writer.push(TrackWrite::Hide { id: track.id.clone() })?;
        report.removed += 1;
    }
    writer.flush()?;

    Ok((report, covers_changed))
}

impl ScanReport {
    fn count_update(&mut self, track: &KnownTrack) {
        if track.missing_since.is_some() {
            self.restored += 1;
        } else {
            self.updated += 1;
        }
    }

    pub fn has_changes(&self) -> bool {
        self.added + self.updated + self.removed + self.moved + self.restored > 0
    }
}

/// Writes a cache file under a temporary name first, so readers never see half of it.
fn write_atomic(path: &Path, data: &[u8]) -> std::io::Result<()> {
    let tmp = path.with_file_name(format!(".{}.tmp", Uuid::now_v7()));
    let res = fs::write(&tmp, data).and_then(|()| fs::rename(&tmp, path));
    if res.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    res
}

fn is_complete(path: &Path) -> bool {
    fs::metadata(path).is_ok_and(|m| m.len() > 0)
}

/// Stores an embedded cover in the cache and returns its hash, or `None` when it is too large to
/// count as one. Hold [`cover_lock`] until the hash is in the database.
pub(crate) fn persist_cover(cache_dir: &Path, cover: &CoverArt) -> std::io::Result<Option<String>> {
    if cover_is_too_large(&cover.data) {
        return Ok(None);
    }
    let covers_dir = cache_dir.join("covers");
    let orig_path = covers_dir.join(format!("{}.orig", cover.hash));
    if !is_complete(&orig_path) {
        fs::create_dir_all(&covers_dir)?;
        write_atomic(&orig_path, &cover.data)?;
    }
    Ok(Some(cover.hash.clone()))
}

/// Hashes of all covers whose original is in the cache.
fn cached_covers(cache_dir: &Path) -> HashSet<String> {
    let Ok(entries) = fs::read_dir(cache_dir.join("covers")) else {
        return HashSet::new();
    };
    entries
        .flatten()
        .filter(|e| e.metadata().is_ok_and(|m| m.len() > 0))
        .filter_map(|e| {
            let name = e.file_name().into_string().ok()?;
            name.strip_suffix(".orig").map(str::to_string)
        })
        .collect()
}

/// Removes cached original and thumbnail files for `cover_hash` when no track still references it.
pub fn cleanup_orphaned_cover(db: &Database, cache_dir: &Path, cover_hash: &str) {
    remove_unused_covers(db, cache_dir, Some(cover_hash));
}

/// Removes all cached covers that no track references, and temporary files left by a crash.
pub fn prune_unused_covers(db: &Database, cache_dir: &Path) {
    remove_unused_covers(db, cache_dir, None);
}

fn remove_unused_covers(db: &Database, cache_dir: &Path, only: Option<&str>) {
    let lock = cover_lock(cache_dir);
    // A scan is storing covers right now. The next cleanup takes care of what is left.
    let Ok(_guard) = lock.try_write() else {
        return;
    };
    let used: HashSet<String> = match db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT DISTINCT cover_hash FROM tracks
             WHERE cover_hash IS NOT NULL AND (?1 IS NULL OR cover_hash = ?1)",
        )?;
        stmt.query_map(params![only], |r| r.get(0))?.collect()
    }) {
        Ok(used) => used,
        Err(err) => {
            tracing::warn!("Cover cleanup failed: {err}");
            return;
        }
    };
    let Ok(entries) = fs::read_dir(cache_dir.join("covers")) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let name = name.to_string_lossy();
        let hash = name.split(['.', '_']).next().unwrap_or_default();
        let unused = if name.ends_with(".tmp") {
            is_older_than(&entry.path(), Duration::from_secs(3600))
        } else {
            (name.ends_with(".orig") || name.ends_with(".jpg"))
                && only.is_none_or(|h| h == hash)
                && !used.contains(hash)
        };
        if unused {
            let _ = fs::remove_file(entry.path());
        }
    }
}

fn is_older_than(path: &Path, age: Duration) -> bool {
    fs::metadata(path)
        .and_then(|m| m.modified())
        .is_ok_and(|t| t.elapsed().is_ok_and(|e| e > age))
}

/// A small file can claim any size, and decoding takes at least three bytes per pixel.
const MAX_COVER_PIXELS: u64 = 40_000_000;
const MAX_COVER_DECODES: usize = 2;
/// Every size is a file in the cache, so others are rounded up to one of these.
const THUMB_SIZES: [u32; 4] = [128, 256, 512, 1024];

static COVER_DECODES: Mutex<usize> = Mutex::new(0);
static COVER_DECODED: Condvar = Condvar::new();

/// Permission to decode one cover, given back on drop. Hold it as long as the picture is in memory.
pub(crate) struct CoverSlot;

impl CoverSlot {
    pub(crate) fn acquire() -> Self {
        let running = COVER_DECODES.lock().unwrap_or_else(PoisonError::into_inner);
        let mut running = COVER_DECODED
            .wait_while(running, |n| *n >= MAX_COVER_DECODES)
            .unwrap_or_else(PoisonError::into_inner);
        *running += 1;
        Self
    }
}

impl Drop for CoverSlot {
    fn drop(&mut self) {
        *COVER_DECODES.lock().unwrap_or_else(PoisonError::into_inner) -= 1;
        COVER_DECODED.notify_one();
    }
}

/// Goes by the header alone. Pictures that cannot be decoded here are not too large.
pub(crate) fn cover_is_too_large(cover: &[u8]) -> bool {
    image::ImageReader::new(std::io::Cursor::new(cover))
        .with_guessed_format()
        .ok()
        .and_then(|reader| reader.into_dimensions().ok())
        .is_some_and(|(width, height)| u64::from(width) * u64::from(height) > MAX_COVER_PIXELS)
}

pub fn thumb_size(wanted: u32) -> u32 {
    let [.., largest] = THUMB_SIZES;
    THUMB_SIZES.into_iter().find(|size| *size >= wanted).unwrap_or(largest)
}

/// Loads or generates a center-cropped square JPEG thumbnail (or original bytes) for a cover hash.
pub fn load_cover_bytes(
    cache_dir: &Path,
    cover_hash: &str,
    size: Option<u32>,
) -> anyhow::Result<Option<(Vec<u8>, &'static str)>> {
    let covers_dir = cache_dir.join("covers");
    let orig_path = covers_dir.join(format!("{cover_hash}.orig"));
    if !is_complete(&orig_path) {
        return Ok(None);
    }

    let Some(target) = size else {
        let bytes = fs::read(&orig_path)?;
        if cover_is_too_large(&bytes) {
            return Ok(None);
        }
        let mime = sniff_image_mime(&bytes);
        return Ok(Some((bytes, mime)));
    };

    let size = thumb_size(target);
    let thumb_path = covers_dir.join(format!("{cover_hash}_{size}.jpg"));
    if is_complete(&thumb_path) {
        return Ok(Some((fs::read(&thumb_path)?, "image/jpeg")));
    }

    let _slot = CoverSlot::acquire();
    // Another request may have made it while this one waited.
    if is_complete(&thumb_path) {
        return Ok(Some((fs::read(&thumb_path)?, "image/jpeg")));
    }
    let raw = fs::read(&orig_path)?;
    if cover_is_too_large(&raw) {
        return Ok(None);
    }
    let img = match image::load_from_memory(&raw) {
        Ok(img) => img,
        Err(_) => {
            let mime = sniff_image_mime(&raw);
            return Ok(Some((raw, mime)));
        }
    };
    let side = img.width().min(img.height());
    let x = (img.width() - side) / 2;
    let y = (img.height() - side) / 2;
    let cropped = img.crop_imm(x, y, side, side);
    let resized = cropped.resize_exact(size, size, FilterType::Triangle);

    let mut out = Vec::new();
    let mut cursor = std::io::Cursor::new(&mut out);
    resized.to_rgb8().write_to(&mut cursor, image::ImageFormat::Jpeg)?;
    let _ = write_atomic(&thumb_path, &out);

    Ok(Some((out, "image/jpeg")))
}

fn sniff_image_mime(bytes: &[u8]) -> &'static str {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        "image/png"
    } else if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        "image/webp"
    } else {
        "image/jpeg"
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::test_state;
    use onritsu_core::{TagUpdate, write_track_tags};
    use tempfile::{TempDir, tempdir};

    struct Fixture {
        _data: TempDir,
        db: Database,
        cache: PathBuf,
        root: TempDir,
        lib: String,
    }

    impl Fixture {
        fn new() -> Self {
            let (data, state) = test_state();
            let root = tempdir().unwrap();
            let lib = create_library(&state.db, "Music", root.path(), None, true).unwrap().id;
            Self {
                _data: data,
                cache: state.config.cache_dir(),
                db: state.db,
                root,
                lib,
            }
        }

        fn path(&self, rel: &str) -> PathBuf {
            self.root.path().join(rel)
        }

        fn scan(&self) -> ScanReport {
            scan_library(&self.db, &self.cache, &self.lib).unwrap()
        }

        fn scan_error(&self) -> ScanError {
            scan_library(&self.db, &self.cache, &self.lib)
                .unwrap_err()
                .downcast::<ScanError>()
                .unwrap()
        }

        /// Visible tracks as (path, id), sorted by path.
        fn visible(&self) -> Vec<(String, String)> {
            self.query("SELECT rel_path, id FROM tracks WHERE missing_since IS NULL ORDER BY rel_path")
        }

        fn id_of(&self, rel: &str) -> String {
            self.visible().into_iter().find(|(p, _)| p == rel).expect(rel).1
        }

        fn query(&self, sql: &str) -> Vec<(String, String)> {
            self.db
                .with_conn(|c| {
                    let mut stmt = c.prepare(sql)?;
                    stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?.collect()
                })
                .unwrap()
        }

        fn count(&self, table: &str) -> i64 {
            self.db
                .with_conn(|c| c.query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |r| r.get(0)))
                .unwrap()
        }

        /// Puts every track into a playlist, the favorites and the play history.
        fn refer_to_all_tracks(&self) {
            self.db
                .with_conn(|c| {
                    c.execute_batch(
                        "INSERT INTO users VALUES ('u', 'adam', 'x', 'owner', 0, NULL);
                         INSERT INTO playlists VALUES ('p', 'u', 'Mix', 0, NULL, 0, 0, 0);
                         INSERT INTO playlist_tracks SELECT 'p', id, rowid, 0 FROM tracks;
                         INSERT INTO favorites SELECT 'u', id, 0 FROM tracks;
                         INSERT INTO play_events (id, user_id, track_id, started_at, listened_ms, duration_ms)
                         SELECT 'play-' || id, 'u', id, 0, 1, 1 FROM tracks;",
                    )
                })
                .unwrap();
        }

        fn references(&self) -> [i64; 3] {
            [self.count("playlist_tracks"), self.count("favorites"), self.count("play_events")]
        }
    }

    fn wav(samples: u32) -> Vec<u8> {
        let data_size = samples * 2;
        let mut buf = Vec::new();
        buf.extend_from_slice(b"RIFF");
        buf.extend_from_slice(&(36 + data_size).to_le_bytes());
        buf.extend_from_slice(b"WAVEfmt ");
        buf.extend_from_slice(&16u32.to_le_bytes());
        buf.extend_from_slice(&1u16.to_le_bytes());
        buf.extend_from_slice(&1u16.to_le_bytes());
        buf.extend_from_slice(&8000u32.to_le_bytes());
        buf.extend_from_slice(&16000u32.to_le_bytes());
        buf.extend_from_slice(&2u16.to_le_bytes());
        buf.extend_from_slice(&16u16.to_le_bytes());
        buf.extend_from_slice(b"data");
        buf.extend_from_slice(&data_size.to_le_bytes());
        buf.resize(44 + data_size as usize, 0);
        buf
    }

    fn set_mtime(path: &Path, secs: u64) {
        fs::File::options()
            .append(true)
            .open(path)
            .unwrap()
            .set_modified(UNIX_EPOCH + Duration::from_secs(secs))
            .unwrap();
    }

    fn add_untagged(path: &Path, samples: u32, mtime: u64) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, wav(samples)).unwrap();
        set_mtime(path, mtime);
    }

    fn add_song(path: &Path, title: &str, samples: u32, mtime: u64) {
        add_untagged(path, samples, mtime);
        let tags = TagUpdate {
            title: Some(title.into()),
            artist: Some("Artist".into()),
            album: Some("Album".into()),
            ..Default::default()
        };
        write_track_tags(path, &tags).unwrap();
        set_mtime(path, mtime);
    }

    fn png(shade: u8) -> Vec<u8> {
        let mut out = Vec::new();
        image::DynamicImage::ImageRgb8(image::RgbImage::from_pixel(80, 80, image::Rgb([shade, 0, 0])))
            .write_to(&mut std::io::Cursor::new(&mut out), image::ImageFormat::Png)
            .unwrap();
        out
    }

    fn set_cover(path: &Path, shade: u8) {
        let update = TagUpdate {
            cover: Some((png(shade), "image/png".into())),
            ..Default::default()
        };
        write_track_tags(path, &update).unwrap();
    }

    #[test]
    fn missing_or_empty_root_changes_nothing() {
        let f = Fixture::new();
        for i in 0..5 {
            add_song(&f.path(&format!("{i}.wav")), &format!("Song {i}"), 800 + i, 1000);
        }
        assert_eq!(f.scan().added, 5);
        f.refer_to_all_tracks();
        let before = f.visible();
        let away = tempdir().unwrap();
        let elsewhere = away.path().join("music");

        // The drive is gone, the folder with it.
        fs::rename(f.root.path(), &elsewhere).unwrap();
        assert_eq!(f.scan_error(), ScanError::Unavailable);
        assert!(!library_available(&f.db, &f.lib, f.root.path()));

        // Only the empty mount point is left.
        fs::create_dir(f.root.path()).unwrap();
        fs::create_dir(f.path("lost+found")).unwrap();
        assert_eq!(f.scan_error(), ScanError::Unavailable);
        assert!(!library_available(&f.db, &f.lib, f.root.path()));
        fs::remove_dir_all(f.root.path()).unwrap();

        assert_eq!(f.visible(), before);
        fs::rename(&elsewhere, f.root.path()).unwrap();
        let report = f.scan();
        assert_eq!((report.skipped, report.has_changes()), (5, false));
        assert_eq!(f.visible(), before);
        assert_eq!(f.references(), [5, 5, 5]);
    }

    #[test]
    fn a_library_needs_a_folder_that_exists() {
        let f = Fixture::new();
        let dir = tempdir().unwrap();
        let file = dir.path().join("song.mp3");
        fs::write(&file, b"x").unwrap();
        for path in [dir.path().join("gone"), file.join("in a file"), file] {
            let err = create_library(&f.db, "New", &path, None, true).unwrap_err();
            assert_eq!(err.to_string(), "Folder not found", "{}", path.display());
        }
    }

    #[test]
    fn empty_root_of_an_empty_library_is_fine() {
        let f = Fixture::new();
        assert!(library_available(&f.db, &f.lib, f.root.path()));
        assert!(!f.scan().has_changes());
        assert_eq!(
            scan_library(&f.db, &f.cache, "nope").unwrap_err().downcast::<ScanError>().unwrap(),
            ScanError::LibraryNotFound
        );
    }

    #[cfg(unix)]
    #[test]
    fn unreadable_root_or_subfolder_keeps_its_tracks() {
        use std::os::unix::fs::PermissionsExt;
        let f = Fixture::new();
        add_song(&f.path("Open/a.wav"), "A", 800, 1000);
        add_song(&f.path("Locked/Deep/b.wav"), "B", 900, 1000);
        add_song(&f.path("Open/c.wav"), "C", 1000, 1000);
        f.scan();
        f.refer_to_all_tracks();
        let before = f.visible();
        let lock = |rel: &str, mode| {
            fs::set_permissions(f.path(rel), fs::Permissions::from_mode(mode)).unwrap();
        };

        lock("Locked", 0o000);
        if fs::read_dir(f.path("Locked")).is_ok() {
            return; // root ignores permission bits
        }
        fs::remove_file(f.path("Open/c.wav")).unwrap();
        let report = f.scan();
        assert_eq!((report.removed, report.errors), (1, 1));
        assert_eq!(report.unreadable, [f.path("Locked")]);
        assert!(f.visible().iter().any(|(p, _)| p == "Locked/Deep/b.wav"));

        lock("", 0o000);
        assert_eq!(f.scan_error(), ScanError::Unavailable);
        lock("", 0o755);
        lock("Locked", 0o755);
        add_song(&f.path("Open/c.wav"), "C", 1000, 1000);
        assert_eq!(f.scan().restored, 1);
        assert_eq!(f.visible(), before);
        assert_eq!(f.references(), [3, 3, 3]);
    }

    #[test]
    fn vanished_file_is_hidden_and_comes_back_with_the_same_id() {
        let f = Fixture::new();
        add_song(&f.path("a.wav"), "A", 800, 1000);
        add_song(&f.path("b.wav"), "B", 900, 1000);
        f.scan();
        f.refer_to_all_tracks();
        let id = f.id_of("a.wav");
        let backup = fs::read(f.path("a.wav")).unwrap();

        fs::remove_file(f.path("a.wav")).unwrap();
        assert_eq!(f.scan().removed, 1);
        assert_eq!(f.scan().removed, 0, "reported twice");
        assert_eq!(f.visible().len(), 1);
        assert_eq!(f.references(), [2, 2, 2]);
        assert_eq!(list_libraries(&f.db).unwrap()[0].track_count, 1);

        // Restored from a backup, with another modification time.
        fs::write(f.path("a.wav"), backup).unwrap();
        let report = f.scan();
        assert_eq!((report.restored, report.added, report.updated), (1, 0, 0));
        assert_eq!(f.id_of("a.wav"), id);
        assert_eq!(f.references(), [2, 2, 2]);
    }

    #[test]
    fn a_track_moved_to_the_path_of_a_missing_one_takes_over_its_history() {
        // The missing file was another encoding, the same file, or the same file with another date.
        for (samples, mtime) in [(1200, 1000), (800, 2000), (800, 3000)] {
            let f = Fixture::new();
            add_song(&f.path("Old/01.wav"), "Song", samples, mtime);
            add_song(&f.path("other.wav"), "Other", 900, 1000);
            f.scan();
            f.refer_to_all_tracks();
            add_song(&f.path("New/01.wav"), "Song", 800, 2000);
            f.scan();
            let id = f.id_of("New/01.wav");
            f.db.with_conn(|c| {
                c.execute_batch(&format!(
                    "INSERT INTO playlists VALUES ('q', 'u', 'New', 0, NULL, 1, 0, 0);
                     INSERT INTO playlist_tracks VALUES ('q', '{id}', 0, 0);
                     INSERT INTO favorites VALUES ('u', '{id}', 0);
                     INSERT INTO play_events (id, user_id, track_id, started_at, listened_ms, duration_ms)
                     VALUES ('new', 'u', '{id}', 0, 1, 1);"
                ))
            })
            .unwrap();
            fs::remove_file(f.path("Old/01.wav")).unwrap();
            assert_eq!(f.scan().removed, 1);

            fs::rename(f.path("New/01.wav"), f.path("Old/01.wav")).unwrap();
            let report = f.scan();
            assert_eq!((report.moved, report.removed, report.restored), (1, 0, 0), "{samples} {mtime}");
            assert_eq!(f.id_of("Old/01.wav"), id);
            // One entry in each playlist, one favorite, and the plays of both.
            let of_track = |table: &str| f.query(&format!("SELECT track_id, '' FROM {table} WHERE track_id = '{id}'")).len();
            assert_eq!([of_track("playlist_tracks"), of_track("favorites"), of_track("play_events")], [2, 1, 2]);
            assert_eq!(f.references(), [3, 2, 3]);
            assert_eq!(f.count("tracks"), 2);
            assert!(!f.scan().has_changes());
        }
    }

    #[test]
    fn a_missing_track_stays_itself_when_its_file_returns_or_another_song_takes_the_path() {
        let f = Fixture::new();
        // Two copies of one song, and both folders go away.
        for folder in ["A", "B"] {
            add_song(&f.path(&format!("{folder}/x.wav")), "Song", 800, 1000);
        }
        add_song(&f.path("c.wav"), "C", 900, 1000);
        f.scan();
        f.refer_to_all_tracks();
        let (a, c) = (f.id_of("A/x.wav"), f.id_of("c.wav"));
        let song = fs::read(f.path("A/x.wav")).unwrap();
        fs::remove_file(f.path("A/x.wav")).unwrap();
        fs::remove_file(f.path("B/x.wav")).unwrap();
        assert_eq!(f.scan().removed, 2);
        fs::write(f.path("A/x.wav"), &song).unwrap();
        assert_eq!(f.scan().restored, 1);
        assert_eq!((f.id_of("A/x.wav"), f.references()), (a, [3, 3, 3]));

        fs::rename(f.path("c.wav"), f.path("B/x.wav")).unwrap();
        let report = f.scan();
        assert_eq!((report.moved, report.removed), (1, 0));
        assert_eq!((f.id_of("B/x.wav"), f.references()), (c, [3, 3, 3]));
    }

    #[test]
    fn copies_left_by_a_killed_tag_edit_are_removed() {
        let f = Fixture::new();
        add_song(&f.path("Album/a.wav"), "A", 800, 1000);
        let [old, new, other] =
            [".onritsu-1-2-3.wav", ".onritsu-1-2-4.wav", ".onritsu-notes.wav"].map(|n| f.path("Album").join(n));
        for path in [&old, &new, &other] {
            fs::write(path, b"x").unwrap();
        }
        set_mtime(&old, 1000);
        set_mtime(&other, 1000);
        assert_eq!(f.scan().added, 1);
        assert_eq!((old.exists(), new.exists(), other.exists()), (false, true, true));
    }

    #[test]
    fn missing_tracks_are_kept_however_long_they_are_gone() {
        let f = Fixture::new();
        add_song(&f.path("a.wav"), "A", 800, 1000);
        add_song(&f.path("b.wav"), "B", 900, 1000);
        f.scan();
        f.refer_to_all_tracks();
        let id = f.id_of("a.wav");
        let song = fs::read(f.path("a.wav")).unwrap();
        fs::remove_file(f.path("a.wav")).unwrap();
        f.scan();
        f.db.with_conn(|c| {
            c.execute("UPDATE tracks SET missing_since = 1 WHERE missing_since IS NOT NULL", [])
        })
        .unwrap();

        f.scan();
        assert_eq!((f.count("tracks"), f.visible().len()), (2, 1));
        assert_eq!(f.references(), [2, 2, 2]);

        fs::write(f.path("a.wav"), song).unwrap();
        assert_eq!(f.scan().restored, 1);
        assert_eq!(f.id_of("a.wav"), id);
    }

    #[test]
    fn renamed_and_moved_files_keep_their_ids() {
        let f = Fixture::new();
        add_song(&f.path("a.wav"), "A", 800, 1000);
        add_untagged(&f.path("Rips/untagged.wav"), 900, 2000);
        f.scan();
        f.refer_to_all_tracks();
        f.db.with_conn(|c| c.execute("UPDATE tracks SET lufs = -9, replay_gain_db = -5", []))
            .unwrap();
        let (a, untagged) = (f.id_of("a.wav"), f.id_of("Rips/untagged.wav"));

        fs::create_dir(f.path("New")).unwrap();
        fs::rename(f.path("a.wav"), f.path("New/01 A.wav")).unwrap();
        fs::rename(f.path("Rips/untagged.wav"), f.path("Rips/better name.wav")).unwrap();
        let report = f.scan();
        assert_eq!((report.moved, report.added, report.removed), (2, 0, 0));
        assert_eq!(f.id_of("New/01 A.wav"), a);
        assert_eq!(f.id_of("Rips/better name.wav"), untagged);
        assert_eq!(f.references(), [2, 2, 2]);
        let kept = f.query("SELECT title, CAST(replay_gain_db AS TEXT) FROM tracks ORDER BY title");
        assert_eq!(kept, [("A".into(), "-5.0".into()), ("better name".into(), "-5.0".into())]);
        assert_eq!(f.scan().skipped, 2);
    }

    #[test]
    fn a_move_is_recognised_across_separate_scans() {
        let f = Fixture::new();
        add_song(&f.path("keep.wav"), "Keep", 700, 1000);
        add_song(&f.path("a.wav"), "A", 800, 1000);
        f.scan();
        f.refer_to_all_tracks();
        let id = f.id_of("a.wav");

        // Delete first, create later, without the modification time.
        let bytes = fs::read(f.path("a.wav")).unwrap();
        fs::remove_file(f.path("a.wav")).unwrap();
        assert_eq!(f.scan().removed, 1);
        fs::write(f.path("b.wav"), &bytes).unwrap();
        let report = f.scan();
        assert_eq!((report.moved, report.added), (1, 0));
        assert_eq!(f.id_of("b.wav"), id);

        // Create first, delete later, as a move to another filesystem does.
        fs::write(f.path("c.wav"), &bytes).unwrap();
        assert_eq!(f.scan().added, 1);
        fs::remove_file(f.path("b.wav")).unwrap();
        let report = f.scan();
        assert_eq!((report.moved, report.removed), (1, 0));
        assert_eq!(f.id_of("c.wav"), id);
        assert_eq!(f.count("tracks"), 2);
        assert_eq!(f.references(), [2, 2, 2]);
    }

    #[test]
    fn renamed_folder_keeps_ids_of_identical_copies_apart() {
        let f = Fixture::new();
        for folder in ["Album", "Best Of"] {
            add_song(&f.path(&format!("{folder}/hit.wav")), "Hit", 800, 1000);
        }
        f.scan();
        let (album, best) = (f.id_of("Album/hit.wav"), f.id_of("Best Of/hit.wav"));
        fs::create_dir(f.path("Artist")).unwrap();
        for folder in ["Album", "Best Of"] {
            fs::rename(f.path(folder), f.path("Artist").join(folder)).unwrap();
        }
        assert_eq!(f.scan().moved, 2);
        assert_eq!(f.id_of("Artist/Album/hit.wav"), album);
        assert_eq!(f.id_of("Artist/Best Of/hit.wav"), best);
    }

    #[test]
    fn does_not_guess_between_identical_files_or_unrelated_recordings() {
        let f = Fixture::new();
        add_untagged(&f.path("rec1.wav"), 800, 1000);
        add_song(&f.path("one/x.wav"), "X", 900, 1000);
        f.scan();
        let x = f.id_of("one/x.wav");

        // Same length as rec1, but recorded at another time.
        fs::remove_file(f.path("rec1.wav")).unwrap();
        add_untagged(&f.path("rec2.wav"), 800, 5000);
        // Two equally good places for x.
        let bytes = fs::read(f.path("one/x.wav")).unwrap();
        fs::remove_file(f.path("one/x.wav")).unwrap();
        for name in ["y.wav", "z.wav"] {
            fs::write(f.path(name), &bytes).unwrap();
            set_mtime(&f.path(name), 1000);
        }
        let report = f.scan();
        assert_eq!((report.moved, report.added, report.removed), (0, 3, 2));
        assert!(f.visible().iter().all(|(_, id)| *id != x));
        assert_eq!(f.count("tracks"), 5);
    }

    #[test]
    fn files_that_trade_names_keep_their_ids() {
        let f = Fixture::new();
        for (i, title) in ["One", "Two", "Three"].iter().enumerate() {
            add_song(&f.path(&format!("0{}.wav", i + 1)), title, 800 + i as u32 * 10, 1000 + i as u64);
        }
        f.scan();
        let ids = ["01.wav", "02.wav", "03.wav"].map(|p| f.id_of(p));

        // A new opening track shifts the numbers of all others.
        for i in (1..=3).rev() {
            fs::rename(f.path(&format!("0{i}.wav")), f.path(&format!("0{}.wav", i + 1))).unwrap();
        }
        add_song(&f.path("01.wav"), "Intro", 500, 9000);
        let report = f.scan();
        assert_eq!((report.moved, report.removed), (3, 0));
        assert_eq!(["02.wav", "03.wav", "04.wav"].map(|p| f.id_of(p)), ids);

        // Plain swap.
        fs::rename(f.path("02.wav"), f.path("tmp")).unwrap();
        fs::rename(f.path("03.wav"), f.path("02.wav")).unwrap();
        fs::rename(f.path("tmp"), f.path("03.wav")).unwrap();
        assert_eq!(f.scan().moved, 2);
        assert_eq!(["03.wav", "02.wav", "04.wav"].map(|p| f.id_of(p)), ids);
        assert_eq!(f.scan().skipped, 4);

        // Without the opening track everything moves up again, onto the path of the deleted one.
        let intro = f.id_of("01.wav");
        let intro_bytes = fs::read(f.path("01.wav")).unwrap();
        for i in 2..=4 {
            fs::rename(f.path(&format!("0{i}.wav")), f.path(&format!("0{}.wav", i - 1))).unwrap();
        }
        let report = f.scan();
        assert_eq!((report.moved, report.removed, report.added), (3, 1, 0));
        assert_eq!(["02.wav", "01.wav", "03.wav"].map(|p| f.id_of(p)), ids);
        assert!(!f.scan().has_changes());

        // The deleted one is only hidden, and recognised when it turns up elsewhere.
        fs::write(f.path("bonus.wav"), intro_bytes).unwrap();
        assert_eq!(f.scan().moved, 1);
        assert_eq!(f.id_of("bonus.wav"), intro);
        assert_eq!(f.count("tracks"), 4);
    }

    #[test]
    fn a_track_does_not_follow_a_backup_copy_when_its_file_is_edited() {
        let f = Fixture::new();
        add_song(&f.path("song.wav"), "Song", 800, 1000);
        f.scan();
        let id = f.id_of("song.wav");
        fs::copy(f.path("song.wav"), f.path("backup.wav")).unwrap();
        set_mtime(&f.path("backup.wav"), 1000);
        add_song(&f.path("song.wav"), "Song, retagged", 800, 3000);
        let report = f.scan();
        assert_eq!((report.updated, report.added, report.moved), (1, 1, 0));
        assert_eq!(f.id_of("song.wav"), id);
    }

    #[test]
    fn replacing_a_file_with_a_better_version_keeps_the_id_of_the_path() {
        let f = Fixture::new();
        add_song(&f.path("song.wav"), "Song", 800, 1000);
        f.scan();
        let id = f.id_of("song.wav");
        add_song(&f.path("song (1).wav"), "Song", 1600, 2000);
        f.scan();
        fs::rename(f.path("song (1).wav"), f.path("song.wav")).unwrap();
        let report = f.scan();
        assert_eq!((report.updated, report.removed, report.moved), (1, 1, 0));
        assert_eq!(f.visible(), [("song.wav".to_string(), id)]);
    }

    #[test]
    fn hides_tracks_indexed_from_trash_folders_by_older_versions() {
        let f = Fixture::new();
        add_song(&f.path("a.wav"), "A", 800, 1000);
        add_song(&f.path(".stversions/a.wav"), "A", 801, 900);
        f.scan();
        assert_eq!(f.visible().len(), 1);
        f.db.with_conn(|c| {
            c.execute(
                "INSERT INTO tracks (id, library_id, rel_path, file_size, mtime, format, duration_ms,
                                     title, artist, created_at, updated_at)
                 VALUES ('old', ?1, '.stversions/a.wav', 1, 1, 'wav', 1, 'A', 'Artist', 0, 0)",
                params![f.lib],
            )
        })
        .unwrap();
        assert_eq!(f.scan().removed, 1);
        assert_eq!(f.visible().len(), 1);
    }

    #[test]
    fn large_libraries_are_written_in_batches() {
        let f = Fixture::new();
        for i in 0..(SCAN_BATCH + 25) {
            add_untagged(&f.path(&format!("{}/{i}.wav", i % 7)), 10 + i as u32, 1000);
        }
        assert_eq!(f.scan().added, SCAN_BATCH + 25);
        assert_eq!(f.scan().skipped, SCAN_BATCH + 25);
        for i in 0..7 {
            fs::rename(f.path(&i.to_string()), f.path(&format!("disc {i}"))).unwrap();
        }
        let ids: HashSet<String> = f.visible().into_iter().map(|(_, id)| id).collect();
        assert_eq!(f.scan().moved, SCAN_BATCH + 25);
        assert_eq!(f.visible().into_iter().map(|(_, id)| id).collect::<HashSet<_>>(), ids);
    }

    #[test]
    fn covers_are_restored_after_cache_loss_and_removed_when_unused() {
        let f = Fixture::new();
        for (name, shade) in [("a.wav", 10), ("b.wav", 20)] {
            add_song(&f.path(name), name, 800 + u32::from(shade), 1000);
            set_cover(&f.path(name), shade);
        }
        f.scan();
        let covers = f.cache.join("covers");
        let hashes = f.query("SELECT cover_hash, id FROM tracks ORDER BY rel_path");
        let names = || {
            let mut names: Vec<String> = fs::read_dir(&covers)
                .unwrap()
                .map(|e| e.unwrap().file_name().into_string().unwrap())
                .collect();
            names.sort();
            names
        };
        let (thumb, mime) = load_cover_bytes(&f.cache, &hashes[0].0, Some(128)).unwrap().unwrap();
        assert_eq!((mime, image::load_from_memory(&thumb).unwrap().width()), ("image/jpeg", 128));
        assert_eq!(names().len(), 3, "originals and one thumbnail, no temporary files");

        fs::remove_dir_all(&covers).unwrap();
        assert!(load_cover_bytes(&f.cache, &hashes[0].0, None).unwrap().is_none());
        assert_eq!(f.scan().skipped, 2);
        assert!(load_cover_bytes(&f.cache, &hashes[0].0, None).unwrap().is_some());

        // A truncated file, as left by a power cut, is not taken for a cover.
        fs::write(covers.join(format!("{}.orig", hashes[1].0)), b"").unwrap();
        f.scan();
        assert!(load_cover_bytes(&f.cache, &hashes[1].0, None).unwrap().is_some());

        set_cover(&f.path("a.wav"), 30);
        set_mtime(&f.path("a.wav"), 7000);
        assert_eq!(f.scan().updated, 1);
        assert!(!names().contains(&format!("{}.orig", hashes[0].0)));
        assert_eq!(names().len(), 2);

        // Covers of hidden tracks are kept, those of a removed library are not.
        fs::remove_file(f.path("a.wav")).unwrap();
        f.scan();
        prune_unused_covers(&f.db, &f.cache);
        assert_eq!(names().len(), 2);
        delete_library(&f.db, &f.lib).unwrap();
        prune_unused_covers(&f.db, &f.cache);
        assert!(names().is_empty());
    }

    #[test]
    fn a_cover_that_is_too_large_is_no_cover() {
        let f = Fixture::new();
        add_song(&f.path("a.wav"), "a", 800, 1000);
        let huge = crate::tests::huge_png_bytes();
        assert!(cover_is_too_large(&huge) && !cover_is_too_large(&png(1)));
        let update = TagUpdate {
            cover: Some((huge.clone(), "image/png".into())),
            ..Default::default()
        };
        write_track_tags(&f.path("a.wav"), &update).unwrap();
        let report = f.scan();
        assert_eq!((report.added, report.errors), (1, 0));
        let covers: i64 =
            f.db.with_conn(|c| c.query_row("SELECT COUNT(cover_hash) FROM tracks", [], |r| r.get(0))).unwrap();
        assert_eq!(covers, 0);
        assert!(!f.cache.join("covers").exists());

        // Stored by an older version.
        fs::create_dir_all(f.cache.join("covers")).unwrap();
        fs::write(f.cache.join("covers/old.orig"), &huge).unwrap();
        for size in [None, Some(128)] {
            assert!(load_cover_bytes(&f.cache, "old", size).unwrap().is_none());
        }
    }

    #[test]
    fn thumbnails_come_in_four_sizes() {
        let cache = tempdir().unwrap();
        let covers = cache.path().join("covers");
        fs::create_dir_all(&covers).unwrap();
        fs::write(covers.join("x.orig"), png(1)).unwrap();
        for (wanted, size) in [(0, 128), (128, 128), (129, 256), (500, 512), (1024, 1024), (u32::MAX, 1024)] {
            assert_eq!(thumb_size(wanted), size);
            let (thumb, _) = load_cover_bytes(cache.path(), "x", Some(wanted)).unwrap().unwrap();
            assert_eq!(image::load_from_memory(&thumb).unwrap().width(), size);
        }
        assert_eq!(fs::read_dir(&covers).unwrap().count(), 1 + THUMB_SIZES.len());
    }

    #[test]
    fn few_covers_are_decoded_at_once() {
        let most = Mutex::new(0);
        std::thread::scope(|s| {
            for _ in 0..8 {
                s.spawn(|| {
                    let _slot = CoverSlot::acquire();
                    let running = *COVER_DECODES.lock().unwrap();
                    let mut most = most.lock().unwrap();
                    *most = running.max(*most);
                    drop(most);
                    std::thread::sleep(Duration::from_millis(20));
                });
            }
        });
        assert!((1..=MAX_COVER_DECODES).contains(&most.into_inner().unwrap()));
    }

    #[test]
    fn overlapping_library_roots_are_rejected() {
        let f = Fixture::new();
        fs::create_dir_all(f.path("Inner/Deep")).unwrap();
        for path in [f.path(""), f.path("Inner"), f.root.path().parent().unwrap().to_path_buf()] {
            assert!(create_library(&f.db, "Other", &path, Some("u"), false).is_err(), "{path:?}");
        }
        // A sibling that merely starts with the same characters is fine.
        let sibling = PathBuf::from(format!("{}-2", f.root.path().display()));
        fs::create_dir(&sibling).unwrap();
        let created = create_library(&f.db, "Sibling", &sibling, None, false);
        fs::remove_dir(&sibling).unwrap();
        assert!(created.is_ok());
    }

    #[test]
    fn removes_abandoned_upload_folders() {
        let f = Fixture::new();
        let old = f.path(&format!("{UPLOAD_STAGING_PREFIX}old"));
        let current = f.path(&format!("{UPLOAD_STAGING_PREFIX}current"));
        for dir in [&old, &current] {
            fs::create_dir(dir).unwrap();
            fs::write(dir.join("0.wav"), wav(10)).unwrap();
        }
        let mut folder = fs::File::options();
        folder.read(true);
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            // FILE_WRITE_ATTRIBUTES, and FILE_FLAG_BACKUP_SEMANTICS to open a folder at all.
            folder.access_mode(0x100).custom_flags(0x0200_0000);
        }
        folder.open(&old).unwrap().set_modified(SystemTime::now() - Duration::from_secs(2 * 86_400)).unwrap();
        assert!(!f.scan().has_changes());
        assert!(!old.exists() && current.exists());
    }
}
