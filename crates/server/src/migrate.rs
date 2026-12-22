use crate::db::Database;
use crate::library::now_unix;
use onritsu_core::compute_even_volume_gain;
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use std::collections::HashMap;
use std::path::Path;
use uuid::Uuid;

#[derive(Debug, Serialize)]
pub struct MigrationReport {
    pub matched_tracks: usize,
    pub unmatched_songs: usize,
    pub playlists_imported: usize,
    pub playlist_tracks_imported: usize,
    pub plays_imported: usize,
    pub loudness_imported: usize,
}

/// Imports playlists, play history, and EBU R128 loudness measurements from a legacy
/// SQLite `music.db` (`songs`, `playlists`, `playlist_songs`, `plays`, `loudness`)
/// into an already-initialized and scanned Onritsu database.
pub fn migrate_legacy_db(
    target_db: &Database,
    legacy_db_path: &Path,
    username: &str,
    library_id: Option<&str>,
) -> anyhow::Result<MigrationReport> {
    if !legacy_db_path.is_file() {
        anyhow::bail!("legacy database not found: {}", legacy_db_path.display());
    }

    let user_id: String = target_db
        .with_conn(|c| {
            c.query_row(
                "SELECT id FROM users WHERE username = ?1",
                params![username],
                |r| r.get(0),
            )
            .optional()
        })?
        .ok_or_else(|| anyhow::anyhow!("user '{username}' not found in Onritsu database"))?;

    // Build rel_path -> onritsu track_id map
    let track_map: HashMap<String, String> = target_db.with_conn(|c| {
        let mut map = HashMap::new();
        let sql = if library_id.is_some() {
            "SELECT id, rel_path FROM tracks WHERE library_id = ?1"
        } else {
            "SELECT id, rel_path FROM tracks"
        };
        let mut stmt = c.prepare(sql)?;
        let mut handle_row = |id: String, rel: String| {
            let norm = rel.replace('\\', "/").to_ascii_lowercase();
            map.insert(norm, id);
        };
        if let Some(lib_id) = library_id {
            let rows = stmt.query_map(params![lib_id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?;
            for r in rows {
                let (id, rel) = r?;
                handle_row(id, rel);
            }
        } else {
            let rows = stmt.query_map([], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?;
            for r in rows {
                let (id, rel) = r?;
                handle_row(id, rel);
            }
        }
        Ok(map)
    })?;

    let legacy = Connection::open(legacy_db_path)?;

    // Map legacy song_id -> onritsu track_id via normalized relative path.
    let mut legacy_to_new: HashMap<String, String> = HashMap::new();
    let mut unmatched_songs = 0usize;
    {
        let mut stmt = legacy.prepare("SELECT id, path FROM songs")?;
        let rows = stmt.query_map([], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?;
        for row in rows {
            let (legacy_id, rel_path) = row?;
            let norm = rel_path.replace('\\', "/").to_ascii_lowercase();
            if let Some(new_id) = track_map.get(&norm) {
                legacy_to_new.insert(legacy_id, new_id.clone());
            } else {
                unmatched_songs += 1;
            }
        }
    }

    let now = now_unix();
    let mut playlists_imported = 0usize;
    let mut playlist_tracks_imported = 0usize;
    let mut plays_imported = 0usize;
    let mut loudness_imported = 0usize;

    // 1. Import custom playlists (skipping legacy synthetic is_main=1 all-songs list).
    {
        let mut pl_stmt = legacy.prepare(
            "SELECT id, name, position FROM playlists WHERE COALESCE(is_main, 0) = 0 ORDER BY position ASC",
        )?;
        let pls: Vec<(i64, String, i64)> = pl_stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
            .collect::<rusqlite::Result<_>>()?;

        let mut ps_stmt = legacy.prepare(
            "SELECT song_id FROM playlist_songs WHERE playlist_id = ?1 ORDER BY position ASC",
        )?;

        for (old_pl_id, name, sort_order) in pls {
            let song_ids: Vec<String> = ps_stmt
                .query_map(params![old_pl_id], |r| r.get(0))?
                .collect::<rusqlite::Result<_>>()?;

            let mapped_tracks: Vec<&String> = song_ids
                .iter()
                .filter_map(|sid| legacy_to_new.get(sid))
                .collect();

            let new_pl_id = Uuid::now_v7().to_string();
            target_db.with_conn(|c| {
                // Reuse existing playlist with same name for idempotency.
                let existing_id: Option<String> = c
                    .query_row(
                        "SELECT id FROM playlists WHERE user_id = ?1 AND name = ?2 LIMIT 1",
                        params![user_id, name],
                        |r| r.get(0),
                    )
                    .optional()?;
                let pl_id = if let Some(eid) = existing_id {
                    eid
                } else {
                    c.execute(
                        "INSERT INTO playlists (id, user_id, name, is_system, sort_order, created_at, updated_at)
                         VALUES (?1, ?2, ?3, 0, ?4, ?5, ?6)",
                        params![new_pl_id, user_id, name, sort_order, now, now],
                    )?;
                    playlists_imported += 1;
                    new_pl_id.clone()
                };

                for (pos, tid) in mapped_tracks.iter().enumerate() {
                    if let Ok(changed) = c.execute(
                        "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at)
                         VALUES (?1, ?2, ?3, ?4)",
                        params![pl_id, tid, pos as i64, now],
                    ) && changed > 0
                    {
                        playlist_tracks_imported += 1;
                    }
                }
                Ok(())
            })?;
        }
    }

    // 2. Import play history idempotently (seconds -> milliseconds).
    {
        struct LegacyPlay {
            id: String,
            song_id: String,
            started: f64,
            listened: f64,
            duration: Option<f64>,
            completed: Option<i64>,
            skipped: Option<i64>,
        }
        let mut p_stmt = legacy.prepare(
            "SELECT id, song_id, started, listened, duration, completed, skipped FROM plays",
        )?;
        let rows = p_stmt.query_map([], |r| {
            Ok(LegacyPlay {
                id: r.get(0)?,
                song_id: r.get(1)?,
                started: r.get(2)?,
                listened: r.get(3)?,
                duration: r.get(4)?,
                completed: r.get(5)?,
                skipped: r.get(6)?,
            })
        })?;

        let mut plays = Vec::new();
        for row in rows {
            plays.push(row?);
        }

        target_db.with_conn(|c| {
            for p in plays {
                let Some(new_tid) = legacy_to_new.get(&p.song_id) else {
                    continue;
                };
                let started_at = p.started.round() as i64;
                let listened_ms = (p.listened * 1000.0).round().max(0.0) as i64;
                let duration_ms = (p.duration.unwrap_or(0.0) * 1000.0).round().max(0.0) as i64;
                let completed = if p.completed.unwrap_or(0) != 0 { 1 } else { 0 };
                let skipped = if p.skipped.unwrap_or(0) != 0 { 1 } else { 0 };
                if let Ok(changed) = c.execute(
                    "INSERT OR IGNORE INTO play_events
                     (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'legacy')",
                    params![
                        p.id,
                        user_id,
                        new_tid,
                        started_at,
                        listened_ms,
                        duration_ms,
                        completed,
                        skipped
                    ],
                ) && changed > 0
                {
                    plays_imported += 1;
                }
            }
            Ok(())
        })?;
    }

    // 3. Import pre-measured EBU R128 loudness if table exists.
    if let Ok(mut l_stmt) = legacy.prepare("SELECT id, lufs, peak FROM loudness") {
        let rows: Vec<(String, f64, f64)> = l_stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
            .flatten()
            .collect();
        target_db.with_conn(|c| {
            for (old_id, lufs, peak) in rows {
                let Some(new_tid) = legacy_to_new.get(&old_id) else {
                    continue;
                };
                let gain = compute_even_volume_gain(lufs, peak);
                if let Ok(changed) = c.execute(
                    "UPDATE tracks SET lufs = ?1, true_peak_db = ?2, replay_gain_db = ?3
                     WHERE id = ?4 AND replay_gain_db IS NULL",
                    params![lufs, peak, gain, new_tid],
                ) && changed > 0
                {
                    loudness_imported += 1;
                }
            }
            Ok(())
        })?;
    }

    Ok(MigrationReport {
        matched_tracks: legacy_to_new.len(),
        unmatched_songs,
        playlists_imported,
        playlist_tracks_imported,
        plays_imported,
        loudness_imported,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::hash_password;
    use crate::library::{create_library, scan_library};
    use tempfile::tempdir;

    #[test]
    fn migrates_legacy_playlists_plays_and_loudness_idempotently() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("music");
        std::fs::create_dir_all(music_dir.join("Artist")).unwrap();

        // Write a tiny valid WAV
        let mut wav = Vec::with_capacity(44 + 320);
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&(36u32 + 320).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&8000u32.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());
        wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&320u32.to_le_bytes());
        wav.resize(44 + 320, 0);
        std::fs::write(music_dir.join("Artist/Song.wav"), &wav).unwrap();

        let target_db = Database::open(&dir.path().join("onritsu.db")).unwrap();
        let hash = hash_password("password123").unwrap();
        target_db
            .with_conn(|c| {
                c.execute(
                    "INSERT INTO users (id, username, password_hash, role, created_at)
                     VALUES ('u1', 'adam', ?1, 'owner', 1700000000)",
                    params![hash],
                )
            })
            .unwrap();
        let lib = create_library(&target_db, "Music", &music_dir, Some("u1"), true).unwrap();
        scan_library(&target_db, &dir.path().join("cache"), &lib.id).unwrap();

        // Create mock legacy music.db matching schema
        let legacy_path = dir.path().join("legacy.db");
        let legacy = Connection::open(&legacy_path).unwrap();
        legacy
            .execute_batch(
                "CREATE TABLE songs (id TEXT PRIMARY KEY, path TEXT UNIQUE);
                 CREATE TABLE playlists (id INTEGER PRIMARY KEY, name TEXT, position INTEGER, is_main INTEGER);
                 CREATE TABLE playlist_songs (playlist_id INTEGER, song_id TEXT, position INTEGER);
                 CREATE TABLE plays (id TEXT PRIMARY KEY, song_id TEXT, started REAL, listened REAL, duration REAL, completed INTEGER, skipped INTEGER);
                 CREATE TABLE loudness (id TEXT PRIMARY KEY, mtime REAL, lufs REAL, peak REAL);
                 INSERT INTO songs VALUES ('old1', 'Artist/Song.wav');
                 INSERT INTO songs VALUES ('old2', 'Missing/Gone.opus');
                 INSERT INTO playlists VALUES (1, 'Main', 0, 1);
                 INSERT INTO playlists VALUES (2, 'Late Night', 1, 0);
                 INSERT INTO playlist_songs VALUES (2, 'old1', 0);
                 INSERT INTO plays VALUES ('p1', 'old1', 1700001000.0, 120.5, 180.0, 1, 0);
                 INSERT INTO loudness VALUES ('old1', 1700000000.0, -10.0, -0.5);",
            )
            .unwrap();
        drop(legacy);

        let rep1 = migrate_legacy_db(&target_db, &legacy_path, "adam", Some(&lib.id)).unwrap();
        assert_eq!(rep1.matched_tracks, 1);
        assert_eq!(rep1.unmatched_songs, 1);
        assert_eq!(rep1.playlists_imported, 1);
        assert_eq!(rep1.playlist_tracks_imported, 1);
        assert_eq!(rep1.plays_imported, 1);
        assert_eq!(rep1.loudness_imported, 1);

        // Second run must be completely idempotent (0 duplicates)
        let rep2 = migrate_legacy_db(&target_db, &legacy_path, "adam", Some(&lib.id)).unwrap();
        assert_eq!(rep2.playlists_imported, 0);
        assert_eq!(rep2.playlist_tracks_imported, 0);
        assert_eq!(rep2.plays_imported, 0);
        assert_eq!(rep2.loudness_imported, 0);
    }
}
