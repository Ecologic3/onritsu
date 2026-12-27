use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, track_accessible_with_conn};
use crate::db::Database;
use crate::library::now_unix;
use crate::routes::internal_error;
use crate::routes::tracks::{TrackDto, add_artists, row_to_track_with_user};
use crate::wanted;
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;
use uuid::Uuid;

/// `t` (tracks) joined with `l` (libraries): the file is on disk and user `?1` may read its library.
pub(crate) const VISIBLE: &str = "t.missing_since IS NULL
    AND (l.is_shared = 1 OR l.owner_user_id = ?1
         OR EXISTS (SELECT 1 FROM library_members lm WHERE lm.library_id = l.id AND lm.user_id = ?1))";

/// Columns for [`row_to_track_with_user`], for user `?1`. Skipped plays are not plays.
pub(super) const TRACK_COLUMNS: &str = "t.id, t.library_id, t.rel_path, t.file_size, t.format, t.duration_ms,
    t.bitrate_kbps, t.sample_rate, t.channels, t.title, t.artist, t.album_artist,
    t.album, t.track_number, t.disc_number, t.year, t.genre, t.cover_hash,
    t.replay_gain_db, t.created_at,
    EXISTS(SELECT 1 FROM favorites f WHERE f.user_id = ?1 AND f.track_id = t.id) AS is_favorite,
    (SELECT COUNT(*) FROM play_events pe
     WHERE pe.user_id = ?1 AND pe.track_id = t.id AND pe.skipped = 0) AS play_count,
    t.public_cover_url";

/// At most this many unmatched `.m3u8` entries are listed in the import response.
const MAX_UNMATCHED_LISTED: usize = 200;

#[derive(Serialize)]
pub struct PlaylistSummary {
    pub id: String,
    pub name: String,
    pub sort_order: i64,
    pub track_count: i64,
    pub cover_track_id: Option<String>,
    pub created_at: i64,
    pub updated_at: i64,
}

#[derive(Deserialize)]
pub struct CreatePlaylistRequest {
    pub name: String,
}

#[derive(Deserialize)]
pub struct ReorderPlaylistsRequest {
    pub ids: Vec<String>,
}

#[derive(Deserialize)]
pub struct PlaylistTracksRequest {
    pub track_ids: Vec<String>,
}

#[derive(Deserialize)]
pub struct ImportM3u8Request {
    pub name: String,
    pub content: String,
}

#[derive(Serialize)]
pub struct SmartPlaylistSummary {
    pub kind: &'static str,
    pub name: &'static str,
    pub description: &'static str,
    pub track_count: i64,
}

/// Like [`track_accessible_with_conn`], but false while the track's file is missing.
pub(super) fn track_visible_with_conn(
    c: &Connection,
    user_id: &str,
    track_id: &str,
) -> rusqlite::Result<bool> {
    if !track_accessible_with_conn(c, user_id, track_id)? {
        return Ok(false);
    }
    c.query_row(
        "SELECT missing_since IS NULL FROM tracks WHERE id = ?1",
        params![track_id],
        |r| r.get(0),
    )
}

pub(super) fn owns_playlist(c: &Connection, playlist_id: &str, user_id: &str) -> rusqlite::Result<bool> {
    let found: Option<i64> = c
        .query_row(
            "SELECT 1 FROM playlists WHERE id = ?1 AND user_id = ?2",
            params![playlist_id, user_id],
            |r| r.get(0),
        )
        .optional()?;
    Ok(found.is_some())
}

pub(crate) fn insert_playlist(
    c: &Connection,
    id: &str,
    user_id: &str,
    name: &str,
    now: i64,
) -> rusqlite::Result<i64> {
    let next_order: i64 = c.query_row(
        "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM playlists WHERE user_id = ?1",
        params![user_id],
        |r| r.get(0),
    )?;
    c.execute(
        "INSERT INTO playlists (id, user_id, name, is_system, sort_order, created_at, updated_at)
         VALUES (?1, ?2, ?3, 0, ?4, ?5, ?5)",
        params![id, user_id, name, next_order, now],
    )?;
    Ok(next_order)
}

/// Puts entries of `previous` that `order` does not name back in, if `restore` says so, each right
/// after the entry it used to follow.
pub(crate) fn weave_entries(
    order: &[String],
    previous: &[String],
    restore: impl Fn(&str) -> bool,
) -> Vec<String> {
    let named: HashSet<&str> = order.iter().map(String::as_str).collect();
    let mut followers: HashMap<Option<&str>, Vec<&String>> = HashMap::new();
    let mut anchor: Option<&str> = None;
    for id in previous {
        if named.contains(id.as_str()) {
            anchor = Some(id);
        } else if restore(id) {
            followers.entry(anchor).or_default().push(id);
        }
    }

    let mut out = Vec::with_capacity(order.len());
    out.extend(followers.remove(&None).into_iter().flatten().cloned());
    for id in order {
        out.push(id.clone());
        out.extend(followers.remove(&Some(id.as_str())).into_iter().flatten().cloned());
    }
    out
}

/// Makes `track_ids` the entries of a playlist. Entries that stay keep their `added_at`. Wanted songs
/// can only move, they are never added or removed here.
pub(crate) fn write_playlist_entries(
    c: &Connection,
    playlist_id: &str,
    previous: &[String],
    track_ids: &[String],
    now: i64,
) -> rusqlite::Result<()> {
    let kept: HashSet<&String> = track_ids.iter().collect();
    for tid in previous.iter().filter(|tid| !kept.contains(tid)) {
        c.execute(
            "DELETE FROM playlist_tracks WHERE playlist_id = ?1 AND track_id = ?2",
            params![playlist_id, tid],
        )?;
    }
    for (pos, tid) in track_ids.iter().enumerate() {
        let is_wanted = c.execute(
            "UPDATE wanted_entries SET position = ?1 WHERE playlist_id = ?2 AND wanted_id = ?3",
            params![pos as i64, playlist_id, tid],
        )? > 0;
        if is_wanted {
            continue;
        }
        c.execute(
            "INSERT INTO playlist_tracks (playlist_id, track_id, position, added_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(playlist_id, track_id) DO UPDATE SET position = excluded.position",
            params![playlist_id, tid, pos as i64, now],
        )?;
    }
    Ok(())
}

