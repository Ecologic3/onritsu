use crate::AppState;
use crate::artists::{Artists, may_be_several};
use crate::auth::{AuthUser, accessible_library_ids, user_can_access_library, user_can_write_library};
use crate::db::{Database, escape_like};
use crate::library::{
    CoverSlot, cleanup_orphaned_cover, cover_is_too_large, cover_lock, file_lock, file_version,
    library_available, now_unix, persist_cover, scan_library,
};
use crate::routes::internal_error;
use crate::routes::library::library_unavailable;
use crate::wanted;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use base64::Engine;
use image::codecs::jpeg::JpegEncoder;
use onritsu_core::{
    AudioFormat, MetadataError, TagField, TagUpdate, is_valid_year, read_track_metadata,
    write_track_tags,
};
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::PoisonError;

#[derive(Debug, Clone, Serialize)]
pub struct TrackDto {
    pub id: String,
    pub library_id: String,
    pub rel_path: String,
    pub file_size: i64,
    pub format: String,
    pub duration_ms: i64,
    pub bitrate_kbps: Option<i64>,
    pub sample_rate: Option<i64>,
    pub channels: Option<i64>,
    pub title: String,
    pub artist: String,
    /// Only there when it is more than one.
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub artists: Vec<String>,
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub track_number: Option<i64>,
    pub disc_number: Option<i64>,
    pub year: Option<i64>,
    pub genre: Option<String>,
    pub has_cover: bool,
    pub cover_hash: Option<String>,
    pub public_cover_url: Option<String>,
    pub replay_gain_db: Option<f64>,
    pub created_at: i64,
    pub is_favorite: bool,
    pub play_count: i64,
}

#[derive(Deserialize)]
pub struct TrackQuery {
    pub library_id: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_artist: Option<String>,
    pub no_album: Option<bool>,
    pub folder: Option<String>,
    pub q: Option<String>,
    pub favorites: Option<bool>,
    pub limit: Option<i64>,
    pub offset: Option<i64>,
}

#[derive(Serialize)]
pub struct ArtistSummary {
    pub name: String,
    pub track_count: i64,
    pub album_count: i64,
    pub cover_track_id: Option<String>,
    pub cover_hash: Option<String>,
}

#[derive(Serialize)]
pub struct AlbumSummary {
    pub name: String,
    pub artist: String,
    pub year: Option<i64>,
    pub track_count: i64,
    pub total_duration_ms: i64,
    pub cover_track_id: Option<String>,
    pub cover_hash: Option<String>,
    pub is_singles: bool,
}

#[derive(Deserialize)]
pub struct FolderQuery {
    pub library_id: Option<String>,
    pub path: Option<String>,
}

#[derive(Serialize)]
pub struct FolderEntry {
    pub name: String,
    pub path: String,
    pub track_count: i64,
}

pub fn row_to_track_with_user(r: &rusqlite::Row<'_>) -> rusqlite::Result<TrackDto> {
    let cover_hash: Option<String> = r.get(17)?;
    Ok(TrackDto {
        id: r.get(0)?,
        library_id: r.get(1)?,
        rel_path: r.get(2)?,
        file_size: r.get(3)?,
        format: r.get(4)?,
        duration_ms: r.get(5)?,
        bitrate_kbps: r.get(6)?,
        sample_rate: r.get(7)?,
        channels: r.get(8)?,
        title: r.get(9)?,
        artist: r.get(10)?,
        artists: Vec::new(),
        album_artist: r.get(11)?,
        album: r.get(12)?,
        track_number: r.get(13)?,
        disc_number: r.get(14)?,
        year: r.get(15)?,
        genre: r.get(16)?,
        has_cover: cover_hash.is_some(),
        cover_hash,
        replay_gain_db: r.get(18)?,
        created_at: r.get(19)?,
        is_favorite: r.get::<_, i64>(20)? != 0,
        play_count: r.get(21)?,
        public_cover_url: r.get(22)?,
    })
}

/// Names the artists of songs that have more than one.
pub fn add_artists(state: &AppState, user: &AuthUser, tracks: &mut [TrackDto]) -> rusqlite::Result<()> {
    if !tracks.iter().any(|track| may_be_several(&track.artist)) {
        return Ok(());
    }
    let library_ids = accessible_library_ids(&state.db, user)?;
    let artists = state.db.with_conn(|c| Artists::of_libraries(c, &library_ids))?;
    for track in tracks {
        if artists.keys_of(&track.artist).len() > 1 {
            track.artists = artists.names_of(&track.artist);
        }
    }
    Ok(())
}

const TRACK_SELECT_USER: &str = "
    SELECT t.id, t.library_id, t.rel_path, t.file_size, t.format, t.duration_ms,
           t.bitrate_kbps, t.sample_rate, t.channels, t.title, t.artist, t.album_artist,
           t.album, t.track_number, t.disc_number, t.year, t.genre, t.cover_hash,
           t.replay_gain_db, t.created_at,
           EXISTS(SELECT 1 FROM favorites f WHERE f.user_id = ? AND f.track_id = t.id) AS is_favorite,
           (SELECT COUNT(*) FROM play_events pe WHERE pe.user_id = ? AND pe.track_id = t.id AND pe.skipped = 0) AS play_count,
           t.public_cover_url
    FROM tracks t
";

pub fn in_clause(count: usize) -> String {
    vec!["?"; count].join(", ")
}

/// Bounds of all paths inside `folder`: `0` is the character after `/`.
fn folder_range(folder: &str) -> (String, String) {
    (format!("{folder}/"), format!("{folder}0"))
}

pub async fn list_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<TrackQuery>,
) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => return internal_error("library access lookup", err),
    };

    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({ "tracks": Vec::<TrackDto>::new(), "count": 0 })),
        )
            .into_response();
    }

    let limit = query.limit.unwrap_or(5000).clamp(1, 10000);
    let offset = query.offset.unwrap_or(0).max(0);

    let res = state.db.read(|c| {
        let mut sql = String::from(TRACK_SELECT_USER);
        let mut clauses: Vec<String> = Vec::new();
        let mut values: Vec<rusqlite::types::Value> =
            vec![user.id.clone().into(), user.id.clone().into()];
        // Songs an artist made alone come before the ones with others.
        let mut alone: Vec<String> = Vec::new();

        clauses.push("t.missing_since IS NULL".to_string());
        clauses.push(format!("t.library_id IN ({})", in_clause(allowed_libs.len())));
        for id in &allowed_libs {
            values.push(id.clone().into());
        }

        if let Some(lib_id) = query.library_id.filter(|s| !s.is_empty()) {
            clauses.push("t.library_id = ?".to_string());
            values.push(lib_id.into());
        }
        if let Some(artist) = query.artist.filter(|s| !s.is_empty()) {
            let artists = Artists::of_libraries(c, &allowed_libs)?;
            let names = artists.names_with(&artist);
            clauses.push(format!("t.artist IN ({})", in_clause(names.len())));
            alone.extend(names.iter().filter(|name| artists.keys_of(name).len() == 1).cloned());
            values.extend(names.into_iter().map(Into::into));
        }
        if let Some(album_artist) = query.album_artist.filter(|s| !s.is_empty()) {
            clauses.push("COALESCE(NULLIF(t.album_artist, ''), t.artist) = ?".to_string());
            values.push(album_artist.into());
        }
        if query.no_album == Some(true) {
            clauses.push("(t.album IS NULL OR TRIM(t.album) = '')".to_string());
        } else if let Some(album) = query.album.filter(|s| !s.is_empty()) {
            clauses.push("t.album = ?".to_string());
            values.push(album.into());
        }
        if let Some(folder) = query.folder.as_deref().map(|s| s.trim_matches('/')).filter(|s| !s.is_empty()) {
            let (from, to) = folder_range(folder);
            clauses.push("t.rel_path > ? AND t.rel_path < ?".to_string());
            values.push(from.into());
            values.push(to.into());
        }
        if query.favorites == Some(true) {
            clauses.push("EXISTS(SELECT 1 FROM favorites f2 WHERE f2.user_id = ? AND f2.track_id = t.id)".to_string());
            values.push(user.id.clone().into());
        }
        if let Some(q) = query.q.filter(|s| !s.trim().is_empty()) {
            let pattern = format!("%{}%", escape_like(q.trim()));
            clauses.push(
                "(t.title LIKE ? ESCAPE '\\' OR t.artist LIKE ? ESCAPE '\\' OR COALESCE(t.album, '') LIKE ? ESCAPE '\\' OR t.rel_path LIKE ? ESCAPE '\\')"
                    .to_string(),
            );
            for _ in 0..4 {
                values.push(pattern.clone().into());
            }
        }

        sql.push_str(" WHERE ");
        sql.push_str(&clauses.join(" AND "));
        sql.push_str(" ORDER BY ");
        if !alone.is_empty() {
            sql.push_str(&format!("t.artist IN ({}) DESC, ", in_clause(alone.len())));
            values.extend(alone.into_iter().map(Into::into));
        }
        sql.push_str(
            "          t.artist COLLATE NOCASE ASC,
                       COALESCE(t.album, '') COLLATE NOCASE ASC,
                       COALESCE(t.disc_number, 0) ASC,
                       COALESCE(t.track_number, 0) ASC,
                       t.title COLLATE NOCASE ASC,
                       t.id ASC
              LIMIT ? OFFSET ?",
        );
        values.push(limit.into());
        values.push(offset.into());

        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(values), row_to_track_with_user)?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    }).await;
    let res = res.and_then(|mut tracks| add_artists(&state, &user, &mut tracks).map(|()| tracks));

    match res {
        Ok(tracks) => (
            StatusCode::OK,
            Json(serde_json::json!({ "tracks": tracks, "count": tracks.len() })),
        )
            .into_response(),
        Err(err) => internal_error("track query", err),
    }
}

