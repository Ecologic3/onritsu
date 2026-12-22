use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, user_can_access_library, user_can_manage_library};
use crate::db::escape_like;
use crate::library::{cleanup_orphaned_cover, now_unix};
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use base64::Engine;
use onritsu_core::{TagUpdate, read_track_metadata, write_track_tags};
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use std::path::PathBuf;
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
    pub track_count: usize,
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
           (SELECT COUNT(*) FROM play_events pe WHERE pe.user_id = ? AND pe.track_id = t.id) AS play_count
    FROM tracks t
";

fn in_clause(count: usize) -> String {
    vec!["?"; count].join(", ")
}

pub async fn list_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<TrackQuery>,
) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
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
        if let Some(folder) = query.folder.filter(|s| !s.is_empty()) {
            let prefix = format!("{}/%", escape_like(folder.trim_matches('/')));
            clauses.push("t.rel_path LIKE ? ESCAPE '\\'".to_string());
            values.push(prefix.into());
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn get_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ?");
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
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
    pub cover_base64: Option<String>,
    pub cover_mime: Option<String>,
    #[serde(default)]
    pub clear_cover: bool,
}

pub async fn patch_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PatchTrackRequest>,
) -> impl IntoResponse {
    let loc: Option<(String, PathBuf, Option<String>)> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.cover_hash
             FROM tracks t JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1",
            params![id],
            |r| {
                let lib_id: String = r.get(0)?;
                let root: String = r.get(1)?;
                let rel: String = r.get(2)?;
                let old_cover_hash: Option<String> = r.get(3)?;
                Ok((lib_id, PathBuf::from(root).join(rel), old_cover_hash))
            },
        )
        .optional()
    }) {
        Ok(l) => l,
        Err(err) => {
            tracing::error!("patch_track lookup error: {err}");
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "internal_error" })),
            )
                .into_response();
        }
    };

    let Some((library_id, abs_path, old_cover_hash)) = loc else {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "track_not_found" })),
        )
            .into_response();
    };

    if !user_can_manage_library(&state.db, &user, &library_id).unwrap_or(false) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "error": "forbidden" })),
        )
            .into_response();
    }

    let decoded_cover = if let Some(b64) = body.cover_base64.filter(|s| !s.trim().is_empty()) {
        let stripped = b64.split_once(',').map(|(_, d)| d).unwrap_or(&b64);
        let bytes = match base64::engine::general_purpose::STANDARD.decode(stripped.trim()) {
            Ok(bytes) => bytes,
            Err(_) => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(serde_json::json!({ "error": "invalid_cover_base64" })),
                )
                    .into_response();
            }
        };
        let format = match image::guess_format(&bytes) {
            Ok(format) => format,
            Err(_) => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(serde_json::json!({ "error": "invalid_cover_image" })),
                )
                    .into_response();
            }
        };
        let mime = match format {
            image::ImageFormat::Png => "image/png",
            image::ImageFormat::Jpeg => "image/jpeg",
            image::ImageFormat::WebP => "image/webp",
            _ => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(serde_json::json!({ "error": "unsupported_cover_format" })),
                )
                    .into_response();
            }
        };
        if image::load_from_memory(&bytes).is_err() {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({ "error": "invalid_cover_image" })),
            )
                .into_response();
        }
        Some((bytes, mime.to_string()))
    } else {
        None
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
        cover: decoded_cover,
        clear_cover: body.clear_cover,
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
        || update.clear_cover;

    if !has_any_change {
        let current = state.db.with_conn(|c| {
            let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ?");
            c.query_row(&sql, params![user.id, user.id, id], row_to_track_with_user)
                .optional()
        });
        return match current {
            Ok(Some(track)) => (StatusCode::OK, Json(track)).into_response(),
            Ok(None) => StatusCode::NOT_FOUND.into_response(),
            Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
        };
    }

    let db = state.db.clone();
    let cache_dir = state.config.cache_dir();
    let tid = id.clone();
    let uid = user.id.clone();

    let res = tokio::task::spawn_blocking(move || -> anyhow::Result<TrackDto> {
        write_track_tags(&abs_path, &update)?;
        let meta = read_track_metadata(&abs_path)?;
        let fs_meta = std::fs::metadata(&abs_path)?;
        let mtime = fs_meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);

        let cover_hash = if let Some(ref c) = meta.cover {
            let covers_dir = cache_dir.join("covers");
            std::fs::create_dir_all(&covers_dir)?;
            let orig = covers_dir.join(format!("{}.orig", c.hash));
            if !orig.exists() {
                std::fs::write(&orig, &c.data)?;
            }
            Some(c.hash.clone())
        } else {
            None
        };

        let ts = now_unix();
        let dto = db.with_conn(|c| {
            c.execute(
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
                    ts,
                    tid,
                ],
            )?;
            let _ = c.execute("DELETE FROM lyrics_cache WHERE track_id = ?1", params![tid]);
            let sql = format!("{TRACK_SELECT_USER} WHERE t.id = ?");
            c.query_row(&sql, params![uid, uid, tid], row_to_track_with_user)
        })?;

        if let Some(old_hash) = old_cover_hash
            && cover_hash.as_deref() != Some(old_hash.as_str())
        {
            cleanup_orphaned_cover(&db, &cache_dir, &old_hash);
        }

        Ok(dto)
    })
    .await;

    match res {
        Ok(Ok(updated)) => (StatusCode::OK, Json(updated)).into_response(),
        Ok(Err(err)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn delete_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let loc: Option<(String, PathBuf, Option<String>)> = match state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.cover_hash
             FROM tracks t JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1",
            params![id],
            |r| {
                let lib_id: String = r.get(0)?;
                let root: String = r.get(1)?;
                let rel: String = r.get(2)?;
                let cover_hash: Option<String> = r.get(3)?;
                Ok((lib_id, PathBuf::from(root).join(rel), cover_hash))
            },
        )
        .optional()
    }) {
        Ok(l) => l,
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let Some((library_id, abs_path, cover_hash)) = loc else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if !user_can_manage_library(&state.db, &user, &library_id).unwrap_or(false) {
        return StatusCode::FORBIDDEN.into_response();
    }

    match tokio::fs::remove_file(&abs_path).await {
        Ok(()) => {}
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
        Err(err) => {
            tracing::error!("Failed deleting audio file '{}': {err}", abs_path.display());
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "file_delete_failed" })),
            )
                .into_response();
        }
    }

    match state
        .db
        .with_conn(|c| c.execute("DELETE FROM tracks WHERE id = ?1", params![id]))
    {
        Ok(_) => {
            if let Some(hash) = cover_hash {
                cleanup_orphaned_cover(&state.db, &state.config.cache_dir(), &hash);
            }
            StatusCode::NO_CONTENT.into_response()
        }
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn list_artists(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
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
             WHERE library_id IN ({})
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn list_albums(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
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
             WHERE library_id IN ({})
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn list_folders(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<FolderQuery>,
) -> impl IntoResponse {
    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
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
        let mut sql = format!(
            "{TRACK_SELECT_USER} WHERE t.library_id IN ({})",
            in_clause(allowed_libs.len())
        );
        let mut values: Vec<rusqlite::types::Value> =
            vec![user.id.clone().into(), user.id.clone().into()];
        for id in allowed_libs {
            values.push(id.into());
        }
        if let Some(lib_id) = query.library_id.filter(|s| !s.is_empty()) {
            sql.push_str(" AND t.library_id = ?");
            values.push(lib_id.into());
        }
        sql.push_str(" ORDER BY t.rel_path COLLATE NOCASE ASC");
        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(values), row_to_track_with_user)?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    let all_tracks = match res {
        Ok(t) => t,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    };

    let prefix = if current.is_empty() {
        String::new()
    } else {
        format!("{current}/")
    };

    let mut folder_counts: std::collections::BTreeMap<String, usize> =
        std::collections::BTreeMap::new();
    let mut direct_tracks: Vec<TrackDto> = Vec::new();
    let mut seen_subfolders = BTreeSet::new();

    for track in all_tracks {
        if !prefix.is_empty() && !track.rel_path.starts_with(&prefix) {
            continue;
        }
        let remainder = &track.rel_path[prefix.len()..];
        if let Some((sub, _rest)) = remainder.split_once('/') {
            let full_sub = if current.is_empty() {
                sub.to_string()
            } else {
                format!("{current}/{sub}")
            };
            seen_subfolders.insert((sub.to_string(), full_sub.clone()));
            *folder_counts.entry(full_sub).or_insert(0) += 1;
        } else {
            direct_tracks.push(track);
        }
    }

    let folders: Vec<FolderEntry> = seen_subfolders
        .into_iter()
        .map(|(name, path)| {
            let track_count = *folder_counts.get(&path).unwrap_or(&0);
            FolderEntry {
                name,
                path,
                track_count,
            }
        })
        .collect();

    (
        StatusCode::OK,
        Json(serde_json::json!({
            "path": current,
            "folders": folders,
            "tracks": direct_tracks,
        })),
    )
        .into_response()
}