pub async fn list_playlists(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let mut stmt = c.prepare(&format!(
            "SELECT p.id, p.name, p.sort_order, p.created_at, p.updated_at,
                    (SELECT COUNT(*) FROM playlist_tracks pt
                     JOIN tracks t ON t.id = pt.track_id
                     JOIN libraries l ON l.id = t.library_id
                     WHERE pt.playlist_id = p.id AND {VISIBLE}) AS track_count,
                    (SELECT t.id FROM playlist_tracks pt
                     JOIN tracks t ON t.id = pt.track_id
                     JOIN libraries l ON l.id = t.library_id
                     WHERE pt.playlist_id = p.id AND t.cover_hash IS NOT NULL AND {VISIBLE}
                     ORDER BY pt.position ASC LIMIT 1) AS cover_track_id
             FROM playlists p
             WHERE p.user_id = ?1
             ORDER BY p.sort_order ASC, p.created_at ASC"
        ))?;
        let rows = stmt.query_map(params![user.id], |r| {
            Ok(PlaylistSummary {
                id: r.get(0)?,
                name: r.get(1)?,
                sort_order: r.get(2)?,
                created_at: r.get(3)?,
                updated_at: r.get(4)?,
                track_count: r.get(5)?,
                cover_track_id: r.get(6)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(playlists) => (StatusCode::OK, Json(serde_json::json!({ "playlists": playlists }))).into_response(),
        Err(err) => internal_error("list_playlists", err),
    }
}

pub async fn create_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreatePlaylistRequest>,
) -> impl IntoResponse {
    let name = body.name.trim();
    if name.is_empty() || name.chars().count() > 120 {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "playlist name must be 1 to 120 characters" })),
        )
            .into_response();
    }

    let id = Uuid::now_v7().to_string();
    let now = now_unix();
    let res = state.db.with_tx(|tx| {
        let next_order = insert_playlist(tx, &id, &user.id, name, now)?;
        Ok(PlaylistSummary {
            id: id.clone(),
            name: name.to_string(),
            sort_order: next_order,
            track_count: 0,
            cover_track_id: None,
            created_at: now,
            updated_at: now,
        })
    });

    match res {
        Ok(pl) => (StatusCode::CREATED, Json(serde_json::json!({ "playlist": pl }))).into_response(),
        Err(err) => internal_error("create_playlist", err),
    }
}

pub async fn reorder_playlists(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ReorderPlaylistsRequest>,
) -> impl IntoResponse {
    let res = state.db.with_tx(|tx| {
        // Playlists the client does not know about yet go after the ones it ordered.
        let own: Vec<String> = tx
            .prepare(
                "SELECT id FROM playlists WHERE user_id = ?1 ORDER BY sort_order ASC, created_at ASC",
            )?
            .query_map(params![user.id], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        let named: HashSet<&String> = body.ids.iter().collect();
        let rest = own.iter().filter(|id| !named.contains(id));
        for (idx, pl_id) in body.ids.iter().chain(rest).enumerate() {
            tx.execute(
                "UPDATE playlists SET sort_order = ?1 WHERE id = ?2 AND user_id = ?3",
                params![idx as i64, pl_id, user.id],
            )?;
        }
        Ok(())
    });

    match res {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("reorder_playlists", err),
    }
}

pub async fn get_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let res = state.db.read(|c| {
        let meta: Option<(String, String, i64, i64, i64)> = c
            .query_row(
                "SELECT id, name, sort_order, created_at, updated_at
                 FROM playlists WHERE id = ?1 AND user_id = ?2",
                params![id, user.id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .optional()?;
        let Some((pl_id, name, sort_order, created_at, updated_at)) = meta else {
            return Ok(None);
        };

        let mut stmt = c.prepare(&format!(
            "SELECT {TRACK_COLUMNS}
             FROM playlist_tracks pt
             JOIN tracks t ON t.id = pt.track_id
             JOIN libraries l ON l.id = t.library_id
             WHERE pt.playlist_id = ?2 AND {VISIBLE}
             ORDER BY pt.position ASC"
        ))?;
        let rows = stmt.query_map(params![user.id, pl_id], row_to_track_with_user)?;
        let tracks: Vec<TrackDto> = rows.collect::<rusqlite::Result<_>>()?;
        let cover_track_id = tracks.iter().find(|t| t.has_cover).map(|t| t.id.clone());
        let summary = PlaylistSummary {
            id: pl_id,
            name,
            sort_order,
            track_count: tracks.len() as i64,
            cover_track_id,
            created_at,
            updated_at,
        };
        Ok(Some((summary, tracks)))
    }).await;
    let res = res.and_then(|found| match found {
        Some((summary, mut tracks)) => {
            add_artists(&state, &user, &mut tracks)?;
            Ok(Some((summary, tracks)))
        }
        None => Ok(None),
    });

    match res {
        Ok(Some((playlist, tracks))) => (
            StatusCode::OK,
            Json(serde_json::json!({ "playlist": playlist, "tracks": tracks })),
        )
            .into_response(),
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "playlist_not_found" })),
        )
            .into_response(),
        Err(err) => internal_error("get_playlist", err),
    }
}

pub async fn rename_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<CreatePlaylistRequest>,
) -> impl IntoResponse {
    let name = body.name.trim();
    if name.is_empty() || name.chars().count() > 120 {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "invalid playlist name" })),
        )
            .into_response();
    }
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        c.execute(
            "UPDATE playlists SET name = ?1, updated_at = ?2 WHERE id = ?3 AND user_id = ?4",
            params![name, now, id, user.id],
        )
    });

    match res {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("rename_playlist", err),
    }
}

pub async fn delete_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let res = state.db.with_tx(|tx| {
        let deleted = tx.execute(
            "DELETE FROM playlists WHERE id = ?1 AND user_id = ?2",
            params![id, user.id],
        )?;
        wanted::forget_unused(tx)?;
        Ok(deleted)
    });
    match res {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("delete_playlist", err),
    }
}

/// Returns the tracks that were left out, or `None` when the user has no such playlist.
pub(super) fn set_playlist_tracks(
    tx: &Connection,
    user_id: &str,
    id: &str,
    track_ids: &[String],
    now: i64,
) -> rusqlite::Result<Option<Vec<String>>> {
    if !owns_playlist(tx, id, user_id)? {
        return Ok(None);
    }
    let entries: Vec<(String, bool)> = tx
        .prepare(&format!(
            "SELECT pt.track_id, {VISIBLE}, pt.position
             FROM playlist_tracks pt
             JOIN tracks t ON t.id = pt.track_id
             JOIN libraries l ON l.id = t.library_id
             WHERE pt.playlist_id = ?2
             UNION ALL SELECT wanted_id, 0, position FROM wanted_entries WHERE playlist_id = ?2
             ORDER BY 3 ASC"
        ))?
        .query_map(params![user_id, id], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<rusqlite::Result<_>>()?;
    let hidden: HashSet<&str> = entries
        .iter()
        .filter(|(_, visible)| !visible)
        .map(|(tid, _)| tid.as_str())
        .collect();

    let mut seen = HashSet::new();
    let mut order = Vec::new();
    let mut skipped = Vec::new();
    for tid in track_ids {
        if !seen.insert(tid) {
            continue;
        }
        if hidden.contains(tid.as_str()) || track_visible_with_conn(tx, user_id, tid)? {
            order.push(tid.clone());
        } else {
            skipped.push(tid.clone());
        }
    }

    // The client cannot see hidden entries, so leaving them out does not remove them.
    let previous: Vec<String> = entries.iter().map(|(tid, _)| tid.clone()).collect();
    let order = weave_entries(&order, &previous, |tid| hidden.contains(tid));
    write_playlist_entries(tx, id, &previous, &order, now)?;
    tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
    Ok(Some(skipped))
}

pub async fn replace_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PlaylistTracksRequest>,
) -> impl IntoResponse {
    match state.db.with_tx(|tx| set_playlist_tracks(tx, &user.id, &id, &body.track_ids, now_unix())) {
        Ok(Some(skipped)) => {
            (StatusCode::OK, Json(serde_json::json!({ "skipped": skipped }))).into_response()
        }
        Ok(None) => StatusCode::NOT_FOUND.into_response(),
        Err(err) => internal_error("replace_playlist_tracks", err),
    }
}