pub async fn get_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ?");
        let track = c
            .query_row(&sql, params![user.id, user.id, id], row_to_track_with_user)
            .optional()?;
        let missing: Option<bool> = c
            .query_row("SELECT missing_since IS NOT NULL FROM tracks WHERE id = ?", [&id], |r| r.get(0))
            .optional()?;
        Ok(track.zip(missing))
    });

    match res {
        Ok(Some((track, missing))) => {
            if !user_can_access_library(&state.db, &user, &track.library_id).unwrap_or(false) {
                return (
                    StatusCode::NOT_FOUND,
                    Json(serde_json::json!({ "error": "track_not_found" })),
                )
                    .into_response();
            }
            // Tells clients with an offline copy that the track may come back.
            if missing {
                return (
                    StatusCode::NOT_FOUND,
                    Json(serde_json::json!({ "error": "audio_file_missing" })),
                )
                    .into_response();
            }
            track_response(&state, &user, track)
        }
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "track_not_found" })),
        )
            .into_response(),
        Err(err) => internal_error("track query", err),
    }
}

fn track_response(state: &AppState, user: &AuthUser, mut track: TrackDto) -> Response {
    match add_artists(state, user, std::slice::from_mut(&mut track)) {
        Ok(()) => (StatusCode::OK, Json(track)).into_response(),
        Err(err) => internal_error("track query", err),
    }
}

struct EditTarget {
    library_id: String,
    root_path: PathBuf,
    abs_path: PathBuf,
}

struct KnownFile {
    size: i64,
    mtime: i64,
    rel_path: String,
    title: String,
    artist: String,
    cover_hash: Option<String>,
}

/// Checks that the file at the path of a track still is the one that the database describes, so that
/// an edit or a deletion never hits another song. Returns the hash of its cover. Hold the
/// [`file_lock`] while calling this and until the change is stored.
fn check_unchanged(db: &Database, track_id: &str, target: &EditTarget) -> anyhow::Result<Option<String>> {
    let known = db.with_conn(|c| {
        c.query_row(
            "SELECT file_size, mtime, rel_path, title, artist, cover_hash FROM tracks
             WHERE id = ?1 AND missing_since IS NULL",
            params![track_id],
            |r| {
                Ok(KnownFile {
                    size: r.get(0)?,
                    mtime: r.get(1)?,
                    rel_path: r.get(2)?,
                    title: r.get(3)?,
                    artist: r.get(4)?,
                    cover_hash: r.get(5)?,
                })
            },
        )
        .optional()
    })?;
    let known = match (known, std::fs::metadata(&target.abs_path)) {
        (Some(known), Ok(meta))
            if (known.size, known.mtime) == file_version(&meta)
                && target.root_path.join(&known.rel_path) == target.abs_path =>
        {
            known
        }
        (_, Err(err)) if err.kind() != std::io::ErrorKind::NotFound => return Err(MetadataError::Io(err).into()),
        _ => return Err(MetadataError::FileChanged.into()),
    };
    // Two songs of the same size and date can still trade places. A scan does not see that either,
    // so it has to read them again.
    if let Ok(meta) = read_track_metadata(&target.abs_path)
        && (meta.title != known.title || meta.artist != known.artist)
    {
        db.with_conn(|c| {
            c.execute(
                "UPDATE tracks SET mtime = ?1 WHERE library_id = ?2 AND file_size = ?3 AND mtime = ?4",
                params![-now_unix(), target.library_id, known.size, known.mtime],
            )
        })?;
        return Err(MetadataError::FileChanged.into());
    }
    Ok(known.cover_hash)
}

/// Answer for a file that is not what the database says. The scan brings the two together again.
fn file_changed(state: &AppState, library_id: String) -> Response {
    let (db, cache_dir) = (state.db.clone(), state.config.cache_dir());
    tokio::task::spawn_blocking(move || {
        if let Err(err) = scan_library(&db, &cache_dir, &library_id) {
            tracing::warn!("Scan after a file changed failed: {err}");
        }
    });
    (StatusCode::CONFLICT, Json(serde_json::json!({ "error": "file_changed" }))).into_response()
}

fn is_file_changed(err: &anyhow::Error) -> bool {
    matches!(err.downcast_ref(), Some(MetadataError::FileChanged))
}

/// Finds a visible track and checks that `user` may change its file.
async fn find_edit_target(state: &AppState, user: &AuthUser, id: &str) -> Result<EditTarget, Response> {
    let found = state
        .db
        .with_conn(|c| {
            c.query_row(
                "SELECT t.library_id, l.root_path, t.rel_path
                 FROM tracks t JOIN libraries l ON l.id = t.library_id
                 WHERE t.id = ?1 AND t.missing_since IS NULL",
                params![id],
                |r| {
                    let root_path = PathBuf::from(r.get::<_, String>(1)?);
                    Ok(EditTarget {
                        library_id: r.get(0)?,
                        abs_path: root_path.join(r.get::<_, String>(2)?),
                        root_path,
                    })
                },
            )
            .optional()
        })
        .map_err(|err| internal_error("track lookup", err))?;

    let Some(target) = found else {
        return Err((
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "track_not_found" })),
        )
            .into_response());
    };
    if !user_can_write_library(&state.db, user, &target.library_id).unwrap_or(false) {
        return Err((
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "forbidden" })),
        )
            .into_response());
    }

    let db = state.db.clone();
    let (library_id, root) = (target.library_id.clone(), target.root_path.clone());
    let available = tokio::task::spawn_blocking(move || library_available(&db, &library_id, &root))
        .await
        .unwrap_or(false);
    if !available {
        return Err(library_unavailable());
    }
    Ok(target)
}

#[derive(Deserialize)]
pub struct PatchTrackRequest {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub track_number: Option<u32>,
    pub disc_number: Option<u32>,
    pub year: Option<u32>,
    pub genre: Option<String>,
    pub clear_fields: Option<Vec<String>>,
    pub cover_base64: Option<String>,
    pub cover_mime: Option<String>,
    pub clear_cover: Option<bool>,
}

