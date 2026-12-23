use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, user_can_access_library, user_can_write_library};
use crate::db::{Database, escape_like};
use crate::library::{cleanup_orphaned_cover, cover_lock, library_available, now_unix, persist_cover};
use crate::routes::internal_error;
use crate::routes::library::library_unavailable;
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
                       t.title COLLATE NOCASE ASC,
                       t.id ASC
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
                year = ?9, genre = ?10,
                public_cover_url = CASE WHEN cover_hash IS ?11 THEN public_cover_url END,
                cover_hash = ?11, updated_at = ?12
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
            "SELECT a.artist, a.track_count, a.album_count, a.cover_track_id, c.cover_hash
             FROM (
                 SELECT artist,
                        COUNT(*) AS track_count,
                        COUNT(DISTINCT NULLIF(album, '')) AS album_count,
                        MAX(CASE WHEN cover_hash IS NOT NULL THEN id END) AS cover_track_id
                 FROM tracks
                 WHERE missing_since IS NULL AND library_id IN ({})
                 GROUP BY artist
             ) a
             LEFT JOIN tracks c ON c.id = a.cover_track_id
             ORDER BY a.artist COLLATE NOCASE ASC, a.artist ASC",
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
                cover_hash: r.get(4)?,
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
            "SELECT a.album_name, a.display_artist, a.year, a.track_count, a.total_duration_ms,
                    a.cover_track_id, a.is_singles, c.cover_hash
             FROM (
                 SELECT COALESCE(NULLIF(TRIM(album), ''), 'Singles') AS album_name,
                        COALESCE(NULLIF(album_artist, ''), artist) AS display_artist,
                        MAX(year) AS year,
                        COUNT(*) AS track_count,
                        SUM(duration_ms) AS total_duration_ms,
                        MAX(CASE WHEN cover_hash IS NOT NULL THEN id END) AS cover_track_id,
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

#[cfg(test)]
mod tests {
    use crate::library::{create_library, scan_library};
    use crate::tests::{json_body, minimal_wav_bytes, register_member, send, setup_owner_bearer, test_state};
    use crate::{AppState, build_app};
    use axum::Router;
    use axum::http::StatusCode;
    use base64::Engine;
    use onritsu_core::read_track_metadata;
    use rusqlite::params;
    use serde_json::{Value, json};
    use std::io::Cursor;
    use std::path::Path;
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
                std::fs::write(path, minimal_wav_bytes()).unwrap();
            } else {
                let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("../core/tests/fixtures");
                std::fs::copy(fixtures.join(fixture), path).unwrap();
            }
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
            ("wav", "a_b0.wav"),
            ("wav", "a_b.wav"),
        ])
        .await;
        let root = s.get("/folders").await;
        let names: Vec<&str> =
            root["folders"].as_array().unwrap().iter().map(|f| f["name"].as_str().unwrap()).collect();
        assert_eq!(names, ["100%", "100x", "A_B", "a_b", "axb"]);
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