pub async fn append_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PlaylistTracksRequest>,
) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_tx(|tx| {
        if !owns_playlist(tx, &id, &user.id)? {
            return Ok(None);
        }
        let mut pos = wanted::next_position(tx, &id)?;
        let mut added = 0usize;
        let mut skipped = Vec::new();
        for tid in &body.track_ids {
            if !track_visible_with_conn(tx, &user.id, tid)? {
                skipped.push(tid.clone());
                continue;
            }
            let changed = tx.execute(
                "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at)
                 VALUES (?1, ?2, ?3, ?4)",
                params![id, tid, pos, now],
            )?;
            if changed > 0 {
                pos += 1;
                added += 1;
            }
        }
        tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
        Ok(Some((added, skipped)))
    });

    match res {
        Ok(Some((added, skipped))) => (
            StatusCode::OK,
            Json(serde_json::json!({ "added": added, "skipped": skipped })),
        )
            .into_response(),
        Ok(None) => StatusCode::NOT_FOUND.into_response(),
        Err(err) => internal_error("append_playlist_tracks", err),
    }
}

pub async fn remove_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PlaylistTracksRequest>,
) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_tx(|tx| {
        if !owns_playlist(tx, &id, &user.id)? {
            return Ok(false);
        }
        for tid in &body.track_ids {
            tx.execute(
                "DELETE FROM playlist_tracks WHERE playlist_id = ?1 AND track_id = ?2",
                params![id, tid],
            )?;
            tx.execute("DELETE FROM wanted_entries WHERE playlist_id = ?1 AND wanted_id = ?2", params![id, tid])?;
        }
        wanted::forget_unused(tx)?;
        tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
        Ok(true)
    });

    match res {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => StatusCode::NOT_FOUND.into_response(),
        Err(err) => internal_error("remove_playlist_tracks", err),
    }
}

/// One spelling for names that only differ in case or in Unicode composition (NFC or NFD).
fn fold(raw: &str) -> String {
    raw.nfc().flat_map(char::to_lowercase).nfc().collect()
}

/// Letters and digits only, for comparing artist and title names. Empty when nothing is left.
fn tag_key(raw: &str) -> String {
    fold(raw).chars().filter(|c| c.is_alphanumeric()).collect()
}

fn stem(file_name: &str) -> &str {
    file_name.rsplit_once('.').map_or(file_name, |(stem, _)| stem)
}

/// Splits a path from any system into its components. Drive letters, URL hosts and share names stay
/// as leading components: matching compares from the file name backwards and never reaches them.
fn path_components(raw: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for part in raw.split(['/', '\\']) {
        match part {
            "" | "." => {}
            ".." => {
                out.pop();
            }
            _ => out.push(part.nfc().collect()),
        }
    }
    out
}

fn percent_decode(raw: &str) -> Option<String> {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let hex = raw.get(i + 1..i + 3).filter(|h| h.bytes().all(|b| b.is_ascii_hexdigit()));
        match hex.and_then(|h| u8::from_str_radix(h, 16).ok()) {
            Some(byte) if bytes[i] == b'%' => {
                out.push(byte);
                i += 3;
            }
            _ => {
                out.push(bytes[i]);
                i += 1;
            }
        }
    }
    String::from_utf8(out).ok()
}

/// The ways to read a playlist entry as a path, the most likely one first.
fn entry_paths(raw: &str) -> Vec<Vec<String>> {
    let lower = raw.to_ascii_lowercase();
    let is_url = lower.starts_with("file:") || lower.contains("://");
    let path = match raw.split_once(':') {
        Some((_, rest)) if lower.starts_with("file:") => rest,
        Some((_, rest)) if is_url => rest.split(['?', '#']).next().unwrap_or(rest),
        _ => raw,
    };
    let literal = path_components(path);
    let mut forms = vec![literal];
    if let Some(decoded) = percent_decode(path).map(|p| path_components(&p))
        && decoded != forms[0]
    {
        // URLs are always escaped. A plain path may just contain a percent sign.
        forms.insert(if is_url { 0 } else { 1 }, decoded);
    }
    forms.retain(|parts| !parts.is_empty());
    forms
}

/// Longer names are cut. Every separator in them is one more way to read the whole name.
const MAX_EXTINF_CHARS: usize = 500;
const MAX_EXTINF_SEPARATORS: usize = 8;

/// What an `#EXTINF` line says about the entry below it.
struct ExtInf {
    duration_ms: i64,
    display: String,
}

fn parse_extinf(line: &str) -> Option<ExtInf> {
    let rest = line
        .get(..8)
        .filter(|tag| tag.eq_ignore_ascii_case("#EXTINF:"))
        .and_then(|_| line.get(8..))?;
    // Attributes between the duration and the comma may hold quoted commas.
    let mut quoted = false;
    let comma = rest.find(|c| {
        if c == '"' {
            quoted = !quoted;
        }
        c == ',' && !quoted
    })?;
    let secs: f64 = rest[..comma]
        .split_whitespace()
        .next()
        .and_then(|s| s.parse().ok())
        .unwrap_or(0.0);
    Some(ExtInf {
        duration_ms: (secs * 1000.0).max(0.0) as i64,
        display: rest[comma + 1..].trim().chars().take(MAX_EXTINF_CHARS).collect(),
    })
}

impl ExtInf {
    /// Every way to read `Artist - Title`, as [`tag_key`]s: either name may contain a dash itself.
    fn names(&self) -> Vec<(String, String)> {
        self.display
            .match_indices(" - ")
            .take(MAX_EXTINF_SEPARATORS)
            .map(|(at, sep)| (tag_key(&self.display[..at]), tag_key(&self.display[at + sep.len()..])))
            .filter(|(artist, title)| !artist.is_empty() && !title.is_empty())
            .collect()
    }
}

struct M3uTrack {
    id: String,
    path: Vec<String>,
    folded: Vec<String>,
    artist: String,
    title: String,
    duration_ms: i64,
}

impl M3uTrack {
    fn artist_is_in(&self, folded: &[String]) -> bool {
        let long_enough = self.artist.chars().count() >= 4;
        !self.artist.is_empty()
            && folded.iter().map(|part| tag_key(part)).any(|key| {
                key == self.artist || (long_enough && key.contains(&self.artist))
            })
    }

