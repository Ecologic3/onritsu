use crate::db::Database;
use image::imageops::FilterType;
use onritsu_core::{CoverArt, read_track_metadata, scan_audio_files};
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};
use uuid::Uuid;

fn library_scan_lock(library_id: &str) -> Arc<Mutex<()>> {
    static LOCKS: OnceLock<Mutex<HashMap<String, Arc<Mutex<()>>>>> = OnceLock::new();
    let map = LOCKS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut guard = map.lock().expect("scan lock map poisoned");
    guard
        .entry(library_id.to_string())
        .or_insert_with(|| Arc::new(Mutex::new(())))
        .clone()
}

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

#[derive(Debug, Clone, Serialize)]
pub struct ScanReport {
    pub library_id: String,
    pub added: usize,
    pub updated: usize,
    pub removed: usize,
    pub skipped: usize,
    pub errors: usize,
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
                    (SELECT COUNT(*) FROM tracks t WHERE t.library_id = l.id) AS track_count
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
                    (SELECT COUNT(*) FROM tracks t WHERE t.library_id = l.id) AS track_count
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

pub fn create_library(
    db: &Database,
    name: &str,
    root_path: &Path,
    owner_user_id: Option<&str>,
    is_shared: bool,
) -> anyhow::Result<LibraryRecord> {
    let canonical = fs::canonicalize(root_path)
        .map_err(|e| anyhow::anyhow!("library path '{}' is not accessible: {e}", root_path.display()))?;
    if !canonical.is_dir() {
        anyhow::bail!("library path '{}' is not a directory", canonical.display());
    }
    let path_str = canonical.to_string_lossy().to_string();

    let duplicate: Option<String> = db.with_conn(|c| {
        c.query_row(
            "SELECT id FROM libraries WHERE root_path = ?1 AND (is_shared = 1 OR owner_user_id IS ?2) LIMIT 1",
            params![path_str, owner_user_id],
            |r| r.get(0),
        )
        .optional()
    })?;
    if duplicate.is_some() {
        anyhow::bail!("a library for '{}' already exists", canonical.display());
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
    let canonical = fs::canonicalize(music_dir)?;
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

pub fn scan_library(db: &Database, cache_dir: &Path, library_id: &str) -> anyhow::Result<ScanReport> {
    let lock = library_scan_lock(library_id);
    let _scan_guard = lock.lock().expect("library scan mutex poisoned");

    let root_path_str: Option<String> = db.with_conn(|c| {
        c.query_row(
            "SELECT root_path FROM libraries WHERE id = ?1",
            params![library_id],
            |r| r.get(0),
        )
        .optional()
    })?;
    let root_path = match root_path_str {
        Some(p) => PathBuf::from(p),
        None => anyhow::bail!("library not found: {library_id}"),
    };

    let scanned = scan_audio_files(&root_path);

    // Load existing (rel_path -> (id, file_size, mtime)) so unchanged files skip tag I/O.
    let existing: HashMap<String, (String, i64, i64)> = db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT id, rel_path, file_size, mtime FROM tracks WHERE library_id = ?1",
        )?;
        let mut map = HashMap::new();
        let rows = stmt.query_map(params![library_id], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, i64>(3)?,
            ))
        })?;
        for row in rows {
            let (id, rel, size, mtime) = row?;
            map.insert(rel, (id, size, mtime));
        }
        Ok(map)
    })?;

    let covers_dir = cache_dir.join("covers");
    fs::create_dir_all(&covers_dir)?;

    let mut seen_paths = HashSet::with_capacity(scanned.len());
    let mut added = 0usize;
    let mut updated = 0usize;
    let mut skipped = 0usize;
    let mut errors = 0usize;
    let ts = now_unix();

    for file in scanned {
        seen_paths.insert(file.rel_path.clone());
        let file_size = file.file_size as i64;

        if let Some((_, prev_size, prev_mtime)) = existing.get(&file.rel_path)
            && *prev_size == file_size
            && *prev_mtime == file.mtime
        {
            skipped += 1;
            continue;
        }

        let meta = match read_track_metadata(&file.abs_path) {
            Ok(m) => m,
            Err(err) => {
                tracing::warn!("Failed reading metadata for '{}': {err}", file.abs_path.display());
                errors += 1;
                continue;
            }
        };

        let cover_hash = if let Some(ref cover) = meta.cover {
            if let Err(err) = persist_cover(&covers_dir, cover) {
                tracing::warn!("Failed caching cover for '{}': {err}", file.rel_path);
                None
            } else {
                Some(cover.hash.clone())
            }
        } else {
            None
        };

        if let Some((existing_id, _, _)) = existing.get(&file.rel_path) {
            db.with_conn(|c| {
                c.execute(
                    "UPDATE tracks SET
                        file_size = ?1, mtime = ?2, format = ?3, duration_ms = ?4,
                        bitrate_kbps = ?5, sample_rate = ?6, channels = ?7,
                        title = ?8, artist = ?9, album_artist = ?10, album = ?11,
                        track_number = ?12, disc_number = ?13, year = ?14, genre = ?15,
                        cover_hash = ?16, updated_at = ?17,
                        lufs = NULL, true_peak_db = NULL, replay_gain_db = NULL, waveform_blob = NULL
                     WHERE id = ?18",
                    params![
                        file_size,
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
                        existing_id,
                    ],
                )
            })?;
            updated += 1;
        } else {
            let track_id = Uuid::now_v7().to_string();
            db.with_conn(|c| {
                c.execute(
                    "INSERT INTO tracks (
                        id, library_id, rel_path, file_size, mtime, format, duration_ms,
                        bitrate_kbps, sample_rate, channels, title, artist, album_artist, album,
                        track_number, disc_number, year, genre, cover_hash, created_at, updated_at
                    ) VALUES (
                        ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                        ?8, ?9, ?10, ?11, ?12, ?13, ?14,
                        ?15, ?16, ?17, ?18, ?19, ?20, ?21
                    )
                    ON CONFLICT(library_id, rel_path) DO UPDATE SET
                        file_size = excluded.file_size,
                        mtime = excluded.mtime,
                        format = excluded.format,
                        duration_ms = excluded.duration_ms,
                        bitrate_kbps = excluded.bitrate_kbps,
                        sample_rate = excluded.sample_rate,
                        channels = excluded.channels,
                        title = excluded.title,
                        artist = excluded.artist,
                        album_artist = excluded.album_artist,
                        album = excluded.album,
                        track_number = excluded.track_number,
                        disc_number = excluded.disc_number,
                        year = excluded.year,
                        genre = excluded.genre,
                        cover_hash = excluded.cover_hash,
                        updated_at = excluded.updated_at,
                        lufs = NULL,
                        true_peak_db = NULL,
                        replay_gain_db = NULL,
                        waveform_blob = NULL",
                    params![
                        track_id,
                        library_id,
                        file.rel_path,
                        file_size,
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
                        ts,
                    ],
                )
            })?;
            added += 1;
        }
    }

    let mut removed = 0usize;
    for (rel_path, (track_id, _, _)) in existing {
        if !seen_paths.contains(&rel_path) {
            db.with_conn(|c| c.execute("DELETE FROM tracks WHERE id = ?1", params![track_id]))?;
            removed += 1;
        }
    }

    Ok(ScanReport {
        library_id: library_id.to_string(),
        added,
        updated,
        removed,
        skipped,
        errors,
    })
}