fn bad_request(error: &str) -> Response {
    (StatusCode::BAD_REQUEST, Json(serde_json::json!({ "error": error }))).into_response()
}

/// Reads a cover from a request. MP4 files cannot hold WebP pictures, so for them it becomes a JPEG.
fn decode_cover(b64: &str, for_mp4: bool) -> Result<(Vec<u8>, String), Response> {
    let stripped = b64.split_once(',').map(|(_, d)| d).unwrap_or(b64);
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(stripped.trim())
        .map_err(|_| bad_request("invalid_cover_base64"))?;
    let mime = match image::guess_format(&bytes) {
        Ok(image::ImageFormat::Png) => "image/png",
        Ok(image::ImageFormat::Jpeg) => "image/jpeg",
        Ok(image::ImageFormat::WebP) => "image/webp",
        Ok(_) => return Err(bad_request("unsupported_cover_format")),
        Err(_) => return Err(bad_request("invalid_cover_image")),
    };
    if cover_is_too_large(&bytes) {
        return Err(bad_request("cover_too_large"));
    }
    let _slot = CoverSlot::acquire();
    let Ok(img) = image::load_from_memory(&bytes) else {
        return Err(bad_request("invalid_cover_image"));
    };
    if for_mp4 && mime == "image/webp" {
        let mut jpeg = Vec::new();
        return JpegEncoder::new_with_quality(&mut jpeg, 90)
            .encode_image(&img.to_rgb8())
            .map(|()| (jpeg, "image/jpeg".to_string()))
            .map_err(|err| internal_error("cover conversion", err));
    }
    Ok((bytes, mime.to_string()))
}

pub async fn patch_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PatchTrackRequest>,
) -> Response {
    let target = match find_edit_target(&state, &user, &id).await {
        Ok(t) => t,
        Err(res) => return res,
    };

    let mut clear = Vec::new();
    for name in body.clear_fields.unwrap_or_default() {
        match TagField::from_name(&name) {
            Some(field) => clear.push(field),
            None => return bad_request("invalid_clear_field"),
        }
    }
    if body.year.is_some_and(|year| !is_valid_year(year)) {
        return bad_request("invalid_year");
    }
    let for_mp4 = AudioFormat::from_path(&target.abs_path) == Some(AudioFormat::M4a);
    let cover = match body.cover_base64.filter(|s| !s.trim().is_empty()) {
        Some(b64) => match tokio::task::spawn_blocking(move || decode_cover(&b64, for_mp4)).await {
            Ok(Ok(cover)) => Some(cover),
            Ok(Err(res)) => return res,
            Err(err) => return internal_error("cover decoding", err),
        },
        None => None,
    };

    let update = TagUpdate {
        title: body.title,
        artist: body.artist,
        album_artist: body.album_artist,
        album: body.album,
        track_number: body.track_number,
        disc_number: body.disc_number,
        year: body.year,
        genre: body.genre,
        cover,
        clear_cover: body.clear_cover.unwrap_or(false),
        clear,
    };

    let has_any_change = update.title.is_some()
        || update.artist.is_some()
        || update.album_artist.is_some()
        || update.album.is_some()
        || update.track_number.is_some()
        || update.disc_number.is_some()
        || update.year.is_some()
        || update.genre.is_some()
        || update.cover.is_some()
        || update.clear_cover
        || !update.clear.is_empty();

    if !has_any_change {
        let current = state.db.with_conn(|c| {
            let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ?");
            c.query_row(&sql, params![user.id, user.id, id], row_to_track_with_user)
        });
        return match current {
            Ok(track) => track_response(&state, &user, track),
            Err(err) => internal_error("track query", err),
        };
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let library_id = target.library_id.clone();
    let user_id = user.id.clone();
    let res = tokio::task::spawn_blocking(move || apply_tag_edit(&db, &cache_dir, &user_id, &id, &target, &update))
        .await;

    match res {
        Ok(Ok(updated)) => track_response(&state, &user, updated),
        Ok(Err(err)) if is_file_changed(&err) => file_changed(&state, library_id),
        Ok(Err(err)) => tag_edit_error(&err),
        Err(err) => internal_error("tag edit", err),
    }
}

/// Changes a file while the database says that it does not know it, so that the next scan reads the
/// file again if the server dies before the result is stored.
fn with_unknown_version(
    db: &Database,
    track_id: &str,
    change: impl FnOnce() -> Result<(), MetadataError>,
) -> anyhow::Result<()> {
    let known: i64 =
        db.with_conn(|c| c.query_row("SELECT mtime FROM tracks WHERE id = ?1", params![track_id], |r| r.get(0)))?;
    // No file has a time before 1970 here, see `file_version`.
    let unknown = -now_unix();
    let set_mtime = |from: i64, to: i64| {
        db.with_conn(|c| {
            c.execute("UPDATE tracks SET mtime = ?1 WHERE id = ?2 AND mtime = ?3", params![to, track_id, from])
        })
    };
    set_mtime(known, unknown)?;
    if let Err(err) = change() {
        set_mtime(unknown, known)?;
        return Err(err.into());
    }
    Ok(())
}

fn apply_tag_edit(
    db: &Database,
    cache_dir: &std::path::Path,
    user_id: &str,
    track_id: &str,
    target: &EditTarget,
    update: &TagUpdate,
) -> anyhow::Result<TrackDto> {
    let lock = file_lock(&target.abs_path);
    let mut own_write = lock.lock().unwrap_or_else(PoisonError::into_inner);
    let old_cover = check_unchanged(db, track_id, target)?;
    if own_write.is_unsettled(&std::fs::metadata(&target.abs_path)?) {
        return Err(MetadataError::FileChanged.into());
    }
    with_unknown_version(db, track_id, || write_track_tags(&target.abs_path, update))?;
    let fs_meta = std::fs::metadata(&target.abs_path)?;
    own_write.remember(&fs_meta);
    let (file_size, mtime) = file_version(&fs_meta);
    let meta = read_track_metadata(&target.abs_path)?;

    let covers = cover_lock(cache_dir);
    let cover_guard = covers.read().unwrap_or_else(PoisonError::into_inner);
    let cover_hash = match meta.cover {
        Some(ref cover) => persist_cover(cache_dir, cover)?,
        None => None,
    };
    let dto = db.with_tx(|tx| {
        tx.execute(
            "UPDATE tracks SET
                file_size = ?1, mtime = ?2, title = ?3, artist = ?4,
                album_artist = ?5, album = ?6, track_number = ?7, disc_number = ?8,
                year = ?9, genre = ?10,
                public_cover_url = CASE WHEN cover_hash IS ?11 THEN public_cover_url END,
                cover_hash = ?11, updated_at = ?12
             WHERE id = ?13",
            params![
                file_size,
                mtime,
                meta.title,
                meta.artist,
                meta.album_artist,
                meta.album,
                meta.track_number.map(i64::from),
                meta.disc_number.map(i64::from),
                meta.year.map(i64::from),
                meta.genre,
                cover_hash,
                now_unix(),
                track_id,
            ],
        )?;
        tx.execute("DELETE FROM lyrics_cache WHERE track_id = ?1", params![track_id])?;
        let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ?");
        tx.query_row(&sql, params![user_id, user_id, track_id], row_to_track_with_user)
    })?;
    drop(cover_guard);

    if let Some(ref old_hash) = old_cover
        && cover_hash.as_ref() != Some(old_hash)
    {
        cleanup_orphaned_cover(db, cache_dir, old_hash);
    }
    wanted::fill(db, track_id);
    Ok(dto)
}

fn tag_edit_error(err: &anyhow::Error) -> Response {
    let (status, error) = match err.downcast_ref::<MetadataError>() {
        Some(MetadataError::UnsupportedFormat(_)) => {
            (StatusCode::UNPROCESSABLE_ENTITY, "tags_not_supported_for_format")
        }
        Some(MetadataError::FragmentedMp4) => (StatusCode::UNPROCESSABLE_ENTITY, "fragmented_mp4"),
        Some(MetadataError::MdtaTags) => (StatusCode::UNPROCESSABLE_ENTITY, "mdta_tags"),
        Some(MetadataError::Io(io))
            if matches!(
                io.kind(),
                std::io::ErrorKind::PermissionDenied | std::io::ErrorKind::ReadOnlyFilesystem
            ) =>
        {
            (StatusCode::CONFLICT, "audio_file_read_only")
        }
        Some(err) if err.is_unsupported_picture() => {
            (StatusCode::UNPROCESSABLE_ENTITY, "cover_not_supported_for_format")
        }
        Some(err) if err.is_io() => (StatusCode::INTERNAL_SERVER_ERROR, "tag_write_failed"),
        Some(_) => (StatusCode::UNPROCESSABLE_ENTITY, "tags_not_writable"),
        None => return internal_error("tag edit", err),
    };
    tracing::warn!("Tag edit failed: {err}");
    (status, Json(serde_json::json!({ "error": error }))).into_response()
}

pub async fn delete_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Response {
    let target = match find_edit_target(&state, &user, &id).await {
        Ok(t) => t,
        Err(res) => return res,
    };

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let library_id = target.library_id.clone();
    let res = tokio::task::spawn_blocking(move || -> anyhow::Result<()> {
        let lock = file_lock(&target.abs_path);
        let _guard = lock.lock().unwrap_or_else(PoisonError::into_inner);
        let cover_hash = check_unchanged(&db, &id, &target)?;
        std::fs::remove_file(&target.abs_path).map_err(|err| {
            tracing::error!("Failed deleting audio file '{}': {err}", target.abs_path.display());
            MetadataError::Io(err)
        })?;
        db.with_conn(|c| c.execute("DELETE FROM tracks WHERE id = ?1", params![id]))?;
        if let Some(hash) = cover_hash {
            cleanup_orphaned_cover(&db, &cache_dir, &hash);
        }
        Ok(())
    })
    .await;
    match res {
        Ok(Ok(())) => StatusCode::NO_CONTENT.into_response(),
        Ok(Err(err)) if is_file_changed(&err) => file_changed(&state, library_id),
        Ok(Err(err)) if err.is::<MetadataError>() => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": "file_delete_failed" })),
        )
            .into_response(),
        Ok(Err(err)) => internal_error("track deletion", err),
        Err(err) => internal_error("track deletion", err),
    }
}