    fn is_named_by(&self, names: &[(String, String)]) -> bool {
        let alike = |a: &str, b: &str| !b.is_empty() && (a.contains(b) || b.contains(a));
        names
            .iter()
            .any(|(artist, title)| alike(artist, &self.artist) && alike(title, &self.title))
    }
}

/// How well a track's path fits an entry, best last.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
struct PathFit {
    /// Equal trailing components, the file name included.
    common: usize,
    overlap: Overlap,
    same_case: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum Overlap {
    /// Both paths go on above the common part, with different folders.
    Diverges,
    /// One path is the tail of the other.
    Contained,
    Exact,
}

/// Finds the library track an `.m3u8` entry means. Leaves an entry unmatched when in doubt.
struct M3uMatcher {
    tracks: Vec<M3uTrack>,
    by_name: HashMap<String, Vec<usize>>,
    by_stem: HashMap<String, Vec<usize>>,
    by_tags: HashMap<(String, String), Vec<usize>>,
}

impl M3uMatcher {
    fn load(c: &Connection, user_id: &str) -> rusqlite::Result<Self> {
        let mut stmt = c.prepare(&format!(
            "SELECT t.id, t.rel_path, t.artist, t.title, t.duration_ms
             FROM tracks t JOIN libraries l ON l.id = t.library_id
             WHERE {VISIBLE}
             ORDER BY l.created_at ASC, t.rel_path ASC"
        ))?;
        let rows = stmt.query_map(params![user_id], |r| {
            let path = path_components(&r.get::<_, String>(1)?);
            let artist: String = r.get(2)?;
            // Untagged files all share this name, so it says nothing about the artist.
            let artist = if artist == "Unknown Artist" { String::new() } else { tag_key(&artist) };
            Ok(M3uTrack {
                id: r.get(0)?,
                folded: path.iter().map(|part| fold(part)).collect(),
                path,
                artist,
                title: tag_key(&r.get::<_, String>(3)?),
                duration_ms: r.get(4)?,
            })
        })?;
        let mut matcher = Self {
            tracks: rows.collect::<rusqlite::Result<_>>()?,
            by_name: HashMap::new(),
            by_stem: HashMap::new(),
            by_tags: HashMap::new(),
        };
        for (idx, track) in matcher.tracks.iter().enumerate() {
            let Some(name) = track.folded.last() else {
                continue;
            };
            matcher.by_name.entry(name.clone()).or_default().push(idx);
            matcher.by_stem.entry(stem(name).to_string()).or_default().push(idx);
            if !track.artist.is_empty() && !track.title.is_empty() {
                let tags = (track.artist.clone(), track.title.clone());
                matcher.by_tags.entry(tags).or_default().push(idx);
            }
        }
        Ok(matcher)
    }

    fn find(&self, raw: &str, extinf: Option<&ExtInf>) -> Option<&str> {
        let forms = entry_paths(raw);
        // Players write the file name as the display text of untagged files. That is no evidence.
        let names = extinf
            .filter(|info| {
                !forms.iter().any(|parts| {
                    parts.last().is_some_and(|name| tag_key(stem(name)) == tag_key(&info.display))
                })
            })
            .map(ExtInf::names)
            .unwrap_or_default();

        let by_path = forms.iter().find_map(|path| {
            let folded: Vec<String> = path.iter().map(|part| fold(part)).collect();
            let name = folded.last()?;
            // The same file in another format still counts, but only after the exact name.
            [self.by_name.get(name), self.by_stem.get(stem(name))]
                .into_iter()
                .flatten()
                .find_map(|candidates| self.best_by_path(path, &folded, candidates, &names))
        });
        by_path
            .or_else(|| self.only_by_tags(&names, extinf?.duration_ms))
            .map(|idx| self.tracks[idx].id.as_str())
    }

    fn best_by_path(
        &self,
        path: &[String],
        folded: &[String],
        candidates: &[usize],
        names: &[(String, String)],
    ) -> Option<usize> {
        let fits: Vec<(usize, PathFit)> = candidates
            .iter()
            .map(|&idx| (idx, path_fit(path, folded, &self.tracks[idx])))
            .collect();
        let best = fits.iter().map(|(_, fit)| *fit).max()?;
        let mut tied: Vec<usize> = fits
            .iter()
            .filter(|(_, fit)| *fit == best)
            .map(|(idx, _)| *idx)
            .collect();
        let bare = best.common == 1 && best.overlap != Overlap::Exact;
        if bare {
            // Only the file name fits, so every track with that name is as likely.
            tied = candidates.to_vec();
        }
        if tied.len() > 1 {
            let first = &self.tracks[tied[0]];
            let copies = !bare
                && tied.iter().map(|&idx| &self.tracks[idx]).all(|t| {
                    t.folded == first.folded && t.title == first.title && t.artist == first.artist
                });
            if copies {
                return Some(tied[0]);
            }
            tied.retain(|&idx| self.tracks[idx].is_named_by(names));
        }
        let &[idx] = tied.as_slice() else {
            return None;
        };

        let track = &self.tracks[idx];
        let accepted = match best.overlap {
            Overlap::Contained if bare => {
                names.is_empty() || track.artist.is_empty() || track.is_named_by(names)
            }
            Overlap::Exact | Overlap::Contained => true,
            // Other folders than in the library: "ArtistZ/01 - Intro.mp3" is not ArtistA's intro.
            Overlap::Diverges if !names.is_empty() => track.is_named_by(names),
            Overlap::Diverges => best.common >= 3 || track.artist_is_in(folded),
        };
        accepted.then_some(idx)
    }

