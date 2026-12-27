use rusqlite::{Connection, OpenFlags, OptionalExtension, Transaction, TransactionBehavior};
use std::path::Path;
use std::sync::{Arc, Mutex, PoisonError};

/// Thread-safe handle to the embedded SQLite database (WAL mode, FK enforced).
/// Kept behind a dedicated repository boundary so Postgres can be added cleanly later.
#[derive(Clone)]
pub struct Database {
    conn: Arc<Mutex<Connection>>,
    /// Only reads, see [`Database::read`].
    reader: Arc<tokio::sync::Mutex<Connection>>,
}

const SCHEMA_V1: &str = r#"
CREATE TABLE IF NOT EXISTS schema_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL UNIQUE COLLATE NOCASE,
    password_hash TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('owner', 'admin', 'member')),
    created_at INTEGER NOT NULL,
    disabled_at INTEGER
);

CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('cookie', 'bearer', 'api_key')),
    label TEXT,
    created_at INTEGER NOT NULL,
    last_used_at INTEGER NOT NULL,
    expires_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_sessions_user ON sessions(user_id);

CREATE TABLE IF NOT EXISTS invites (
    code_hash TEXT PRIMARY KEY,
    created_by TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    role TEXT NOT NULL CHECK (role IN ('admin', 'member')),
    max_uses INTEGER NOT NULL DEFAULT 1,
    uses INTEGER NOT NULL DEFAULT 0,
    expires_at INTEGER,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS libraries (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    root_path TEXT NOT NULL,
    owner_user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
    is_shared INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS library_members (
    library_id TEXT NOT NULL REFERENCES libraries(id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    permission TEXT NOT NULL CHECK (permission IN ('read', 'write')),
    PRIMARY KEY (library_id, user_id)
);

CREATE TABLE IF NOT EXISTS tracks (
    id TEXT PRIMARY KEY,
    library_id TEXT NOT NULL REFERENCES libraries(id) ON DELETE CASCADE,
    rel_path TEXT NOT NULL,
    file_size INTEGER NOT NULL,
    mtime INTEGER NOT NULL,
    format TEXT NOT NULL,
    duration_ms INTEGER NOT NULL,
    bitrate_kbps INTEGER,
    sample_rate INTEGER,
    channels INTEGER,
    title TEXT NOT NULL,
    artist TEXT NOT NULL,
    album_artist TEXT,
    album TEXT,
    track_number INTEGER,
    disc_number INTEGER,
    year INTEGER,
    genre TEXT,
    cover_hash TEXT,
    lufs REAL,
    true_peak_db REAL,
    replay_gain_db REAL,
    waveform_blob BLOB,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE (library_id, rel_path)
);

CREATE INDEX IF NOT EXISTS idx_tracks_library ON tracks(library_id);
CREATE INDEX IF NOT EXISTS idx_tracks_artist ON tracks(artist);
CREATE INDEX IF NOT EXISTS idx_tracks_album ON tracks(album);

CREATE TABLE IF NOT EXISTS playlists (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    is_system INTEGER NOT NULL DEFAULT 0,
    system_kind TEXT,
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_playlists_user ON playlists(user_id);

CREATE TABLE IF NOT EXISTS playlist_tracks (
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    added_at INTEGER NOT NULL,
    PRIMARY KEY (playlist_id, track_id)
);

CREATE TABLE IF NOT EXISTS favorites (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (user_id, track_id)
);

CREATE TABLE IF NOT EXISTS play_events (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    started_at INTEGER NOT NULL,
    listened_ms INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    completed INTEGER NOT NULL DEFAULT 0,
    skipped INTEGER NOT NULL DEFAULT 0,
    source TEXT NOT NULL DEFAULT 'web'
);

CREATE INDEX IF NOT EXISTS idx_play_events_user_started ON play_events(user_id, started_at);
CREATE INDEX IF NOT EXISTS idx_play_events_track ON play_events(track_id);

CREATE TABLE IF NOT EXISTS now_playing (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    track_id TEXT REFERENCES tracks(id) ON DELETE SET NULL,
    position_ms INTEGER NOT NULL DEFAULT 0,
    speed REAL NOT NULL DEFAULT 1.0,
    playing INTEGER NOT NULL DEFAULT 0,
    source TEXT NOT NULL DEFAULT 'web',
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS lyrics_cache (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    source TEXT NOT NULL,
    found INTEGER NOT NULL DEFAULT 0,
    instrumental INTEGER NOT NULL DEFAULT 0,
    synced_json TEXT,
    plain_text TEXT,
    fetched_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS importers (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    base_url TEXT NOT NULL,
    shared_secret TEXT,
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER NOT NULL
);
"#;

const CURRENT_SCHEMA_VERSION: i64 = 6;

const MIGRATION_V2: &str = r#"
CREATE INDEX IF NOT EXISTS idx_tracks_created_at ON tracks(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_tracks_cover_hash ON tracks(cover_hash);
CREATE INDEX IF NOT EXISTS idx_library_members_user ON library_members(user_id);
CREATE INDEX IF NOT EXISTS idx_sessions_expires ON sessions(expires_at);
"#;

/// - `tracks.missing_since`: file is gone from disk; the row (and everything that references it)
///   is kept and hidden until the file returns or is recognised as moved.
/// - `tracks.*_failed_at`: last failed analysis attempt, so failures are retried, not stored as results.
/// - `sessions.scope` / `scope_library_id`: restricts API keys and importer callback tokens.
const MIGRATION_V3: &str = r#"
ALTER TABLE tracks ADD COLUMN missing_since INTEGER;
ALTER TABLE tracks ADD COLUMN loudness_failed_at INTEGER;
ALTER TABLE tracks ADD COLUMN waveform_failed_at INTEGER;
ALTER TABLE sessions ADD COLUMN scope TEXT NOT NULL DEFAULT 'full';
ALTER TABLE sessions ADD COLUMN scope_library_id TEXT REFERENCES libraries(id) ON DELETE CASCADE;
CREATE INDEX IF NOT EXISTS idx_tracks_missing ON tracks(library_id, missing_since);
"#;

/// - `tracks.public_cover_url`: the cover on the public internet, for services that cannot reach
///   this server, such as Discord. Set by importers.
const MIGRATION_V4: &str = r#"
ALTER TABLE tracks ADD COLUMN public_cover_url TEXT;
"#;

/// - `sessions.secret`: the key itself, only for the scope `subsonic`. Apps of the Subsonic API send
///   a hash of it with a salt, which cannot be checked without it.
/// - `play_queues`: what such an app saved to go on with elsewhere.
const MIGRATION_V5: &str = r#"
ALTER TABLE sessions ADD COLUMN secret TEXT;
CREATE TABLE IF NOT EXISTS play_queues (
    user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    track_ids TEXT NOT NULL,
    current_track_id TEXT,
    position_ms INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    changed_by TEXT NOT NULL
);
"#;

/// - `wanted_songs`: songs from another service that are in no library of this user yet. `song_key`
///   is made of artist and title.
/// - `wanted_entries`: their places in playlists, counted together with those in `playlist_tracks`.
/// - `wanted_plays`: their plays, which move to `play_events` once the song is there. `how_it_ended` is
///   0 for unknown, 1 for played to the end and 2 for skipped.
const MIGRATION_V6: &str = r#"
CREATE TABLE IF NOT EXISTS wanted_songs (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    song_key TEXT NOT NULL,
    title TEXT NOT NULL,
    artist TEXT NOT NULL,
    album TEXT,
    favorited_at INTEGER,
    UNIQUE (user_id, song_key)
);
CREATE TABLE IF NOT EXISTS wanted_entries (
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    wanted_id TEXT NOT NULL REFERENCES wanted_songs(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    PRIMARY KEY (playlist_id, wanted_id)
);
CREATE INDEX IF NOT EXISTS idx_wanted_entries_song ON wanted_entries(wanted_id);
CREATE TABLE IF NOT EXISTS wanted_plays (
    id TEXT PRIMARY KEY,
    wanted_id TEXT NOT NULL REFERENCES wanted_songs(id) ON DELETE CASCADE,
    started_at INTEGER NOT NULL,
    listened_ms INTEGER NOT NULL,
    how_it_ended INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_wanted_plays_song ON wanted_plays(wanted_id);
"#;

const MIGRATIONS: &[(i64, &str)] =
    &[(2, MIGRATION_V2), (3, MIGRATION_V3), (4, MIGRATION_V4), (5, MIGRATION_V5), (6, MIGRATION_V6)];

impl Database {
    pub fn open(path: &Path) -> anyhow::Result<Self> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        make_private(path)?;
        let mut conn = Connection::open(path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "busy_timeout", 5000)?;
        run_migrations(&mut conn)?;
        let reader = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX)?;
        reader.pragma_update(None, "busy_timeout", 5000)?;
        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
            reader: Arc::new(tokio::sync::Mutex::new(reader)),
        })
    }

    /// Tells this server from every other one, wherever it is reached.
    pub fn server_id(&self) -> rusqlite::Result<String> {
        self.with_conn(|c| {
            let saved = || c.query_row("SELECT value FROM schema_meta WHERE key = 'server_id'", [], |r| r.get(0)).optional();
            if let Some(id) = saved()? {
                return Ok(id);
            }
            let new = uuid::Uuid::now_v7().simple().to_string();
            c.execute("INSERT INTO schema_meta (key, value) VALUES ('server_id', ?1)", [&new])?;
            Ok(new)
        })
    }

    pub fn schema_version(&self) -> rusqlite::Result<i64> {
        self.with_conn(|c| {
            let v: String = c.query_row(
                "SELECT value FROM schema_meta WHERE key = 'schema_version'",
                [],
                |r| r.get(0),
            )?;
            Ok(v.parse::<i64>().unwrap_or(1))
        })
    }

    pub fn with_conn<T>(&self, f: impl FnOnce(&Connection) -> rusqlite::Result<T>) -> rusqlite::Result<T> {
        let guard = self.conn.lock().unwrap_or_else(PoisonError::into_inner);
        f(&guard)
    }

    /// Runs `f`, which makes a long list, beside everything else: a song starts meanwhile. One list
    /// at a time, or many of them would keep every thread of the server busy.
    pub async fn read<T>(&self, f: impl FnOnce(&Connection) -> rusqlite::Result<T>) -> rusqlite::Result<T> {
        let conn = self.reader.lock().await;
        // All queries of one list see the same state.
        let tx = conn.unchecked_transaction()?;
        f(&tx)
    }

    /// Runs `f` inside a transaction: everything commits, or nothing does.
    pub fn with_tx<T>(
        &self,
        f: impl FnOnce(&Transaction<'_>) -> rusqlite::Result<T>,
    ) -> rusqlite::Result<T> {
        let mut guard = self.conn.lock().unwrap_or_else(PoisonError::into_inner);
        let tx = guard.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let out = f(&tx)?;
        tx.commit()?;
        Ok(out)
    }

    /// Moves the write-ahead log into the database file and truncates it.
    pub fn checkpoint(&self) -> rusqlite::Result<()> {
        self.with_conn(|c| c.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |_| Ok(())))
    }

    pub fn user_count(&self) -> rusqlite::Result<i64> {
        self.with_conn(|c| c.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0)))
    }

    pub fn track_count(&self) -> rusqlite::Result<i64> {
        self.with_conn(|c| c.query_row("SELECT COUNT(*) FROM tracks WHERE missing_since IS NULL", [], |r| r.get(0)))
    }
}

/// Password hashes and importer secrets are nobody else's business. SQLite gives the `-wal` and
/// `-shm` files the mode of the database when it creates them.
#[cfg(unix)]
fn make_private(path: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
    std::fs::File::options().write(true).create(true).truncate(false).mode(0o600).open(path)?;
    for suffix in ["", "-wal", "-shm"] {
        let mut file = path.as_os_str().to_owned();
        file.push(suffix);
        let private = std::fs::Permissions::from_mode(0o600);
        if let Err(err) = std::fs::set_permissions(&file, private)
            && err.kind() != std::io::ErrorKind::NotFound
        {
            tracing::warn!("Could not restrict access to '{}': {err}", Path::new(&file).display());
        }
    }
    Ok(())
}

#[cfg(not(unix))]
fn make_private(_path: &Path) -> std::io::Result<()> {
    Ok(())
}

fn run_migrations(conn: &mut Connection) -> anyhow::Result<()> {
    conn.execute_batch(SCHEMA_V1)?;
    let current: i64 = conn
        .query_row(
            "SELECT value FROM schema_meta WHERE key = 'schema_version'",
            [],
            |r| r.get::<_, String>(0),
        )
        .ok()
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(1);

    if current > CURRENT_SCHEMA_VERSION {
        anyhow::bail!(
            "database schema version {current} is newer than this server supports ({CURRENT_SCHEMA_VERSION})"
        );
    }

    for (version, sql) in MIGRATIONS {
        if *version <= current {
            continue;
        }
        let tx = conn.transaction()?;
        tx.execute_batch(sql)?;
        tx.execute(
            "INSERT OR REPLACE INTO schema_meta (key, value) VALUES ('schema_version', ?1)",
            [version.to_string()],
        )?;
        tx.commit()?;
    }
    Ok(())
}

/// Escapes SQL `LIKE` wildcard characters (`\`, `%`, `_`) for use with `ESCAPE '\'`.
pub fn escape_like(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        match ch {
            '\\' | '%' | '_' => {
                out.push('\\');
                out.push(ch);
            }
            _ => out.push(ch),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn columns(db: &Database, table: &str) -> Vec<String> {
        db.with_conn(|c| {
            let mut stmt = c.prepare(&format!("PRAGMA table_info({table})"))?;
            stmt.query_map([], |r| r.get::<_, String>(1))?.collect()
        })
        .unwrap()
    }

    #[test]
    fn upgrades_v2_database_in_place_and_keeps_rows() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("onritsu.db");
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(SCHEMA_V1).unwrap();
            conn.execute_batch(MIGRATION_V2).unwrap();
            conn.execute_batch(
                "INSERT INTO schema_meta VALUES ('schema_version', '2');
                 INSERT INTO libraries VALUES ('l', 'Music', '/music', NULL, 1, 0);
                 INSERT INTO tracks (id, library_id, rel_path, file_size, mtime, format, duration_ms,
                                     title, artist, created_at, updated_at)
                 VALUES ('t', 'l', 'a.mp3', 1, 1, 'mp3', 1, 'A', 'B', 0, 0);",
            )
            .unwrap();
        }
        for _ in 0..2 {
            let db = Database::open(&path).unwrap();
            assert_eq!(db.schema_version().unwrap(), CURRENT_SCHEMA_VERSION);
            assert_eq!(db.track_count().unwrap(), 1);
            assert!(columns(&db, "tracks").contains(&"missing_since".to_string()));
            assert!(columns(&db, "tracks").contains(&"public_cover_url".to_string()));
            assert!(columns(&db, "sessions").contains(&"scope".to_string()));
            assert!(columns(&db, "sessions").contains(&"secret".to_string()));
            assert!(columns(&db, "wanted_songs").contains(&"song_key".to_string()));
        }
    }

    #[test]
    fn refuses_a_newer_schema() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("onritsu.db");
        Database::open(&path)
            .unwrap()
            .with_conn(|c| c.execute("UPDATE schema_meta SET value = '99' WHERE key = 'schema_version'", []))
            .unwrap();
        assert!(Database::open(&path).is_err());
    }

    #[test]
    fn checkpoint_empties_the_wal() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("onritsu.db");
        let db = Database::open(&path).unwrap();
        let wal = dir.path().join("onritsu.db-wal");
        assert!(std::fs::metadata(&wal).unwrap().len() > 0);
        db.checkpoint().unwrap();
        assert_eq!(std::fs::metadata(&wal).unwrap().len(), 0);
    }

    #[test]
    fn bundled_sqlite_has_the_wal_page_size_fix() {
        // RUSTSEC-2026-0459 is fixed in SQLite 3.54.0.
        assert!(rusqlite::version_number() >= 3_054_000, "{}", rusqlite::version());
    }

    #[test]
    fn with_tx_rolls_back_on_error() {
        let dir = tempdir().unwrap();
        let db = Database::open(&dir.path().join("onritsu.db")).unwrap();
        let res = db.with_tx(|tx| {
            tx.execute("INSERT INTO libraries VALUES ('l', 'Music', '/music', NULL, 1, 0)", [])?;
            tx.execute("INSERT INTO nope VALUES (1)", [])
        });
        assert!(res.is_err());
        let left: i64 = db
            .with_conn(|c| c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get(0)))
            .unwrap();
        assert_eq!(left, 0);
    }

    #[tokio::test]
    async fn a_long_list_holds_up_nothing_else() {
        let dir = tempdir().unwrap();
        let db = Database::open(&dir.path().join("onritsu.db")).unwrap();
        let count = |c: &Connection| c.query_row("SELECT COUNT(*) FROM libraries", [], |r| r.get::<_, i64>(0));
        let add = |id: &str| {
            db.with_conn(|c| c.execute("INSERT INTO libraries VALUES (?1, 'Music', '/music', NULL, 1, 0)", [id])).unwrap()
        };
        add("a");
        let during = db.read(|c| {
            let before = count(c)?;
            // On the same connection this would wait forever.
            add("b");
            Ok((before, count(c)?))
        });
        assert_eq!(during.await.unwrap(), (1, 1));
        assert_eq!(db.read(count).await.unwrap(), 2);
        assert!(db.read(|c| c.execute("DELETE FROM libraries", [])).await.is_err());
    }

    #[cfg(unix)]
    #[test]
    fn only_the_server_can_read_the_database() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempdir().unwrap();
        let path = dir.path().join("onritsu.db");
        let files = ["onritsu.db", "onritsu.db-wal", "onritsu.db-shm"].map(|name| dir.path().join(name));
        let modes = || files.each_ref().map(|f| std::fs::metadata(f).unwrap().permissions().mode() & 0o777);
        let db = Database::open(&path).unwrap();
        assert_eq!(modes(), [0o600; 3]);

        // Made by an older version and still open, so that the other two exist.
        for file in &files {
            std::fs::set_permissions(file, std::fs::Permissions::from_mode(0o644)).unwrap();
        }
        let again = Database::open(&path).unwrap();
        assert_eq!(modes(), [0o600; 3]);
        assert_eq!(again.schema_version().unwrap(), db.schema_version().unwrap());
    }
}