fn persist_cover(covers_dir: &Path, cover: &CoverArt) -> anyhow::Result<()> {
    let orig_path = covers_dir.join(format!("{}.orig", cover.hash));
    if !orig_path.exists() {
        fs::write(&orig_path, &cover.data)?;
    }
    Ok(())
}

/// Removes cached original and thumbnail files for `cover_hash` when no track still references it.
pub fn cleanup_orphaned_cover(db: &Database, cache_dir: &Path, cover_hash: &str) {
    let still_used: i64 = db
        .with_conn(|c| {
            c.query_row(
                "SELECT COUNT(*) FROM tracks WHERE cover_hash = ?1",
                params![cover_hash],
                |r| r.get(0),
            )
        })
        .unwrap_or(1);
    if still_used > 0 {
        return;
    }

    let covers_dir = cache_dir.join("covers");
    let orig = covers_dir.join(format!("{cover_hash}.orig"));
    let _ = fs::remove_file(orig);

    let thumb_prefix = format!("{cover_hash}_");
    if let Ok(entries) = fs::read_dir(&covers_dir) {
        for entry in entries.flatten() {
            let name = entry.file_name();
            let name_str = name.to_string_lossy();
            if name_str.starts_with(&thumb_prefix) && name_str.ends_with(".jpg") {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
}

/// Loads or generates a center-cropped square JPEG thumbnail (or original bytes) for a cover hash.
pub fn load_cover_bytes(
    cache_dir: &Path,
    cover_hash: &str,
    size: Option<u32>,
) -> anyhow::Result<Option<(Vec<u8>, &'static str)>> {
    let covers_dir = cache_dir.join("covers");
    let orig_path = covers_dir.join(format!("{cover_hash}.orig"));
    if !orig_path.exists() {
        return Ok(None);
    }

    let Some(target) = size else {
        let bytes = fs::read(&orig_path)?;
        let mime = sniff_image_mime(&bytes);
        return Ok(Some((bytes, mime)));
    };

    let clamped = target.clamp(64, 1024);
    let thumb_path = covers_dir.join(format!("{cover_hash}_{clamped}.jpg"));
    if thumb_path.exists() {
        return Ok(Some((fs::read(&thumb_path)?, "image/jpeg")));
    }

    let raw = fs::read(&orig_path)?;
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
    let resized = cropped.resize_exact(clamped, clamped, FilterType::Triangle);

    let mut out = Vec::new();
    let mut cursor = std::io::Cursor::new(&mut out);
    resized.to_rgb8().write_to(&mut cursor, image::ImageFormat::Jpeg)?;
    let _ = fs::write(&thumb_path, &out);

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