    /// Last resort: the one track with this artist and title.
    fn only_by_tags(&self, names: &[(String, String)], duration_ms: i64) -> Option<usize> {
        let mut found: Vec<usize> = names
            .iter()
            .filter_map(|tags| self.by_tags.get(tags))
            .flatten()
            .copied()
            .collect();
        found.sort_unstable();
        found.dedup();
        let &[idx] = found.as_slice() else {
            return None;
        };
        let known = self.tracks[idx].duration_ms;
        let same_length =
            duration_ms == 0 || known == 0 || (duration_ms - known).abs() <= 10_000;
        same_length.then_some(idx)
    }
}

fn path_fit(path: &[String], folded: &[String], track: &M3uTrack) -> PathFit {
    // The file names were matched by the caller, possibly without their extension.
    let above = folded
        .iter()
        .rev()
        .zip(track.folded.iter().rev())
        .skip(1)
        .take_while(|(a, b)| a == b)
        .count();
    let common = above + 1;
    let overlap = if common == folded.len() && common == track.folded.len() {
        Overlap::Exact
    } else if common == folded.len() || common == track.folded.len() {
        Overlap::Contained
    } else {
        Overlap::Diverges
    };
    PathFit {
        common,
        overlap,
        same_case: path.iter().rev().zip(track.path.iter().rev()).take(common).all(|(a, b)| a == b),
    }
}

/// Creates a playlist from an `.m3u8` file. Returns its id, how many songs it has and the entries
/// without a song. A long file takes a while to match, so that happens without the database.
fn import_entries(
    db: &Database,
    user_id: &str,
    name: &str,
    content: &str,
) -> rusqlite::Result<(String, usize, Vec<String>)> {
    let matcher = db.with_conn(|c| M3uMatcher::load(c, user_id))?;
    let mut seen = HashSet::new();
    let mut matched: Vec<String> = Vec::new();
    let mut unmatched: Vec<String> = Vec::new();
    let mut extinf = None;
    for line in content.trim_start_matches('\u{feff}').split(['\n', '\r']) {
        let entry = line.trim();
        if entry.is_empty() {
            continue;
        }
        if entry.starts_with('#') {
            extinf = parse_extinf(entry).or(extinf);
            continue;
        }
        match matcher.find(entry, extinf.take().as_ref()) {
            Some(id) if seen.insert(id.to_string()) => matched.push(id.to_string()),
            Some(_) => {}
            None => unmatched.push(entry.to_string()),
        }
    }

    let pl_id = Uuid::now_v7().to_string();
    let now = now_unix();
    db.with_tx(|tx| {
        // A scan may have removed songs meanwhile.
        let mut found = Vec::with_capacity(matched.len());
        for id in matched {
            if track_visible_with_conn(tx, user_id, &id)? {
                found.push(id);
            }
        }
        insert_playlist(tx, &pl_id, user_id, name, now)?;
        write_playlist_entries(tx, &pl_id, &[], &found, now)?;
        Ok((pl_id, found.len(), unmatched))
    })
}

pub async fn import_m3u8(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ImportM3u8Request>,
) -> impl IntoResponse {
    let name = body.name.trim().to_string();
    if name.is_empty() || name.chars().count() > 120 {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "playlist name must be 1 to 120 characters" })),
        )
            .into_response();
    }

    let res = tokio::task::spawn_blocking(move || {
        import_entries(&state.db, &user.id, &name, &body.content).map(|imported| (name, imported))
    })
    .await;

    match res {
        Ok(Ok((name, (pl_id, matched, mut unmatched)))) => {
            let unmatched_count = unmatched.len();
            unmatched.truncate(MAX_UNMATCHED_LISTED);
            (
                StatusCode::CREATED,
                Json(serde_json::json!({
                    "playlist_id": pl_id,
                    "name": name,
                    "matched": matched,
                    "unmatched": unmatched_count,
                    "unmatched_entries": unmatched,
                })),
            )
                .into_response()
        }
        Ok(Err(err)) => internal_error("import_m3u8", err),
        Err(err) => internal_error("import_m3u8", err),
    }
}

/// False when the user has no such track.
pub(super) fn insert_favorite(tx: &Connection, user_id: &str, track_id: &str, now: i64) -> rusqlite::Result<bool> {
    if !track_visible_with_conn(tx, user_id, track_id)? {
        return Ok(false);
    }
    tx.execute(
        "INSERT OR IGNORE INTO favorites (user_id, track_id, created_at) VALUES (?1, ?2, ?3)",
        params![user_id, track_id, now],
    )?;
    Ok(true)
}

pub async fn add_favorite(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> impl IntoResponse {
    match state.db.with_tx(|tx| insert_favorite(tx, &user.id, &track_id, now_unix())) {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => StatusCode::NOT_FOUND.into_response(),
        Err(err) => internal_error("add_favorite", err),
    }
}

pub async fn remove_favorite(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> impl IntoResponse {
    match state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM favorites WHERE user_id = ?1 AND track_id = ?2",
            params![user.id, track_id],
        )
    }) {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("remove_favorite", err),
    }
}

/// `(kind, name, description)` of every smart playlist, in display order.
const SMART_PLAYLISTS: [(&str, &str, &str); 4] = [
    ("favorites", "Favorites", "Favorite songs"),
    ("most-played", "Most Played", "The 50 songs played most"),
    ("recently-added", "Recently Added", "The 50 newest songs"),
    ("never-played", "Never Played", "Songs without a play"),
];

/// Everything after the column list of a smart playlist query for user `?1`. The summary counts
/// and the opened list both use it, so they cannot disagree.
pub(super) fn smart_playlist_source(kind: &str) -> String {
    const PLAYS: &str = "FROM play_events pe
        WHERE pe.user_id = ?1 AND pe.track_id = t.id AND pe.skipped = 0";
    let tracks = "FROM tracks t JOIN libraries l ON l.id = t.library_id";
    match kind {
        "favorites" => format!(
            "{tracks} JOIN favorites fav ON fav.track_id = t.id AND fav.user_id = ?1
             WHERE {VISIBLE}
             ORDER BY fav.created_at DESC, t.title COLLATE NOCASE ASC"
        ),
        "most-played" => format!(
            "{tracks}
             WHERE {VISIBLE} AND EXISTS(SELECT 1 {PLAYS})
             ORDER BY (SELECT COUNT(*) {PLAYS}) DESC, t.title COLLATE NOCASE ASC
             LIMIT 50"
        ),
        "recently-added" => format!(
            "{tracks}
             WHERE {VISIBLE}
             ORDER BY t.created_at DESC, t.title COLLATE NOCASE ASC
             LIMIT 50"
        ),
        _ => format!(
            "{tracks}
             WHERE {VISIBLE} AND NOT EXISTS(SELECT 1 {PLAYS})
             ORDER BY t.artist COLLATE NOCASE ASC, t.title COLLATE NOCASE ASC
             LIMIT 200"
        ),
    }
}

pub async fn list_smart_playlists(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => return internal_error("list_smart_playlists", err),
    };

    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({ "smart_playlists": Vec::<SmartPlaylistSummary>::new() })),
        )
            .into_response();
    }

    let res = state.db.read(|c| {
        SMART_PLAYLISTS
            .iter()
            .map(|&(kind, name, description)| {
                let track_count = c.query_row(
                    &format!("SELECT COUNT(*) FROM (SELECT t.id {})", smart_playlist_source(kind)),
                    params![user.id],
                    |r| r.get(0),
                )?;
                Ok(SmartPlaylistSummary {
                    kind,
                    name,
                    description,
                    track_count,
                })
            })
            .collect::<rusqlite::Result<Vec<_>>>()
    }).await;

    match res {
        Ok(smart) => (
            StatusCode::OK,
            Json(serde_json::json!({ "smart_playlists": smart })),
        )
            .into_response(),
        Err(err) => internal_error("list_smart_playlists", err),
    }
}