/// The track that shows its cover for a whole group: the first one that has a cover.
const FIRST_COVER: &str = "json_group_array(id ORDER BY artist COLLATE NOCASE, COALESCE(album, '') COLLATE NOCASE,
    COALESCE(disc_number, 0), COALESCE(track_number, 0), title COLLATE NOCASE, id)
    FILTER (WHERE cover_hash IS NOT NULL) ->> 0";

#[derive(Default)]
struct ArtistSongs {
    count: i64,
    albums: HashSet<String>,
    /// Covers of songs with other artists only count when there is no other.
    own_cover: Option<(String, String)>,
    shared_cover: Option<(String, String)>,
}

pub async fn list_artists(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => return internal_error("library access lookup", err),
    };
    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({ "artists": Vec::<ArtistSummary>::new() })),
        )
            .into_response();
    }

    let res = state.db.read(|c| {
        let artists = Artists::of_libraries(c, &allowed_libs)?;
        let sql = format!(
            "SELECT artist, COALESCE(album, ''), id, cover_hash FROM tracks
             WHERE missing_since IS NULL AND library_id IN ({})
             ORDER BY artist COLLATE NOCASE, COALESCE(album, '') COLLATE NOCASE, COALESCE(disc_number, 0),
                      COALESCE(track_number, 0), title COLLATE NOCASE, id",
            in_clause(allowed_libs.len())
        );
        let mut stmt = c.prepare(&sql)?;
        let mut rows = stmt.query(params_from_iter(&allowed_libs))?;
        let mut found: HashMap<String, ArtistSongs> = HashMap::new();
        while let Some(r) = rows.next()? {
            let (name, album): (String, String) = (r.get(0)?, r.get(1)?);
            let cover_hash: Option<String> = r.get(3)?;
            let cover = Some(r.get::<_, String>(2)?).zip(cover_hash);
            let keys = artists.keys_of(&name);
            for key in keys {
                let songs = found.entry(key.clone()).or_default();
                songs.count += 1;
                if !album.is_empty() {
                    songs.albums.insert(album.clone());
                }
                let place = if keys.len() == 1 { &mut songs.own_cover } else { &mut songs.shared_cover };
                if place.is_none() {
                    place.clone_from(&cover);
                }
            }
        }
        let mut list: Vec<ArtistSummary> = found
            .into_iter()
            .map(|(key, songs)| {
                let (cover_track_id, cover_hash) = songs.own_cover.or(songs.shared_cover).unzip();
                ArtistSummary {
                    name: artists.name_of(&key).to_string(),
                    track_count: songs.count,
                    album_count: songs.albums.len() as i64,
                    cover_track_id,
                    cover_hash,
                }
            })
            .collect();
        list.sort_by_cached_key(|artist| (artist.name.to_ascii_lowercase(), artist.name.clone()));
        Ok(list)
    }).await;

    match res {
        Ok(artists) => (StatusCode::OK, Json(serde_json::json!({ "artists": artists }))).into_response(),
        Err(err) => internal_error("track query", err),
    }
}

