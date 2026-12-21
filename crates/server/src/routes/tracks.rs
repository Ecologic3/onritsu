use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, user_can_access_library};
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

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
        if let Some(album) = query.album.filter(|s| !s.is_empty()) {
            clauses.push("t.album = ?".to_string());
            values.push(album.into());
        }
        if let Some(folder) = query.folder.filter(|s| !s.is_empty()) {
            let prefix = format!("{}/%", folder.trim_matches('/'));
            clauses.push("t.rel_path LIKE ?".to_string());
            values.push(prefix.into());
        }
        if query.favorites == Some(true) {
            clauses.push("EXISTS(SELECT 1 FROM favorites f2 WHERE f2.user_id = ? AND f2.track_id = t.id)".to_string());
            values.push(user.id.clone().into());
        }
        if let Some(q) = query.q.filter(|s| !s.trim().is_empty()) {
            let pattern = format!("%{}%", q.trim());
            clauses.push(
                "(t.title LIKE ? OR t.artist LIKE ? OR COALESCE(t.album, '') LIKE ? OR t.rel_path LIKE ?)"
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
            "SELECT COALESCE(NULLIF(album, ''), 'Singles') AS album_name,
                    COALESCE(NULLIF(album_artist, ''), artist) AS display_artist,
                    MAX(year) AS year,
                    COUNT(*) AS track_count,
                    SUM(duration_ms) AS total_duration_ms,
                    MAX(CASE WHEN cover_hash IS NOT NULL THEN id END) AS cover_track_id
             FROM tracks
             WHERE library_id IN ({})
             GROUP BY album_name, display_artist
             ORDER BY album_name COLLATE NOCASE ASC, display_artist COLLATE NOCASE ASC",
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