pub async fn get_smart_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(kind): Path<String>,
) -> impl IntoResponse {
    let Some(&(kind, title, _)) = SMART_PLAYLISTS.iter().find(|(k, _, _)| *k == kind) else {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "unknown_smart_playlist" })),
        )
            .into_response();
    };

    let res = state.db.read(|c| {
        let mut stmt = c.prepare(&format!("SELECT {TRACK_COLUMNS} {}", smart_playlist_source(kind)))?;
        let rows = stmt.query_map(params![user.id], row_to_track_with_user)?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    }).await;
    let res = res.and_then(|mut tracks| add_artists(&state, &user, &mut tracks).map(|()| tracks));

    match res {
        Ok(tracks) => (
            StatusCode::OK,
            Json(serde_json::json!({ "kind": kind, "name": title, "tracks": tracks })),
        )
            .into_response(),
        Err(err) => internal_error("get_smart_playlist", err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::{json_body, minimal_wav_bytes, send, setup_owner_bearer, test_state};
    use crate::{build_app, library};
    use axum::Router;
    use axum::http::header;
    use serde_json::{Value, json};

    struct Fixture {
        _data: tempfile::TempDir,
        music: tempfile::TempDir,
        state: AppState,
        app: Router,
        token: String,
    }

    impl Fixture {
        /// A shared library holding one tiny WAV per relative path.
        async fn new(paths: &[&str]) -> Self {
            let (data, state) = test_state();
            let music = tempfile::tempdir().unwrap();
            for rel in paths {
                let path = music.path().join(rel);
                std::fs::create_dir_all(path.parent().unwrap()).unwrap();
                std::fs::write(path, minimal_wav_bytes()).unwrap();
            }
            let lib = library::create_library(&state.db, "Music", music.path(), None, true).unwrap();
            library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
            let app = build_app(state.clone());
            let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
            Self {
                _data: data,
                music,
                state,
                app,
                token,
            }
        }

        async fn call(&self, method: &str, uri: &str, body: Value) -> (StatusCode, Value) {
            let uri = format!("/api/v1{uri}");
            let res = send(&self.app, method, &uri, Some(&self.token), None, Some(body)).await;
            let status = res.status();
            let has_json = res.headers().contains_key(header::CONTENT_TYPE);
            (status, if has_json { json_body(res).await } else { Value::Null })
        }

        fn sql(&self, sql: &str, args: impl rusqlite::Params) {
            self.state.db.with_conn(|c| c.execute(sql, args)).unwrap();
        }

        fn id(&self, rel_path: &str) -> String {
            self.state
                .db
                .with_conn(|c| {
                    c.query_row("SELECT id FROM tracks WHERE rel_path = ?1", params![rel_path], |r| {
                        r.get(0)
                    })
                })
                .unwrap()
        }

        fn set_missing(&self, rel_path: &str, missing: bool) {
            self.sql(
                "UPDATE tracks SET missing_since = ?1 WHERE rel_path = ?2",
                params![missing.then_some(1_700_000_000i64), rel_path],
            );
        }

        fn tag(&self, rel_path: &str, artist: &str, title: &str) {
            self.sql(
                "UPDATE tracks SET artist = ?1, title = ?2 WHERE rel_path = ?3",
                params![artist, title, rel_path],
            );
        }

        fn add_play(&self, rel_path: &str, skipped: bool) {
            let user: String = self
                .state
                .db
                .with_conn(|c| c.query_row("SELECT id FROM users LIMIT 1", [], |r| r.get(0)))
                .unwrap();
            self.sql(
                "INSERT INTO play_events (id, user_id, track_id, started_at, listened_ms, duration_ms, skipped)
                 VALUES (?1, ?2, ?3, ?4, 10000, 100000, ?5)",
                params![Uuid::now_v7().to_string(), user, self.id(rel_path), now_unix(), skipped],
            );
        }

        async fn playlist(&self, rel_paths: &[&str]) -> String {
            let (status, body) = self.call("POST", "/playlists", json!({ "name": "Mix" })).await;
            assert_eq!(status, StatusCode::CREATED);
            let id = body["playlist"]["id"].as_str().unwrap().to_string();
            let ids: Vec<String> = rel_paths.iter().map(|rel| self.id(rel)).collect();
            let (status, body) = self
                .call("POST", &format!("/playlists/{id}/tracks"), json!({ "track_ids": ids }))
                .await;
            assert_eq!(status, StatusCode::OK);
            assert_eq!(body, json!({ "added": rel_paths.len(), "skipped": [] }));
            id
        }

        /// Relative paths of the playlist as a client sees them.
        async fn entries(&self, playlist_id: &str) -> Vec<String> {
            let (status, body) = self.call("GET", &format!("/playlists/{playlist_id}"), Value::Null).await;
            assert_eq!(status, StatusCode::OK);
            let tracks = body["tracks"].as_array().unwrap();
            assert_eq!(body["playlist"]["track_count"], tracks.len());
            tracks.iter().map(|t| t["rel_path"].as_str().unwrap().to_string()).collect()
        }

        async fn import(&self, content: &str) -> (Value, Vec<String>) {
            let (status, body) = self
                .call("POST", "/playlists/import-m3u8", json!({ "name": "Imported", "content": content }))
                .await;
            assert_eq!(status, StatusCode::CREATED);
            let entries = self.entries(body["playlist_id"].as_str().unwrap()).await;
            assert_eq!(body["matched"], entries.len());
            (body, entries)
        }
    }

    #[tokio::test]
    async fn reordering_visible_tracks_keeps_entries_whose_files_are_missing() {
        let f = Fixture::new(&["a.wav", "b.wav", "c.wav", "d.wav", "e.wav"]).await;
        let pl = f.playlist(&["a.wav", "b.wav", "c.wav", "d.wav", "e.wav"]).await;
        f.set_missing("b.wav", true);
        f.set_missing("c.wav", true);
        assert_eq!(f.entries(&pl).await, ["a.wav", "d.wav", "e.wav"]);

        // The client moves "a" to the end and removes "d". It never heard of "b" and "c".
        let (status, body) = f
            .call(
                "PUT",
                &format!("/playlists/{pl}/tracks"),
                json!({ "track_ids": [f.id("e.wav"), f.id("a.wav")] }),
            )
            .await;
        assert_eq!((status, body), (StatusCode::OK, json!({ "skipped": [] })));
        assert_eq!(f.entries(&pl).await, ["e.wav", "a.wav"]);

        // Appending while files are missing must not collide with them either.
        let (_, body) = f
            .call(
                "POST",
                &format!("/playlists/{pl}/tracks"),
                json!({ "track_ids": [f.id("d.wav"), f.id("b.wav"), "nope"] }),
            )
            .await;
        assert_eq!(body, json!({ "added": 1, "skipped": [f.id("b.wav"), "nope"] }));

        f.set_missing("b.wav", false);
        f.set_missing("c.wav", false);
        assert_eq!(f.entries(&pl).await, ["e.wav", "a.wav", "b.wav", "c.wav", "d.wav"]);
    }

    #[tokio::test]
    async fn rewriting_a_playlist_while_the_whole_disk_is_away_keeps_everything() {
        let f = Fixture::new(&["a.wav", "b.wav", "c.wav"]).await;
        let pl = f.playlist(&["c.wav", "a.wav", "b.wav"]).await;
        for rel in ["a.wav", "b.wav", "c.wav"] {
            f.set_missing(rel, true);
        }
        let (status, _) = f
            .call("PUT", &format!("/playlists/{pl}/tracks"), json!({ "track_ids": [] }))
            .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(f.entries(&pl).await, Vec::<String>::new());
        for rel in ["a.wav", "b.wav", "c.wav"] {
            f.set_missing(rel, false);
        }
        assert_eq!(f.entries(&pl).await, ["c.wav", "a.wav", "b.wav"]);

        // With the files back, leaving entries out does remove them.
        f.call("PUT", &format!("/playlists/{pl}/tracks"), json!({ "track_ids": [f.id("a.wav")] }))
            .await;
        assert_eq!(f.entries(&pl).await, ["a.wav"]);
    }

    #[tokio::test]
    async fn replace_skips_unknown_ids_and_foreign_playlists_are_not_found() {
        let f = Fixture::new(&["a.wav", "b.wav"]).await;
        let pl = f.playlist(&["a.wav"]).await;
        let ids = json!({ "track_ids": ["gone", f.id("b.wav"), f.id("a.wav"), f.id("b.wav")] });
        let (status, body) = f.call("PUT", &format!("/playlists/{pl}/tracks"), ids.clone()).await;
        assert_eq!((status, body), (StatusCode::OK, json!({ "skipped": ["gone"] })));
        assert_eq!(f.entries(&pl).await, ["b.wav", "a.wav"]);
        let (status, _) = f.call("PUT", "/playlists/other/tracks", ids).await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }

    #[test]
    fn hidden_entries_follow_the_track_they_stood_behind() {
        let list = |s: &str| s.split_whitespace().map(String::from).collect::<Vec<_>>();
        let hidden = |id: &str| id.starts_with('x');
        let weave = |order, previous| weave_entries(&list(order), &list(previous), hidden).join(" ");
        assert_eq!(weave("c b a", "x0 a x1 x2 b c x3"), "x0 c x3 b a x1 x2");
        // "b" was removed, so its follower moves up to the entry before it.
        assert_eq!(weave("c a", "a b x1 c"), "c a x1");
        assert_eq!(weave("", "x1 a x2"), "x1 x2");
        // A client that still names a hidden entry decides its place.
        assert_eq!(weave("x1 a", "a x1 x2"), "x1 x2 a");
    }

    #[tokio::test]
    async fn partial_playlist_order_puts_unnamed_playlists_last() {
        let f = Fixture::new(&["a.wav"]).await;
        let mut ids = Vec::new();
        for name in ["one", "two", "three"] {
            let (_, body) = f.call("POST", "/playlists", json!({ "name": name })).await;
            ids.push(body["playlist"]["id"].as_str().unwrap().to_string());
        }
        f.call("PUT", "/playlists/order", json!({ "ids": [ids[2], ids[1]] })).await;
        let (_, body) = f.call("GET", "/playlists", Value::Null).await;
        let names: Vec<&str> =
            body["playlists"].as_array().unwrap().iter().map(|p| p["name"].as_str().unwrap()).collect();
        assert_eq!(names, ["three", "two", "one"]);
    }

    #[tokio::test]
    async fn missing_tracks_leave_every_list_and_return_with_their_favorites() {
        let f = Fixture::new(&["a.wav", "b.wav"]).await;
        let pl = f.playlist(&["a.wav", "b.wav"]).await;
        let (a, b) = (f.id("a.wav"), f.id("b.wav"));
        f.call("POST", &format!("/favorites/{a}"), Value::Null).await;
        f.add_play("a.wav", false);
        f.sql("UPDATE tracks SET cover_hash = 'h' WHERE rel_path = 'a.wav'", []);
        f.set_missing("a.wav", true);

        let (_, body) = f.call("GET", "/playlists", Value::Null).await;
        assert_eq!(body["playlists"][0]["track_count"], 1);
        assert_eq!(body["playlists"][0]["cover_track_id"], Value::Null);
        for kind in ["favorites", "most-played", "recently-added", "never-played"] {
            let (_, body) = f.call("GET", &format!("/smart-playlists/{kind}"), Value::Null).await;
            assert!(!body.to_string().contains(&a), "{kind}");
        }
        let (status, _) = f.call("POST", &format!("/favorites/{a}"), Value::Null).await;
        assert_eq!(status, StatusCode::NOT_FOUND);
        let (_, entries) = f.import("a.wav\nb.wav\n").await;
        assert_eq!(entries, ["b.wav"]);

        f.set_missing("a.wav", false);
        assert_eq!(f.entries(&pl).await, ["a.wav", "b.wav"]);
        let (_, body) = f.call("GET", "/smart-playlists/favorites", Value::Null).await;
        assert_eq!(body["tracks"][0]["id"], a);
        assert_ne!(a, b);
    }

    #[tokio::test]
    async fn smart_playlist_counts_match_the_opened_lists_and_ignore_skips() {
        let paths: Vec<String> = (0..203).map(|i| format!("{i:03}.wav")).collect();
        let f = Fixture::new(&paths.iter().map(String::as_str).collect::<Vec<_>>()).await;
        f.add_play("000.wav", false);
        f.add_play("001.wav", true);
        f.call("POST", &format!("/favorites/{}", f.id("002.wav")), Value::Null).await;

        let (_, body) = f.call("GET", "/smart-playlists", Value::Null).await;
        let counts: HashMap<String, u64> = body["smart_playlists"]
            .as_array()
            .unwrap()
            .iter()
            .map(|s| (s["kind"].as_str().unwrap().to_string(), s["track_count"].as_u64().unwrap()))
            .collect();
        assert_eq!(counts.len(), 4);
        for (kind, count) in &counts {
            let (_, body) = f.call("GET", &format!("/smart-playlists/{kind}"), Value::Null).await;
            assert_eq!(body["tracks"].as_array().unwrap().len() as u64, *count, "{kind}");
        }
        assert_eq!(counts["most-played"], 1);
        assert_eq!(counts["never-played"], 200);

        let (_, body) = f.call("GET", "/smart-playlists/never-played", Value::Null).await;
        let skipped = body["tracks"].as_array().unwrap().iter().find(|t| t["rel_path"] == "001.wav");
        assert_eq!(skipped.expect("a skipped track was never played")["play_count"], 0);

        f.sql("UPDATE tracks SET artist = '000 Aria', title = 'Zoe' WHERE rel_path = '202.wav'", []);
        let (_, body) = f.call("GET", "/smart-playlists/never-played", Value::Null).await;
        assert_eq!(body["tracks"][0]["title"], "Zoe");
    }

    #[tokio::test]
    async fn m3u8_never_attaches_a_track_from_another_folder_with_the_same_name() {
        let f = Fixture::new(&[
            "ArtA/One/01 - Intro.wav",
            "ArtA/CD1/02 - Outro.wav",
            "ArtB/Two/03 - Same.wav",
            "ArtC/Two/03 - Same.wav",
            "Solo/Hit/Unique.wav",
        ])
        .await;
        f.tag("ArtA/One/01 - Intro.wav", "ArtA", "Intro");
        f.tag("ArtA/CD1/02 - Outro.wav", "ArtA", "Outro");
        f.tag("ArtB/Two/03 - Same.wav", "ArtB", "Same");
        f.tag("ArtC/Two/03 - Same.wav", "ArtC", "Same");
        f.tag("Solo/Hit/Unique.wav", "Solo", "Unique");

        let (body, entries) = f
            .import(
                "#EXTM3U\n\
                 ArtistZ/01 - Intro.wav\n\
                 ArtistZ/Album/CD1/02 - Outro.wav\n\
                 03 - Same.wav\n\
                 Two/03 - Same.wav\n\
                 #EXTINF:3,Someone Else - Unique\n\
                 Unique.wav\n",
            )
            .await;
        assert_eq!(entries, Vec::<String>::new());
        assert_eq!(body["unmatched"], 5);
        assert_eq!(body["unmatched_entries"][0], "ArtistZ/01 - Intro.wav");
        assert_eq!(body["unmatched_entries"][4], "Unique.wav");

        let (body, entries) = f
            .import(
                "/mnt/old/ArtA/One/01 - Intro.wav\n\
                 ../ArtC/Two/03 - Same.wav\n\
                 #EXTINF:0,ArtB - Same\n\
                 03 - Same.wav\n\
                 Unique.wav\n",
            )
            .await;
        assert_eq!(body["unmatched_entries"], json!([]));
        assert_eq!(
            entries,
            [
                "ArtA/One/01 - Intro.wav",
                "ArtC/Two/03 - Same.wav",
                "ArtB/Two/03 - Same.wav",
                "Solo/Hit/Unique.wav",
            ]
        );
    }

    #[tokio::test]
    async fn m3u8_prefers_the_exact_path_then_the_longest_suffix() {
        let f = Fixture::new(&["Album/Song.wav", "Band/Album/Song.wav", "Song.wav"]).await;
        let (_, entries) = f.import("Song.wav\nAlbum/Song.wav\n/x/Band/Album/Song.wav\n").await;
        assert_eq!(entries, ["Song.wav", "Album/Song.wav", "Band/Album/Song.wav"]);
    }

    #[tokio::test]
    async fn m3u8_reads_windows_paths_urls_escapes_unicode_forms_and_a_bom() {
        let decomposed: String = "Žlutý/Kůň č. 1.wav".nfd().collect();
        let f = Fixture::new(&[
            "Band/First Song.wav",
            "Band/100% Love.wav",
            "Band/50%25 Off.wav",
            "Band/C# Minor.wav",
            &decomposed,
            "Band/Converted.wav",
        ])
        .await;
        let (body, entries) = f
            .import(
                "\u{feff}D:\\Music\\Band\\First Song.wav\r\n\
                 Band/100% Love.wav\r\n\
                 Band/50%25 Off.wav\r\n\
                 file:///C:/Music/Band/C%23%20Minor.wav\r\n\
                 file://localhost/srv/%C5%BDlut%C3%BD/K%C5%AF%C5%88%20%C4%8D.%201.wav\r\n\
                 Band/Converted.mp3\r\n",
            )
            .await;
        assert_eq!(body["unmatched_entries"], json!([]));
        assert_eq!(
            entries,
            [
                "Band/First Song.wav",
                "Band/100% Love.wav",
                "Band/50%25 Off.wav",
                "Band/C# Minor.wav",
                &decomposed,
                "Band/Converted.wav",
            ]
        );
    }

    #[tokio::test]
    async fn m3u8_uses_extinf_only_when_artist_title_and_length_name_one_track() {
        let f = Fixture::new(&["x/1.wav", "x/2.wav", "x/3.wav"]).await;
        f.tag("x/1.wav", "AC/DC", "T.N.T.");
        f.tag("x/2.wav", "Twin", "Take");
        f.tag("x/3.wav", "Twin", "Take");
        let (body, entries) = f
            .import(
                "#EXTM3U\n\
                 #EXTINF:0 group=\"a, b\",AC/DC - TNT\n\
                 #EXTVLCOPT:network-caching=1000\n\
                 http://host/stream/9.mp3?id=1\n\
                 #EXTINF:215,AC/DC - TNT\n\
                 live.mp3\n\
                 #EXTINF:0,Twin - Take\n\
                 take.mp3\n\
                 #EXTINF:0,Take\n\
                 other.mp3\n",
            )
            .await;
        assert_eq!(entries, ["x/1.wav"]);
        assert_eq!(body["unmatched_entries"], json!(["live.mp3", "take.mp3", "other.mp3"]));
    }

    #[tokio::test]
    async fn m3u8_lists_at_most_200_unmatched_entries() {
        let f = Fixture::new(&["a.wav"]).await;
        let content: String = (0..250).map(|i| format!("none/{i}.mp3\n")).collect();
        let (body, _) = f.import(&content).await;
        assert_eq!(body["unmatched"], 250);
        assert_eq!(body["unmatched_entries"].as_array().unwrap().len(), 200);
    }

    #[tokio::test]
    async fn failed_import_leaves_no_half_playlist_and_no_database_text() {
        let f = Fixture::new(&["a.wav"]).await;
        f.sql("DROP TABLE playlist_tracks", []);
        let (status, body) = f
            .call("POST", "/playlists/import-m3u8", json!({ "name": "Mix", "content": "a.wav" }))
            .await;
        assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
        assert_eq!(body, json!({ "error": "internal_error" }));
        let left: i64 = f
            .state
            .db
            .with_conn(|c| c.query_row("SELECT COUNT(*) FROM playlists", [], |r| r.get(0)))
            .unwrap();
        assert_eq!(left, 0);
        assert!(f.music.path().join("a.wav").is_file());
    }

    #[test]
    fn a_long_extinf_line_is_read_in_few_ways() {
        let info = parse_extinf(&format!("#EXTINF:1,{}", "a - ".repeat(100_000))).unwrap();
        assert_eq!(info.display.chars().count(), MAX_EXTINF_CHARS);
        assert_eq!(info.names().len(), MAX_EXTINF_SEPARATORS);
        // Real names, with a dash in both of them.
        let info = parse_extinf("#EXTINF:1,Jay - Z - Dirt - Live").unwrap();
        assert!(info.names().contains(&("jayz".to_string(), "dirtlive".to_string())));
    }

    #[tokio::test]
    async fn imported_playlists_need_a_usable_name() {
        let f = Fixture::new(&["a.wav"]).await;
        for (name, status) in [
            (" ".to_string(), StatusCode::BAD_REQUEST),
            ("x".repeat(121), StatusCode::BAD_REQUEST),
            (format!(" {} ", "č".repeat(120)), StatusCode::CREATED),
        ] {
            let body = json!({ "name": name, "content": "a.wav" });
            assert_eq!(f.call("POST", "/playlists/import-m3u8", body).await.0, status, "{name}");
        }
    }
}
