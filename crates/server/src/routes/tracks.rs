use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, user_can_access_library, user_can_write_library};
use crate::db::{Database, escape_like};
use crate::library::{cleanup_orphaned_cover, cover_lock, library_available, now_unix, persist_cover};
use crate::routes::library::{internal_error, library_unavailable};
use axum::body::{Body, to_bytes};
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use base64::Engine;
use onritsu_core::{MetadataError, TagField, TagUpdate, read_track_metadata, write_track_tags};
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::PoisonError;
use std::time::UNIX_EPOCH;

/// Largest accepted tag edit, cover included.
const MAX_PATCH_BYTES: usize = 12 * 1024 * 1024;
/// Read this much before giving up, so that clients get to see the 413 instead of a reset.
const MAX_PATCH_READ_BYTES: usize = 32 * 1024 * 1024;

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
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub track_number: Option<i64>,
    pub disc_number: Option<i64>,
    pub year: Option<i64>,
    pub genre: Option<String>,
    pub has_cover: bool,
    pub cover_hash: Option<String>,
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
}

#[derive(Serialize)]
pub struct AlbumSummary {
    pub name: String,
    pub artist: String,
    pub year: Option<i64>,
    pub track_count: i64,
    pub total_duration_ms: i64,
    pub cover_track_id: Option<String>,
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
    })
}

const TRACK_SELECT_USER: &str = "
    SELECT t.id, t.library_id, t.rel_path, t.file_size, t.format, t.duration_ms,
           t.bitrate_kbps, t.sample_rate, t.channels, t.title, t.artist, t.album_artist,
           t.album, t.track_number, t.disc_number, t.year, t.genre, t.cover_hash,
           t.replay_gain_db, t.created_at,
           EXISTS(SELECT 1 FROM favorites f WHERE f.user_id = ? AND f.track_id = t.id) AS is_favorite,
           (SELECT COUNT(*) FROM play_events pe WHERE pe.user_id = ? AND pe.track_id = t.id AND pe.skipped = 0) AS play_count
    FROM tracks t
";

fn in_clause(count: usize) -> String {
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

    let res = state.db.with_conn(|c| {
        let mut sql = String::from(TRACK_SELECT_USER);
        let mut clauses: Vec<String> = Vec::new();
        let mut values: Vec<rusqlite::types::Value> =
            vec![user.id.clone().into(), user.id.clone().into()];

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
            clauses.push("t.artist = ?".to_string());
            values.push(artist.into());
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
        sql.push_str(
            " ORDER BY t.artist COLLATE NOCASE ASC,
                       COALESCE(t.album, '') COLLATE NOCASE ASC,
                       COALESCE(t.disc_number, 0) ASC,
                       COALESCE(t.track_number, 0) ASC,
                       t.title COLLATE NOCASE ASC
              LIMIT ? OFFSET ?",
        );
        values.push(limit.into());
        values.push(offset.into());

        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(values), row_to_track_with_user)?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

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
        let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ? AND t.missing_since IS NULL");
        c.query_row(&sql, params![user.id, user.id, id], row_to_track_with_user)
            .optional()
    });

    match res {
        Ok(Some(track)) => {
            if !user_can_access_library(&state.db, &user, &track.library_id).unwrap_or(false) {
                return (
                    StatusCode::NOT_FOUND,
                    Json(serde_json::json!({ "error": "track_not_found" })),
                )
                    .into_response();
            }
            (StatusCode::OK, Json(track)).into_response()
        }
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "track_not_found" })),
        )
            .into_response(),
        Err(err) => internal_error("track query", err),
    }
}

struct EditTarget {
    library_id: String,
    root_path: PathBuf,
    abs_path: PathBuf,
    cover_hash: Option<String>,
}