pub async fn list_albums(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => return internal_error("library access lookup", err),
    };
    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({ "albums": Vec::<AlbumSummary>::new() })),
        )
            .into_response();
    }

    let res = state.db.read(|c| {
        let sql = format!(
            "SELECT a.album_name, a.display_artist, a.year, a.track_count, a.total_duration_ms,
                    a.cover_track_id, a.is_singles, c.cover_hash
             FROM (
                 SELECT COALESCE(NULLIF(TRIM(album), ''), 'Singles') AS album_name,
                        COALESCE(NULLIF(album_artist, ''), artist) AS display_artist,
                        MAX(year) AS year,
                        COUNT(*) AS track_count,
                        SUM(duration_ms) AS total_duration_ms,
                        {FIRST_COVER} AS cover_track_id,
                        CASE WHEN album IS NULL OR TRIM(album) = '' THEN 1 ELSE 0 END AS is_singles
                 FROM tracks
                 WHERE missing_since IS NULL AND library_id IN ({})
                 GROUP BY album_name, display_artist, is_singles
             ) a
             LEFT JOIN tracks c ON c.id = a.cover_track_id
             ORDER BY a.album_name COLLATE NOCASE ASC, a.display_artist COLLATE NOCASE ASC, a.is_singles ASC",
            in_clause(allowed_libs.len())
        );
        let values: Vec<rusqlite::types::Value> = allowed_libs.into_iter().map(Into::into).collect();
        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(values), |r| {
            Ok(AlbumSummary {
                name: r.get(0)?,
                artist: r.get(1)?,
                year: r.get(2)?,
                track_count: r.get(3)?,
                total_duration_ms: r.get(4)?,
                cover_track_id: r.get(5)?,
                is_singles: r.get::<_, i64>(6)? != 0,
                cover_hash: r.get(7)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    }).await;

    match res {
        Ok(albums) => (StatusCode::OK, Json(serde_json::json!({ "albums": albums }))).into_response(),
        Err(err) => internal_error("track query", err),
    }
}

pub async fn list_folders(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<FolderQuery>,
) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => return internal_error("library access lookup", err),
    };

    let current = query
        .path
        .unwrap_or_default()
        .trim_matches('/')
        .to_string();

    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({
                "path": current,
                "folders": Vec::<FolderEntry>::new(),
                "tracks": Vec::<TrackDto>::new(),
            })),
        )
            .into_response();
    }

    let res = state.db.read(|c| {
        let mut scope = format!(
            "t.missing_since IS NULL AND t.library_id IN ({})",
            in_clause(allowed_libs.len())
        );
        let mut scope_values: Vec<rusqlite::types::Value> =
            allowed_libs.into_iter().map(Into::into).collect();
        if let Some(lib_id) = query.library_id.filter(|s| !s.is_empty()) {
            scope.push_str(" AND t.library_id = ?");
            scope_values.push(lib_id.into());
        }
        let prefix = if current.is_empty() {
            String::new()
        } else {
            let (from, to) = folder_range(&current);
            scope.push_str(" AND t.rel_path > ? AND t.rel_path < ?");
            scope_values.push(from.clone().into());
            scope_values.push(to.into());
            from
        };
        // Everything after the current folder, without loading the tracks of its subfolders.
        let rest = "substr(t.rel_path, length(?) + 1)";

        let mut values: Vec<rusqlite::types::Value> = vec![prefix.clone().into()];
        values.extend(scope_values.iter().cloned());
        let mut stmt = c.prepare(&format!(
            "SELECT substr(rest, 1, instr(rest, '/') - 1) AS name, COUNT(*)
             FROM (SELECT {rest} AS rest FROM tracks t WHERE {scope})
             WHERE instr(rest, '/') > 0
             GROUP BY name
             ORDER BY name COLLATE NOCASE ASC, name ASC"
        ))?;
        let folders = stmt
            .query_map(params_from_iter(values), |r| {
                let name: String = r.get(0)?;
                Ok(FolderEntry {
                    path: format!("{prefix}{name}"),
                    name,
                    track_count: r.get(1)?,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;

        let mut values: Vec<rusqlite::types::Value> =
            vec![user.id.clone().into(), user.id.clone().into()];
        values.extend(scope_values);
        values.push(prefix.clone().into());
        let mut stmt = c.prepare(&format!(
            "{TRACK_SELECT_USER} WHERE {scope} AND instr({rest}, '/') = 0
             ORDER BY t.rel_path COLLATE NOCASE ASC"
        ))?;
        let tracks = stmt
            .query_map(params_from_iter(values), row_to_track_with_user)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok((folders, tracks))
    }).await;
    let res = res.and_then(|(folders, mut tracks)| {
        add_artists(&state, &user, &mut tracks)?;
        Ok((folders, tracks))
    });

    match res {
        Ok((folders, tracks)) => (
            StatusCode::OK,
            Json(serde_json::json!({
                "path": current,
                "folders": folders,
                "tracks": tracks,
            })),
        )
            .into_response(),
        Err(err) => internal_error("folder query", err),
    }
}

#[cfg(test)]
mod tests {
    use super::with_unknown_version;
    use crate::library::{create_library, file_version, scan_library};
    use crate::tests::{
        json_body, minimal_wav_bytes, register_member, send, set_age, setup_owner_bearer, test_state,
    };
    use crate::{AppState, build_app};
    use axum::Router;
    use axum::http::StatusCode;
    use base64::Engine;
    use onritsu_core::{MetadataError, TagUpdate, read_track_metadata, write_track_tags};
    use rusqlite::params;
    use serde_json::{Value, json};
    use std::io::Cursor;
    use std::path::Path;
    use std::time::{Duration, Instant, UNIX_EPOCH};
    use tempfile::{TempDir, tempdir};

    struct Server {
        _data: TempDir,
        music: TempDir,
        state: AppState,
        app: Router,
        token: String,
        library: String,
    }

    /// Starts with a scanned library that holds `files`, copied from the test fixtures.
    async fn server_with(files: &[(&str, &str)]) -> Server {
        let (data, state) = test_state();
        let app = build_app(state.clone());
        let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
        let music = tempdir().unwrap();
        for (fixture, path) in files {
            let path = music.path().join(path);
            std::fs::create_dir_all(path.parent().unwrap()).unwrap();
            if *fixture == "wav" {
                std::fs::write(&path, minimal_wav_bytes()).unwrap();
            } else {
                let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("../core/tests/fixtures");
                std::fs::copy(fixtures.join(fixture), &path).unwrap();
            }
            set_age(&path, 3600);
        }
        let library = create_library(&state.db, "Music", music.path(), None, true).unwrap().id;
        scan_library(&state.db, &state.config.cache_dir(), &library).unwrap();
        Server {
            _data: data,
            music,
            state,
            app,
            token,
            library,
        }
    }

    impl Server {
        async fn call(&self, method: &str, uri: &str, body: Option<Value>) -> (StatusCode, Value) {
            self.call_as(&self.token, method, uri, body).await
        }

        async fn call_as(&self, token: &str, method: &str, uri: &str, body: Option<Value>) -> (StatusCode, Value) {
            let uri = format!("/api/v1{uri}");
            let res = send(&self.app, method, &uri, Some(token), None, body).await;
            let status = res.status();
            let json = if status == StatusCode::NO_CONTENT { Value::Null } else { json_body(res).await };
            (status, json)
        }

        async fn get(&self, uri: &str) -> Value {
            let (status, json) = self.call("GET", uri, None).await;
            assert_eq!(status, StatusCode::OK, "{uri}: {json}");
            json
        }

        fn track_id(&self, rel_path: &str) -> String {
            self.state
                .db
                .with_conn(|c| {
                    c.query_row("SELECT id FROM tracks WHERE rel_path = ?1", params![rel_path], |r| r.get(0))
                })
                .unwrap()
        }
    }

    fn paths(json: &Value) -> Vec<&str> {
        let tracks = json["tracks"].as_array().unwrap();
        tracks.iter().map(|t| t["rel_path"].as_str().unwrap()).collect()
    }

    fn png(size: u32) -> Vec<u8> {
        let mut seed = 1u32;
        let img = image::RgbImage::from_fn(size, size, |_, _| {
            image::Rgb(std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (seed >> 24) as u8
            }))
        });
        let mut out = Cursor::new(Vec::new());
        img.write_to(&mut out, image::ImageFormat::Png).unwrap();
        out.into_inner()
    }

    fn base64(bytes: &[u8]) -> String {
        base64::engine::general_purpose::STANDARD.encode(bytes)
    }

    #[tokio::test]
    async fn missing_tracks_are_hidden_everywhere() {
        let s = server_with(&[("tagged.flac", "Gone/a.flac"), ("wav", "b.wav")]).await;
        let id = s.track_id("Gone/a.flac");
        assert_eq!(s.get("/tracks").await["count"], 2);
        assert_eq!(s.get("/artists").await["artists"].as_array().unwrap().len(), 2);

        std::fs::remove_file(s.music.path().join("Gone/a.flac")).unwrap();
        scan_library(&s.state.db, &s.state.config.cache_dir(), &s.library).unwrap();
        assert_eq!(paths(&s.get("/tracks").await), ["b.wav"]);
        assert_eq!(s.get("/artists").await["artists"].as_array().unwrap().len(), 1);
        assert_eq!(s.get("/albums").await["albums"].as_array().unwrap().len(), 1);
        let root = s.get("/folders").await;
        assert_eq!((root["folders"].as_array().unwrap().len(), paths(&root)), (0, vec!["b.wav"]));
        assert_eq!(s.get("/libraries").await["libraries"][0]["track_count"], 1);

        let uri = format!("/tracks/{id}");
        for (method, body, error) in [
            ("GET", None, "audio_file_missing"),
            ("PATCH", Some(json!({ "title": "x" })), "track_not_found"),
            ("DELETE", None, "track_not_found"),
        ] {
            let (status, json) = s.call(method, &uri, body).await;
            assert_eq!((status, &json["error"]), (StatusCode::NOT_FOUND, &json!(error)), "{method}");
        }
        assert_eq!(s.track_id("Gone/a.flac"), id);
    }

    #[tokio::test]
    async fn a_song_with_several_artists_belongs_to_each() {
        let s = server_with(&[("wav", "a.wav"), ("wav", "b.wav"), ("wav", "c.wav")]).await;
        let set = |path: &str, artist: &str, album: &str, cover: &str| {
            let sql = "UPDATE tracks SET artist = ?2, album = ?3, cover_hash = ?4 WHERE rel_path = ?1";
            s.state.db.with_conn(|c| c.execute(sql, params![path, artist, album, cover])).unwrap();
        };
        set("a.wav", "Ado", "Kyogen", "own");
        set("b.wav", "ADO", "Kyogen", "own");
        set("c.wav", "A. Band & Ado", "Take Me", "both");

        let artists = s.get("/artists").await["artists"].clone();
        let rows: Vec<_> = artists.as_array().unwrap().iter().map(|a| (&a["name"], &a["track_count"], &a["album_count"], &a["cover_hash"])).collect();
        assert_eq!(rows, [
            (&json!("A. Band"), &json!(1), &json!(1), &json!("both")),
            (&json!("Ado"), &json!(3), &json!(2), &json!("own")),
        ]);
        assert_eq!(paths(&s.get("/tracks?artist=ado").await), ["a.wav", "b.wav", "c.wav"]);
        assert_eq!(paths(&s.get("/tracks?artist=ado&limit=1&offset=2").await), ["c.wav"]);
        assert_eq!(paths(&s.get("/tracks?artist=A.%20Band%20%26%20Ado").await), ["c.wav"]);
        assert_eq!(paths(&s.get("/tracks?artist=Nobody").await), Vec::<String>::new());

        let both = s.get(&format!("/tracks/{}", s.track_id("c.wav"))).await;
        assert_eq!((&both["artist"], &both["artists"]), (&json!("A. Band & Ado"), &json!(["A. Band", "Ado"])));
        assert_eq!(s.get(&format!("/tracks/{}", s.track_id("a.wav"))).await.get("artists"), None);
    }

    #[tokio::test]
    async fn pages_of_equal_tracks_neither_repeat_nor_skip() {
        let files: Vec<(&str, String)> = (0..9).map(|n| ("tagged.mp3", format!("{n}/same.mp3"))).collect();
        let files: Vec<(&str, &str)> = files.iter().map(|(f, p)| (*f, p.as_str())).collect();
        let s = server_with(&files).await;
        let mut seen = Vec::new();
        for offset in 0..9 {
            let page = s.get(&format!("/tracks?limit=1&offset={offset}")).await;
            seen.push(page["tracks"][0]["id"].as_str().unwrap().to_string());
        }
        assert!(seen.is_sorted() && seen.windows(2).all(|w| w[0] != w[1]), "{seen:?}");
    }

    // On Windows A_B and a_b are the same folder.
    #[cfg(not(windows))]
    #[tokio::test]
    async fn folders_match_names_exactly() {
        let s = server_with(&[
            ("wav", "100%/a.wav"),
            ("wav", "100x/b.wav"),
            ("wav", "a_b/c.wav"),
            ("wav", "a_b/Čaj/d.wav"),
            ("wav", "a_b/Čaj/e.wav"),
            ("wav", "axb/f.wav"),
            ("wav", "A_B/g.wav"),
            ("wav", "B/h.wav"),
            ("wav", "a_b0.wav"),
            ("wav", "a_b.wav"),
        ])
        .await;
        let root = s.get("/folders").await;
        let names: Vec<&str> =
            root["folders"].as_array().unwrap().iter().map(|f| f["name"].as_str().unwrap()).collect();
        assert_eq!(names, ["100%", "100x", "A_B", "a_b", "axb", "B"]);
        assert_eq!(root["folders"][3]["track_count"], 3);
        assert_eq!(paths(&root), ["a_b.wav", "a_b0.wav"]);

        let sub = s.get("/folders?path=a_b/").await;
        assert_eq!(sub["path"], "a_b");
        assert_eq!(sub["folders"], json!([{ "name": "Čaj", "path": "a_b/Čaj", "track_count": 2 }]));
        assert_eq!(paths(&sub), ["a_b/c.wav"]);
        assert_eq!(
            paths(&s.get("/folders?path=a_b/%C4%8Caj").await),
            ["a_b/Čaj/d.wav", "a_b/Čaj/e.wav"]
        );
        assert_eq!(paths(&s.get("/tracks?folder=100%25").await), ["100%/a.wav"]);
        assert_eq!(s.get("/tracks?folder=a_b").await["count"], 3);
    }

    #[tokio::test]
    async fn groups_show_the_cover_of_their_first_song_that_has_one() {
        let s = server_with(&[("wav", "a.wav"), ("wav", "b.wav"), ("wav", "c.wav"), ("wav", "d.wav")]).await;
        s.state
            .db
            .with_conn(|c| {
                for (path, album, disc, track, cover) in [
                    ("a.wav", "first", 1, 1, None),
                    ("b.wav", "first", 1, 2, Some("b")),
                    ("c.wav", "first", 2, 1, Some("c")),
                    ("d.wav", "Second", 1, 1, Some("d")),
                ] {
                    c.execute(
                        "UPDATE tracks SET artist = 'X', album = ?2, disc_number = ?3, track_number = ?4, cover_hash = ?5
                         WHERE rel_path = ?1",
                        params![path, album, disc, track, cover],
                    )?;
                }
                Ok(())
            })
            .unwrap();
        let artists = s.get("/artists").await["artists"].clone();
        assert_eq!((&artists[0]["cover_track_id"], &artists[0]["cover_hash"]), (&json!(s.track_id("b.wav")), &json!("b")));
        let albums = s.get("/albums").await["albums"].clone();
        assert_eq!((&albums[0]["name"], &albums[0]["cover_hash"]), (&json!("first"), &json!("b")));
        assert_eq!((&albums[1]["name"], &albums[1]["cover_hash"]), (&json!("Second"), &json!("d")));

        s.state.db.with_conn(|c| c.execute("UPDATE tracks SET cover_hash = NULL", [])).unwrap();
        assert_eq!(s.get("/artists").await["artists"][0]["cover_track_id"], Value::Null);
    }

    #[tokio::test]
    async fn tag_edit_clears_and_keeps_fields() {
        let s = server_with(&[("tagged.flac", "a.flac")]).await;
        let uri = format!("/tracks/{}", s.track_id("a.flac"));
        let filled = json!({
            "album": "Album", "album_artist": "Band", "track_number": 3, "disc_number": 1,
            "year": 1999, "genre": "Rock"
        });
        let (status, before) = s.call("PATCH", &uri, Some(filled.clone())).await;
        assert_eq!(status, StatusCode::OK, "{before}");
        for (field, value) in filled.as_object().unwrap() {
            assert_eq!(&before[field], value, "{field}");
        }

        let body = json!({
            "title": "Edited",
            "artist": null,
            "clear_fields": ["album", "album_artist", "track_number", "disc_number", "year", "genre"]
        });
        let (status, after) = s.call("PATCH", &uri, Some(body)).await;
        assert_eq!(status, StatusCode::OK, "{after}");
        assert_eq!(after["title"], "Edited");
        assert_eq!(after["artist"], before["artist"]);
        assert_eq!(after["cover_hash"], before["cover_hash"]);
        for field in ["album", "album_artist", "track_number", "disc_number", "year", "genre"] {
            assert_eq!(after[field], Value::Null, "{field}");
        }
        let on_disk = read_track_metadata(&s.music.path().join("a.flac")).unwrap();
        assert_eq!((on_disk.title.as_str(), on_disk.album, on_disk.year), ("Edited", None, None));

        let (status, json) = s.call("PATCH", &uri, Some(json!({ "clear_fields": ["lyrics"] }))).await;
        assert_eq!((status, &json["error"]), (StatusCode::BAD_REQUEST, &json!("invalid_clear_field")));
        let (status, json) = s.call("PATCH", &uri, Some(json!({ "clear_fields": null }))).await;
        assert_eq!((status, &json["title"]), (StatusCode::OK, &json!("Edited")));
    }

    #[tokio::test]
    async fn large_covers_are_stored_and_clearing_removes_them() {
        let s = server_with(&[("wav", "a.wav"), ("tagged.flac", "b.flac")]).await;
        let id = s.track_id("a.wav");
        let uri = format!("/tracks/{id}");
        let cover = png(1100);
        assert!(cover.len() > 3 * 1024 * 1024);
        let (status, edited) = s.call("PATCH", &uri, Some(json!({ "cover_base64": base64(&cover) }))).await;
        assert_eq!(status, StatusCode::OK, "{edited}");
        let hash = edited["cover_hash"].as_str().unwrap().to_string();

        // Artists and albums say which cover their track id stands for.
        for (list, name) in [("artists", "Unknown Artist"), ("albums", "Singles")] {
            let json = s.get(&format!("/{list}")).await;
            let entry = json[list]
                .as_array()
                .unwrap()
                .iter()
                .find(|e| e["name"] == name && e["artist"] != "Tester")
                .unwrap();
            assert_eq!((&entry["cover_track_id"], &entry["cover_hash"]), (&json!(id), &json!(hash)), "{list}");
        }

        let too_large = json!({ "cover_base64": "A".repeat(13 * 1024 * 1024) });
        let (status, json) = s.call("PATCH", &uri, Some(too_large)).await;
        assert_eq!((status, json), (StatusCode::PAYLOAD_TOO_LARGE, json!({ "error": "payload_too_large" })));
        let (status, json) = s.call("PATCH", &uri, Some(json!({ "cover_base64": "bm90IGFuIGltYWdl" }))).await;
        assert_eq!((status, &json["error"]), (StatusCode::BAD_REQUEST, &json!("invalid_cover_image")));

        let covers = s.state.config.cache_dir().join("covers");
        let cached = || {
            std::fs::read_dir(&covers)
                .unwrap()
                .filter(|e| e.as_ref().unwrap().file_name().to_string_lossy().contains(&hash))
                .count()
        };
        assert!(cached() > 0);
        let (status, cleared) = s.call("PATCH", &uri, Some(json!({ "clear_cover": true }))).await;
        assert_eq!((status, &cleared["cover_hash"]), (StatusCode::OK, &Value::Null));
        assert!(read_track_metadata(&s.music.path().join("a.wav")).unwrap().cover.is_none());
        assert_eq!(cached(), 0);
        let artists = s.get("/artists").await;
        let entry = artists["artists"].as_array().unwrap().iter().find(|e| e["name"] == "Unknown Artist").unwrap();
        assert_eq!((&entry["cover_track_id"], &entry["cover_hash"]), (&Value::Null, &Value::Null));
    }

    #[tokio::test]
    async fn edits_need_write_access_and_a_library_that_is_there() {
        let s = server_with(&[("tagged.mp3", "a.mp3"), ("audio.webm", "b.webm")]).await;
        let (member, member_id) = register_member(&s.app, &s.token, "neon").await;
        let uri = format!("/tracks/{}", s.track_id("a.mp3"));
        let edit = |title: &str| Some(json!({ "title": title }));
        for (method, body) in [("PATCH", edit("x")), ("DELETE", None)] {
            assert_eq!(s.call_as(&member, method, &uri, body).await.0, StatusCode::FORBIDDEN);
        }
        s.state
            .db
            .with_conn(|c| {
                c.execute(
                    "INSERT INTO library_members (library_id, user_id, permission) VALUES (?1, ?2, 'write')",
                    params![s.library, member_id],
                )
            })
            .unwrap();
        assert_eq!(s.call_as(&member, "PATCH", &uri, edit("Mine")).await.0, StatusCode::OK);

        let webm = format!("/tracks/{}", s.track_id("b.webm"));
        let (status, json) = s.call("PATCH", &webm, edit("x")).await;
        assert_eq!(status, StatusCode::UNPROCESSABLE_ENTITY);
        assert_eq!(json["error"], "tags_not_supported_for_format");

        // A lost drive must not turn a deletion or an edit into lost data.
        let away = s.music.path().with_extension("away");
        std::fs::rename(s.music.path(), &away).unwrap();
        for (method, body) in [("PATCH", edit("y")), ("DELETE", None)] {
            let (status, json) = s.call(method, &uri, body).await;
            assert_eq!((status, &json["error"]), (StatusCode::CONFLICT, &json!("library_unavailable")));
        }
        std::fs::rename(&away, s.music.path()).unwrap();
        assert_eq!(s.get(&uri).await["title"], "Mine");
        assert_eq!(s.call_as(&member, "DELETE", &uri, None).await.0, StatusCode::NO_CONTENT);
        assert!(!s.music.path().join("a.mp3").exists());
        assert_eq!(s.get("/tracks").await["count"], 1);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn edits_at_the_same_time_all_arrive() {
        let s = server_with(&[("tagged.flac", "a.flac")]).await;
        let uri = format!("/tracks/{}", s.track_id("a.flac"));
        for round in 0..5 {
            let value = |field: &str| format!("{field} {round}");
            let edit = |field: &'static str| s.call("PATCH", &uri, Some(json!({ field: value(field) })));
            let done = tokio::join!(edit("title"), edit("artist"), edit("album"), edit("genre"));
            for (status, json) in [done.0, done.1, done.2, done.3] {
                assert_eq!(status, StatusCode::OK, "{json}");
            }
            let track = s.get(&uri).await;
            for field in ["title", "artist", "album", "genre"] {
                assert_eq!(track[field], value(field));
            }
            let on_disk = read_track_metadata(&s.music.path().join("a.flac")).unwrap();
            assert_eq!((on_disk.title, on_disk.genre), (value("title"), Some(value("genre"))));
        }
    }

    #[tokio::test]
    async fn a_file_that_is_not_the_known_one_is_left_alone() {
        let s = server_with(&[("tagged.mp3", "a.mp3"), ("tagged.flac", "b.mp3")]).await;
        let (a, b) = (s.music.path().join("a.mp3"), s.music.path().join("b.mp3"));
        let songs = (std::fs::read(&a).unwrap(), std::fs::read(&b).unwrap());
        let ids = (s.track_id("a.mp3"), s.track_id("b.mp3"));
        let swap = || {
            let x = s.music.path().join("x");
            for (from, to) in [(&a, &x), (&b, &a), (&x, &b)] {
                std::fs::rename(from, to).unwrap();
            }
        };
        for (method, body) in [("DELETE", None), ("PATCH", Some(json!({ "title": "x" })))] {
            swap();
            let id = s.track_id("a.mp3");
            let (status, json) = s.call(method, &format!("/tracks/{id}"), body).await;
            assert_eq!((status, &json["error"]), (StatusCode::CONFLICT, &json!("file_changed")), "{method}");
            // The scan that this starts finds out where the songs are now.
            let start = Instant::now();
            while s.track_id("b.mp3") != id {
                assert!(start.elapsed() < Duration::from_secs(20), "no scan");
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        }
        assert_eq!((std::fs::read(&a).unwrap(), std::fs::read(&b).unwrap()), songs);
        assert_eq!((s.track_id("a.mp3"), s.track_id("b.mp3")), ids);

        std::fs::rename(&a, s.music.path().join("moved.mp3")).unwrap();
        let (status, json) = s.call("DELETE", &format!("/tracks/{}", ids.0), None).await;
        assert_eq!((status, &json["error"]), (StatusCode::CONFLICT, &json!("file_changed")));
    }

    #[tokio::test]
    async fn songs_of_the_same_size_and_date_are_told_apart() {
        let s = server_with(&[("tagged.mp3", "a.mp3"), ("tagged.mp3", "b.mp3")]).await;
        let (a, b) = (s.music.path().join("a.mp3"), s.music.path().join("b.mp3"));
        let title = |path: &Path| read_track_metadata(path).unwrap().title;
        for (path, title) in [(&a, "One"), (&b, "Two")] {
            let update = TagUpdate { title: Some(title.into()), ..Default::default() };
            write_track_tags(path, &update).unwrap();
        }
        let meta = std::fs::metadata(&a).unwrap();
        assert_eq!(meta.len(), std::fs::metadata(&b).unwrap().len());
        for path in [&a, &b] {
            std::fs::File::options().append(true).open(path).unwrap().set_modified(meta.modified().unwrap()).unwrap();
        }
        scan_library(&s.state.db, &s.state.config.cache_dir(), &s.library).unwrap();
        let id = s.track_id("a.mp3");
        let x = s.music.path().join("x");
        for (from, to) in [(&a, &x), (&b, &a), (&x, &b)] {
            std::fs::rename(from, to).unwrap();
        }

        let (status, json) = s.call("DELETE", &format!("/tracks/{id}"), None).await;
        assert_eq!((status, &json["error"]), (StatusCode::CONFLICT, &json!("file_changed")));
        assert_eq!((title(&a), title(&b)), ("Two".into(), "One".into()));
        // The scan that this starts reads both again, and then the list is right.
        let start = Instant::now();
        loop {
            let tracks = s.get("/tracks").await["tracks"].clone();
            let shown = |path: &str| {
                tracks.as_array().unwrap().iter().find(|t| t["id"] == s.track_id(path)).unwrap()["title"].clone()
            };
            if (shown("a.mp3"), shown("b.mp3")) == (json!("Two"), json!("One")) {
                break;
            }
            assert!(start.elapsed() < Duration::from_secs(20), "no scan");
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    }

    #[tokio::test]
    async fn a_file_that_is_still_being_written_is_not_edited() {
        let s = server_with(&[("tagged.mp3", "a.mp3")]).await;
        let path = s.music.path().join("a.mp3");
        let uri = format!("/tracks/{}", s.track_id("a.mp3"));
        let edit = |title: &str| Some(json!({ "title": title }));
        set_age(&path, 0);
        scan_library(&s.state.db, &s.state.config.cache_dir(), &s.library).unwrap();
        let (status, json) = s.call("PATCH", &uri, edit("Early")).await;
        assert_eq!((status, &json["error"]), (StatusCode::CONFLICT, &json!("file_changed")));

        set_age(&path, 60);
        scan_library(&s.state.db, &s.state.config.cache_dir(), &s.library).unwrap();
        for title in ["First", "Second", "Third"] {
            assert_eq!(s.call("PATCH", &uri, edit(title)).await.0, StatusCode::OK, "{title}");
        }
        assert_eq!(read_track_metadata(&path).unwrap().title, "Third");
    }

    #[tokio::test]
    async fn an_edit_that_was_not_stored_is_found_by_the_next_scan() {
        let s = server_with(&[("tagged.flac", "a.flac")]).await;
        let path = s.music.path().join("a.flac");
        let id = s.track_id("a.flac");
        let edit = |title: &str| TagUpdate { title: Some(title.into()), ..Default::default() };
        let scan = || scan_library(&s.state.db, &s.state.config.cache_dir(), &s.library).unwrap();
        write_track_tags(&path, &edit("Title 1")).unwrap();
        set_age(&path, 60);
        scan();
        let before = file_version(&std::fs::metadata(&path).unwrap());

        // The new version has the same size and the same second as the old one.
        with_unknown_version(&s.state.db, &id, || {
            write_track_tags(&path, &edit("Title 2"))?;
            let file = std::fs::File::options().append(true).open(&path)?;
            file.set_modified(UNIX_EPOCH + Duration::from_secs(before.1 as u64))?;
            Ok(())
        })
        .unwrap();
        assert_eq!(file_version(&std::fs::metadata(&path).unwrap()), before);
        assert_eq!(scan().updated, 1);
        assert_eq!(s.get(&format!("/tracks/{id}")).await["title"], "Title 2");

        // An edit that failed changes nothing.
        with_unknown_version(&s.state.db, &id, || Err(MetadataError::Corrupt)).unwrap_err();
        assert!(!scan().has_changes());
    }

    #[tokio::test]
    async fn what_a_file_cannot_take_is_refused() {
        let s = server_with(&[
            ("tagged.mp3", "a.mp3"),
            ("audio.mp4", "b.m4a"),
            ("fragmented.m4a", "c.m4a"),
            ("mdta_tags.m4a", "d.m4a"),
        ])
        .await;
        let uri = |path: &str| format!("/tracks/{}", s.track_id(path));
        for year in [0, 99, 999, 10_000, u32::MAX] {
            let (status, json) = s.call("PATCH", &uri("a.mp3"), Some(json!({ "year": year }))).await;
            assert_eq!((status, &json["error"]), (StatusCode::BAD_REQUEST, &json!("invalid_year")), "{year}");
        }
        for year in [1000, 9999] {
            let (status, json) = s.call("PATCH", &uri("a.mp3"), Some(json!({ "year": year }))).await;
            assert_eq!((status, &json["year"]), (StatusCode::OK, &json!(year)));
        }
        for (path, error) in [("c.m4a", "fragmented_mp4"), ("d.m4a", "mdta_tags")] {
            let before = std::fs::read(s.music.path().join(path)).unwrap();
            let (status, json) = s.call("PATCH", &uri(path), Some(json!({ "title": "x" }))).await;
            assert_eq!((status, &json["error"]), (StatusCode::UNPROCESSABLE_ENTITY, &json!(error)));
            assert_eq!(std::fs::read(s.music.path().join(path)).unwrap(), before);
        }

        let mut webp = Cursor::new(Vec::new());
        let picture = image::RgbImage::from_pixel(80, 80, image::Rgb([200, 0, 0]));
        picture.write_to(&mut webp, image::ImageFormat::WebP).unwrap();
        for (path, mime) in [("a.mp3", "image/webp"), ("b.m4a", "image/jpeg")] {
            let body = json!({ "cover_base64": base64(webp.get_ref()) });
            assert_eq!(s.call("PATCH", &uri(path), Some(body)).await.0, StatusCode::OK, "{path}");
            let cover = read_track_metadata(&s.music.path().join(path)).unwrap().cover.unwrap();
            assert_eq!(cover.mime_type, mime);
            assert!(image::load_from_memory(&cover.data).is_ok());
        }
    }

    #[tokio::test]
    async fn covers_with_too_many_pixels_are_refused() {
        let s = server_with(&[("tagged.mp3", "a.mp3")]).await;
        let path = s.music.path().join("a.mp3");
        let before = std::fs::read(&path).unwrap();
        let body = json!({ "cover_base64": base64(&crate::tests::huge_png_bytes()) });
        let uri = format!("/tracks/{}", s.track_id("a.mp3"));
        let (status, answer) = s.call("PATCH", &uri, Some(body)).await;
        assert_eq!((status, &answer["error"]), (StatusCode::BAD_REQUEST, &"cover_too_large".into()));
        assert_eq!(std::fs::read(&path).unwrap(), before);
    }

    #[tokio::test]
    async fn skipped_plays_are_not_counted() {
        let s = server_with(&[("wav", "a.wav")]).await;
        let id = s.track_id("a.wav");
        s.state
            .db
            .with_conn(|c| {
                for (event, skipped) in [("1", 0), ("2", 1), ("3", 0)] {
                    c.execute(
                        "INSERT INTO play_events (id, user_id, track_id, started_at, listened_ms, duration_ms, skipped)
                         SELECT ?1, u.id, ?2, 1, 1000, 1000, ?3 FROM users u",
                        params![event, id, skipped],
                    )?;
                }
                Ok(())
            })
            .unwrap();
        assert_eq!(s.get(&format!("/tracks/{id}")).await["play_count"], 2);
    }
}
