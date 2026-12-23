use crate::db::Database;
use crate::library::now_unix;
use crate::routes::playlists::{insert_playlist, weave_entries, write_playlist_entries};
use crate::routes::stats::clamp_play;
use onritsu_core::compute_even_volume_gain;
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use unicode_normalization::UnicodeNormalization;

#[derive(Debug, Serialize)]
pub struct MigrationReport {
    pub matched_tracks: usize,
    pub unmatched_songs: usize,
    pub playlists_imported: usize,
    pub playlist_tracks_imported: usize,
    pub plays_imported: usize,
    pub loudness_imported: usize,
}

struct LegacyPlaylist {
    id: i64,
    name: String,
    song_ids: Vec<String>,
}

struct LegacyPlay {
    id: String,
    song_id: String,
    started: f64,
    listened: f64,
    duration: Option<f64>,
    completed: bool,
    skipped: bool,
}

/// Everything the import needs from the old database, read before anything is written.
struct LegacyData {
    /// `(song id, relative path)`
    songs: Vec<(String, String)>,
    playlists: Vec<LegacyPlaylist>,
    plays: Vec<LegacyPlay>,
    /// `(song id, LUFS, true peak)`
    loudness: Vec<(String, f64, f64)>,
}

fn read_legacy(path: &Path) -> anyhow::Result<LegacyData> {
    let legacy = Connection::open(path)?;
    let songs = legacy
        .prepare("SELECT id, path FROM songs")?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<rusqlite::Result<_>>()?;

    // Custom playlists only: the legacy is_main=1 list is a synthetic list of all songs.
    let mut playlists: Vec<LegacyPlaylist> = legacy
        .prepare("SELECT id, name FROM playlists WHERE COALESCE(is_main, 0) = 0 ORDER BY position ASC")?
        .query_map([], |r| {
            Ok(LegacyPlaylist {
                id: r.get(0)?,
                name: r.get(1)?,
                song_ids: Vec::new(),
            })
        })?
        .collect::<rusqlite::Result<_>>()?;
    let mut ps_stmt =
        legacy.prepare("SELECT song_id FROM playlist_songs WHERE playlist_id = ?1 ORDER BY position ASC")?;
    for playlist in &mut playlists {
        playlist.song_ids = ps_stmt
            .query_map(params![playlist.id], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
    }

    let plays = legacy
        .prepare("SELECT id, song_id, started, listened, duration, completed, skipped FROM plays")?
        .query_map([], |r| {
            Ok(LegacyPlay {
                id: r.get(0)?,
                song_id: r.get(1)?,
                started: r.get(2)?,
                listened: r.get(3)?,
                duration: r.get(4)?,
                completed: r.get::<_, Option<i64>>(5)?.unwrap_or(0) != 0,
                skipped: r.get::<_, Option<i64>>(6)?.unwrap_or(0) != 0,
            })
        })?
        .collect::<rusqlite::Result<_>>()?;

    // Pre-measured EBU R128 loudness, if the table exists.
    let loudness = match legacy.prepare("SELECT id, lufs, peak FROM loudness") {
        Ok(mut stmt) => stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
            .flatten()
            .collect(),
        Err(_) => Vec::new(),
    };

    Ok(LegacyData {
        songs,
        playlists,
        plays,
        loudness,
    })
}

fn normalize_path(raw: &str) -> String {
    raw.replace('\\', "/").nfc().collect()
}

/// Track ids by relative path, in `library_id` or in every library the user may read.
struct TrackPaths {
    exact: HashMap<String, String>,
    /// By lower case path. `None` when several files differ only in case.
    folded: HashMap<String, Option<String>>,
}

impl TrackPaths {
    fn load(c: &Connection, user_id: &str, library_id: Option<&str>) -> rusqlite::Result<Self> {
        // Later rows win: files that are there over missing ones, then older libraries.
        let mut stmt = c.prepare(
            "SELECT t.rel_path, t.id FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.library_id = ?2
                OR (?2 IS NULL
                    AND (l.is_shared = 1 OR l.owner_user_id = ?1
                         OR EXISTS (SELECT 1 FROM library_members lm
                                    WHERE lm.library_id = l.id AND lm.user_id = ?1)))
             ORDER BY t.missing_since IS NULL ASC, l.created_at DESC",
        )?;
        let exact: HashMap<String, String> = stmt
            .query_map(params![user_id, library_id], |r| {
                Ok((normalize_path(&r.get::<_, String>(0)?), r.get(1)?))
            })?
            .collect::<rusqlite::Result<_>>()?;
        let mut folded = HashMap::new();
        for (path, id) in &exact {
            folded
                .entry(path.to_lowercase())
                .and_modify(|found| *found = None)
                .or_insert_with(|| Some(id.clone()));
        }
        Ok(Self { exact, folded })
    }

    fn find(&self, legacy_path: &str) -> Option<&String> {
        let path = normalize_path(legacy_path);
        self.exact
            .get(&path)
            .or_else(|| self.folded.get(&path.to_lowercase())?.as_ref())
    }
}

/// The same legacy playlist always gets the same id, which is how a second run recognises it.
fn imported_playlist_id(user_id: &str, playlist: &LegacyPlaylist) -> String {
    let mut hasher = Sha256::new();
    hasher.update(format!("legacy-playlist\0{user_id}\0{}\0{}", playlist.id, playlist.name));
    let mut bytes = [0u8; 16];
    bytes.copy_from_slice(&hasher.finalize()[..16]);
    uuid::Builder::from_custom_bytes(bytes).into_uuid().to_string()
}

fn playlist_entries(c: &Connection, playlist_id: &str) -> rusqlite::Result<Vec<String>> {
    c.prepare("SELECT track_id FROM playlist_tracks WHERE playlist_id = ?1 ORDER BY position ASC")?
        .query_map(params![playlist_id], |r| r.get(0))?
        .collect()
}

/// Earlier versions gave imported playlists random ids. One with the same name and the same tracks
/// is taken for such an import. The name alone proves nothing, and neither do the playlists in
/// `imported`, which belong to other legacy playlists.
fn imported_by_earlier_version(
    c: &Connection,
    user_id: &str,
    name: &str,
    tracks: &[String],
    imported: &HashSet<String>,
) -> rusqlite::Result<bool> {
    let same_name: Vec<String> = c
        .prepare("SELECT id FROM playlists WHERE user_id = ?1 AND name = ?2")?
        .query_map(params![user_id, name], |r| r.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    let tracks: HashSet<&String> = tracks.iter().collect();
    for id in same_name.iter().filter(|id| !imported.contains(*id)) {
        let entries = playlist_entries(c, id)?;
        if entries.iter().collect::<HashSet<_>>() == tracks {
            return Ok(true);
        }
    }
    Ok(false)
}

/// Imports playlists, play history, and EBU R128 loudness measurements from a legacy
/// SQLite `music.db` (`songs`, `playlists`, `playlist_songs`, `plays`, `loudness`)
/// into an already-initialized and scanned Onritsu database. Either everything is imported or
/// nothing, and running it again only adds what is new.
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

    let legacy = read_legacy(legacy_db_path)?;
    let now = now_unix();

    let report = target_db.with_tx(|tx| {
        // Map legacy song_id -> onritsu track_id via relative path.
        let paths = TrackPaths::load(tx, &user_id, library_id)?;
        let legacy_to_new: HashMap<&str, &String> = legacy
            .songs
            .iter()
            .filter_map(|(song_id, path)| Some((song_id.as_str(), paths.find(path)?)))
            .collect();
        let mut report = MigrationReport {
            matched_tracks: legacy_to_new.len(),
            unmatched_songs: legacy.songs.len() - legacy_to_new.len(),
            playlists_imported: 0,
            playlist_tracks_imported: 0,
            plays_imported: 0,
            loudness_imported: 0,
        };

        // 1. Playlists.
        let imported: HashSet<String> = legacy
            .playlists
            .iter()
            .map(|playlist| imported_playlist_id(&user_id, playlist))
            .collect();
        for playlist in &legacy.playlists {
            let mut seen = HashSet::new();
            let tracks: Vec<String> = playlist
                .song_ids
                .iter()
                .filter_map(|sid| legacy_to_new.get(sid.as_str()))
                .filter(|tid| seen.insert(**tid))
                .map(|tid| tid.to_string())
                .collect();

            let pl_id = imported_playlist_id(&user_id, playlist);
            let known = tx
                .query_row("SELECT 1 FROM playlists WHERE id = ?1", params![pl_id], |_| Ok(()))
                .optional()?
                .is_some();
            if !known {
                if imported_by_earlier_version(tx, &user_id, &playlist.name, &tracks, &imported)? {
                    continue;
                }
                insert_playlist(tx, &pl_id, &user_id, &playlist.name, now)?;
                report.playlists_imported += 1;
            }
            // Songs the last run could not match yet join at their place in the legacy order.
            let present = playlist_entries(tx, &pl_id)?;
            let merged = weave_entries(&present, &tracks, |_| true);
            write_playlist_entries(tx, &pl_id, &present, &merged, now)?;
            report.playlist_tracks_imported += merged.len() - present.len();
        }

        // 2. Play history (seconds -> milliseconds).
        for play in &legacy.plays {
            let Some(track_id) = legacy_to_new.get(play.song_id.as_str()) else {
                continue;
            };
            let started = play.started.round() as i64;
            let millis = |secs: f64| (secs * 1000.0).round() as i64;
            let (started_at, listened_ms, duration_ms) = clamp_play(
                now,
                started,
                millis(play.listened),
                millis(play.duration.unwrap_or(0.0)),
                0,
            );
            if started_at != started {
                // Without a real date it would show up as a play of today.
                continue;
            }
            report.plays_imported += tx.execute(
                "INSERT OR IGNORE INTO play_events
                 (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'legacy')",
                params![
                    play.id,
                    user_id,
                    track_id,
                    started_at,
                    listened_ms,
                    duration_ms,
                    play.completed,
                    play.skipped
                ],
            )?;
        }

        // 3. Loudness, for tracks that have not been measured here yet.
        for (song_id, lufs, peak) in &legacy.loudness {
            let Some(track_id) = legacy_to_new.get(song_id.as_str()) else {
                continue;
            };
            report.loudness_imported += tx.execute(
                "UPDATE tracks SET lufs = ?1, true_peak_db = ?2, replay_gain_db = ?3, loudness_failed_at = NULL
                 WHERE id = ?4 AND replay_gain_db IS NULL",
                params![lufs, peak, compute_even_volume_gain(*lufs, *peak), track_id],
            )?;
        }
        Ok(report)
    })?;
    Ok(report)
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

        // Create mock legacy music.db with the old schema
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
    struct Fixture {
        dir: tempfile::TempDir,
        db: Database,
    }

    impl Fixture {
        /// User "adam", a shared library "l" with these tracks (ids are the paths), and a legacy
        /// database with these songs (ids are the paths).
        fn new(tracks: &[&str], songs: &[&str]) -> Self {
            let dir = tempdir().unwrap();
            let db = Database::open(&dir.path().join("onritsu.db")).unwrap();
            db.with_conn(|c| {
                c.execute_batch(
                    "INSERT INTO users (id, username, password_hash, role, created_at)
                     VALUES ('u1', 'adam', '', 'owner', 0);
                     INSERT INTO libraries VALUES ('l', 'Music', '/music', NULL, 1, 0);",
                )
            })
            .unwrap();
            let f = Self { dir, db };
            for path in tracks {
                f.add_track(path);
            }
            let legacy = f.legacy();
            legacy
                .execute_batch(
                    "CREATE TABLE songs (id TEXT PRIMARY KEY, path TEXT UNIQUE);
                     CREATE TABLE playlists (id INTEGER PRIMARY KEY, name TEXT, position INTEGER, is_main INTEGER);
                     CREATE TABLE playlist_songs (playlist_id INTEGER, song_id TEXT, position INTEGER);
                     CREATE TABLE plays (id TEXT PRIMARY KEY, song_id TEXT, started REAL, listened REAL,
                                         duration REAL, completed INTEGER, skipped INTEGER);",
                )
                .unwrap();
            for path in songs {
                legacy.execute("INSERT INTO songs VALUES (?1, ?1)", params![path]).unwrap();
            }
            f
        }

        fn add_track(&self, path: &str) {
            self.db
                .with_conn(|c| {
                    c.execute(
                        "INSERT INTO tracks (id, library_id, rel_path, file_size, mtime, format, duration_ms,
                                             title, artist, created_at, updated_at)
                         VALUES (?1, 'l', ?1, 1, 1, 'mp3', 1000, ?1, 'A', 0, 0)",
                        params![path],
                    )
                })
                .unwrap();
        }

        fn legacy(&self) -> Connection {
            Connection::open(self.dir.path().join("legacy.db")).unwrap()
        }

        fn add_legacy_playlist(&self, id: i64, name: &str, songs: &[&str]) {
            let legacy = self.legacy();
            legacy.execute("INSERT INTO playlists VALUES (?1, ?2, ?1, 0)", params![id, name]).unwrap();
            for (pos, song) in songs.iter().enumerate() {
                legacy
                    .execute("INSERT INTO playlist_songs VALUES (?1, ?2, ?3)", params![id, song, pos as i64])
                    .unwrap();
            }
        }

        fn migrate(&self) -> anyhow::Result<MigrationReport> {
            migrate_legacy_db(&self.db, &self.dir.path().join("legacy.db"), "adam", None)
        }

        /// Every playlist as "name: track track", in display order.
        fn playlists(&self) -> Vec<String> {
            self.db
                .with_conn(|c| {
                    let lists: Vec<(String, String)> = c
                        .prepare("SELECT id, name FROM playlists ORDER BY sort_order, created_at")?
                        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                        .collect::<rusqlite::Result<_>>()?;
                    lists
                        .into_iter()
                        .map(|(id, name)| Ok(format!("{name}: {}", playlist_entries(c, &id)?.join(" "))))
                        .collect()
                })
                .unwrap()
        }
    }

    #[test]
    fn playlists_with_the_same_name_stay_apart() {
        let f = Fixture::new(&["a", "b", "c"], &["a", "b", "c"]);
        f.db.with_tx(|tx| {
            insert_playlist(tx, "own", "u1", "Chill", 5)?;
            write_playlist_entries(tx, "own", &[], &["a", "b", "c"].map(String::from), 5)
        })
        .unwrap();
        f.add_legacy_playlist(1, "Chill", &["a", "b"]);
        f.add_legacy_playlist(2, "Chill", &["b"]);

        let report = f.migrate().unwrap();
        assert_eq!(report.playlists_imported, 2);
        assert_eq!(f.playlists(), ["Chill: a b c", "Chill: a b", "Chill: b"]);
        let before = f.playlists();
        let again = f.migrate().unwrap();
        assert_eq!((again.playlists_imported, again.playlist_tracks_imported), (0, 0));
        assert_eq!(f.playlists(), before);
    }

    #[test]
    fn a_later_run_adds_newly_matched_songs_in_place_and_keeps_edits() {
        let f = Fixture::new(&["a", "c", "x"], &["a", "b", "c"]);
        f.add_legacy_playlist(1, "Mix", &["a", "b", "c"]);
        f.migrate().unwrap();
        assert_eq!(f.playlists(), ["Mix: a c"]);

        // The user puts "c" first and adds "x". Then the missing file turns up.
        let id: String = f
            .db
            .with_conn(|c| c.query_row("SELECT id FROM playlists", [], |r| r.get(0)))
            .unwrap();
        let list = |s: &str| s.split(' ').map(String::from).collect::<Vec<_>>();
        f.db.with_tx(|tx| write_playlist_entries(tx, &id, &list("a c"), &list("c a x"), 1)).unwrap();
        f.add_track("b");
        let report = f.migrate().unwrap();
        assert_eq!((report.playlists_imported, report.playlist_tracks_imported), (0, 1));
        assert_eq!(f.playlists(), ["Mix: c a b x"]);
    }

    #[test]
    fn an_import_by_an_earlier_version_is_recognised() {
        let f = Fixture::new(&["a", "b"], &["a", "b"]);
        f.add_legacy_playlist(1, "Mix", &["a", "b"]);
        f.db.with_tx(|tx| {
            insert_playlist(tx, "random-id", "u1", "Mix", 5)?;
            write_playlist_entries(tx, "random-id", &[], &["b".to_string(), "a".to_string()], 5)
        })
        .unwrap();
        assert_eq!(f.migrate().unwrap().playlists_imported, 0);
        assert_eq!(f.playlists(), ["Mix: b a"]);
    }

    #[test]
    fn a_failure_in_the_middle_imports_nothing() {
        let f = Fixture::new(&["a"], &["a"]);
        f.add_legacy_playlist(1, "Mix", &["a"]);
        f.legacy()
            .execute("INSERT INTO plays VALUES ('p', 'a', 1700000000, 10, 100, 1, 0)", [])
            .unwrap();
        f.db.with_conn(|c| {
            c.execute_batch(
                "CREATE TRIGGER broken BEFORE INSERT ON play_events BEGIN SELECT RAISE(ABORT, 'disk'); END;",
            )
        })
        .unwrap();
        assert!(f.migrate().is_err());
        assert_eq!(f.playlists(), Vec::<String>::new());

        f.db.with_conn(|c| c.execute_batch("DROP TRIGGER broken")).unwrap();
        let report = f.migrate().unwrap();
        assert_eq!((report.playlists_imported, report.plays_imported), (1, 1));
    }

    #[test]
    fn paths_match_across_unicode_forms_and_only_unique_case_variants() {
        let nfd: String = "Kůň/Žltý.mp3".nfd().collect();
        let f = Fixture::new(
            &[&nfd, "x/Song.mp3", "x/SONG.mp3", "x/Other.mp3"],
            &["Kůň/Žltý.mp3", "x\\SONG.mp3", "x/song.mp3", "X/other.mp3"],
        );
        f.add_legacy_playlist(1, "Mix", &["Kůň/Žltý.mp3", "x\\SONG.mp3", "x/song.mp3", "X/other.mp3"]);
        let report = f.migrate().unwrap();
        assert_eq!((report.matched_tracks, report.unmatched_songs), (3, 1));
        assert_eq!(f.playlists(), [format!("Mix: {nfd} x/SONG.mp3 x/Other.mp3")]);
    }

    #[test]
    fn impossible_plays_are_left_out_or_clamped() {
        let f = Fixture::new(&["a"], &["a"]);
        f.legacy()
            .execute_batch(
                "INSERT INTO plays VALUES ('zero', 'a', 0, 10, 100, 1, 0);
                 INSERT INTO plays VALUES ('long', 'a', 1700000000, 9e99, 100, 1, NULL);",
            )
            .unwrap();
        assert_eq!(f.migrate().unwrap().plays_imported, 1);
        let listened: i64 = f
            .db
            .with_conn(|c| c.query_row("SELECT listened_ms FROM play_events", [], |r| r.get(0)))
            .unwrap();
        assert_eq!(listened, 200_000);
    }
}