/// Finds a visible track and checks that `user` may change its file.
async fn find_edit_target(state: &AppState, user: &AuthUser, id: &str) -> Result<EditTarget, Response> {
    let found = state
        .db
        .with_conn(|c| {
            c.query_row(
                "SELECT t.library_id, l.root_path, t.rel_path, t.cover_hash
                 FROM tracks t JOIN libraries l ON l.id = t.library_id
                 WHERE t.id = ?1 AND t.missing_since IS NULL",
                params![id],
                |r| {
                    let root_path = PathBuf::from(r.get::<_, String>(1)?);
                    Ok(EditTarget {
                        library_id: r.get(0)?,
                        abs_path: root_path.join(r.get::<_, String>(2)?),
                        root_path,
                        cover_hash: r.get(3)?,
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

async fn read_patch_body(body: Body) -> Result<PatchTrackRequest, Response> {
    match to_bytes(body, MAX_PATCH_READ_BYTES).await {
        Ok(bytes) if bytes.len() <= MAX_PATCH_BYTES => {
            serde_json::from_slice(&bytes).map_err(|_| bad_request("invalid_json"))
        }
        _ => Err((
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(serde_json::json!({ "error": "payload_too_large" })),
        )
            .into_response()),
    }
}

fn decode_cover(b64: &str) -> Result<(Vec<u8>, String), Response> {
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
    if image::load_from_memory(&bytes).is_err() {
        return Err(bad_request("invalid_cover_image"));
    }
    Ok((bytes, mime.to_string()))
}

pub async fn patch_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    body: Body,
) -> Response {
    let target = match find_edit_target(&state, &user, &id).await {
        Ok(t) => t,
        Err(res) => return res,
    };
    let body = match read_patch_body(body).await {
        Ok(b) => b,
        Err(res) => return res,
    };

    let mut clear = Vec::new();
    for name in body.clear_fields.unwrap_or_default() {
        match TagField::from_name(&name) {
            Some(field) => clear.push(field),
            None => return bad_request("invalid_clear_field"),
        }
    }
    let cover = match body.cover_base64.filter(|s| !s.trim().is_empty()) {
        Some(b64) => match tokio::task::spawn_blocking(move || decode_cover(&b64)).await {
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
            Ok(track) => (StatusCode::OK, Json(track)).into_response(),
            Err(err) => internal_error("track query", err),
        };
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let res = tokio::task::spawn_blocking(move || apply_tag_edit(&db, &cache_dir, &user.id, &id, &target, &update))
        .await;

    match res {
        Ok(Ok(updated)) => (StatusCode::OK, Json(updated)).into_response(),
        Ok(Err(err)) => tag_edit_error(&err),
        Err(err) => internal_error("tag edit", err),
    }
}

fn apply_tag_edit(
    db: &Database,
    cache_dir: &std::path::Path,
    user_id: &str,
    track_id: &str,
    target: &EditTarget,
    update: &TagUpdate,
) -> anyhow::Result<TrackDto> {
    write_track_tags(&target.abs_path, update)?;
    let meta = read_track_metadata(&target.abs_path)?;
    let fs_meta = std::fs::metadata(&target.abs_path)?;
    let mtime = fs_meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let cover_hash = meta.cover.as_ref().map(|c| c.hash.clone());

    let covers = cover_lock(cache_dir);
    let cover_guard = covers.read().unwrap_or_else(PoisonError::into_inner);
    if let Some(ref cover) = meta.cover {
        persist_cover(cache_dir, cover)?;
    }
    let dto = db.with_tx(|tx| {
        tx.execute(
            "UPDATE tracks SET
                file_size = ?1, mtime = ?2, title = ?3, artist = ?4,
                album_artist = ?5, album = ?6, track_number = ?7, disc_number = ?8,
                year = ?9, genre = ?10, cover_hash = ?11, updated_at = ?12
             WHERE id = ?13",
            params![
                fs_meta.len() as i64,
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

    if let Some(ref old_hash) = target.cover_hash
        && cover_hash.as_ref() != Some(old_hash)
    {
        cleanup_orphaned_cover(db, cache_dir, old_hash);
    }
    Ok(dto)
}

fn tag_edit_error(err: &anyhow::Error) -> Response {
    let (status, error) = match err.downcast_ref::<MetadataError>() {
        Some(MetadataError::UnsupportedFormat(_)) => {
            (StatusCode::UNPROCESSABLE_ENTITY, "tags_not_supported_for_format")
        }
        Some(MetadataError::Io(io)) if io.kind() == std::io::ErrorKind::NotFound => {
            (StatusCode::NOT_FOUND, "audio_file_missing")
        }
        Some(MetadataError::Io(io))
            if matches!(
                io.kind(),
                std::io::ErrorKind::PermissionDenied | std::io::ErrorKind::ReadOnlyFilesystem
            ) =>
        {
            (StatusCode::CONFLICT, "audio_file_read_only")
        }
        Some(_) => (StatusCode::INTERNAL_SERVER_ERROR, "tag_write_failed"),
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

    match tokio::fs::remove_file(&target.abs_path).await {
        Ok(()) => {}
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
        Err(err) => {
            tracing::error!("Failed deleting audio file '{}': {err}", target.abs_path.display());
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "file_delete_failed" })),
            )
                .into_response();
        }
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let res = tokio::task::spawn_blocking(move || -> rusqlite::Result<()> {
        db.with_conn(|c| c.execute("DELETE FROM tracks WHERE id = ?1", params![id]))?;
        if let Some(hash) = target.cover_hash {
            cleanup_orphaned_cover(&db, &cache_dir, &hash);
        }
        Ok(())
    })
    .await;
    match res {
        Ok(Ok(())) => StatusCode::NO_CONTENT.into_response(),
        Ok(Err(err)) => internal_error("track deletion", err),
        Err(err) => internal_error("track deletion", err),
    }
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

    let res = state.db.with_conn(|c| {
        let sql = format!(
            "SELECT artist,
                    COUNT(*) AS track_count,
                    COUNT(DISTINCT NULLIF(album, '')) AS album_count,
                    MAX(CASE WHEN cover_hash IS NOT NULL THEN id END) AS cover_track_id
             FROM tracks
             WHERE missing_since IS NULL AND library_id IN ({})
             GROUP BY artist
             ORDER BY artist COLLATE NOCASE ASC",
            in_clause(allowed_libs.len())
        );
        let values: Vec<rusqlite::types::Value> = allowed_libs.into_iter().map(Into::into).collect();
        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(values), |r| {
            Ok(ArtistSummary {
                name: r.get(0)?,
                track_count: r.get(1)?,
                album_count: r.get(2)?,
                cover_track_id: r.get(3)?,
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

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

    let res = state.db.with_conn(|c| {
        let sql = format!(
            "SELECT COALESCE(NULLIF(TRIM(album), ''), 'Singles') AS album_name,
                    COALESCE(NULLIF(album_artist, ''), artist) AS display_artist,
                    MAX(year) AS year,
                    COUNT(*) AS track_count,
                    SUM(duration_ms) AS total_duration_ms,
                    MAX(CASE WHEN cover_hash IS NOT NULL THEN id END) AS cover_track_id,
                    CASE WHEN album IS NULL OR TRIM(album) = '' THEN 1 ELSE 0 END AS is_singles
             FROM tracks
             WHERE missing_since IS NULL AND library_id IN ({})
             GROUP BY album_name, display_artist, is_singles
             ORDER BY album_name COLLATE NOCASE ASC, display_artist COLLATE NOCASE ASC, is_singles ASC",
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
            })
        })?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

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

    let res = state.db.with_conn(|c| {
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
             ORDER BY name ASC"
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
