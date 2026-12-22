use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, track_accessible_with_conn, user_can_access_library};
use crate::library::now_unix;
use crate::routes::tracks::{TrackDto, row_to_track_with_user};
use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use uuid::Uuid;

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

fn in_clause(count: usize) -> String {
    vec!["?"; count].join(", ")
}

pub async fn list_playlists(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let mut stmt = c.prepare(
            "SELECT p.id, p.name, p.sort_order, p.created_at, p.updated_at,
                    (SELECT COUNT(*) FROM playlist_tracks pt
                     JOIN tracks t ON t.id = pt.track_id
                     JOIN libraries l ON l.id = t.library_id
                     WHERE pt.playlist_id = p.id
                       AND (l.is_shared = 1 OR l.owner_user_id = ?1
                            OR EXISTS (SELECT 1 FROM library_members lm WHERE lm.library_id = l.id AND lm.user_id = ?1))) AS track_count,
                    (SELECT t.id FROM playlist_tracks pt
                     JOIN tracks t ON t.id = pt.track_id
                     JOIN libraries l ON l.id = t.library_id
                     WHERE pt.playlist_id = p.id AND t.cover_hash IS NOT NULL
                       AND (l.is_shared = 1 OR l.owner_user_id = ?1
                            OR EXISTS (SELECT 1 FROM library_members lm WHERE lm.library_id = l.id AND lm.user_id = ?1))
                     ORDER BY pt.position ASC LIMIT 1) AS cover_track_id
             FROM playlists p
             WHERE p.user_id = ?1
             ORDER BY p.sort_order ASC, p.created_at ASC",
        )?;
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn create_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<CreatePlaylistRequest>,
) -> impl IntoResponse {
    let name = body.name.trim();
    if name.is_empty() || name.len() > 120 {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "playlist name must be 1 to 120 characters" })),
        )
            .into_response();
    }

    let id = Uuid::now_v7().to_string();
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        let next_order: i64 = c.query_row(
            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM playlists WHERE user_id = ?1",
            params![user.id],
            |r| r.get(0),
        )?;
        c.execute(
            "INSERT INTO playlists (id, user_id, name, is_system, sort_order, created_at, updated_at)
             VALUES (?1, ?2, ?3, 0, ?4, ?5, ?6)",
            params![id, user.id, name, next_order, now, now],
        )?;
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn reorder_playlists(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ReorderPlaylistsRequest>,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        for (idx, pl_id) in body.ids.iter().enumerate() {
            c.execute(
                "UPDATE playlists SET sort_order = ?1 WHERE id = ?2 AND user_id = ?3",
                params![idx as i64, pl_id, user.id],
            )?;
        }
        Ok(())
    });

    match res {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn get_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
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

        let mut stmt = c.prepare(
            "SELECT t.id, t.library_id, t.rel_path, t.file_size, t.format, t.duration_ms,
                    t.bitrate_kbps, t.sample_rate, t.channels, t.title, t.artist, t.album_artist,
                    t.album, t.track_number, t.disc_number, t.year, t.genre, t.cover_hash,
                    t.replay_gain_db, t.created_at,
                    EXISTS(SELECT 1 FROM favorites f WHERE f.user_id = ?1 AND f.track_id = t.id) AS is_favorite,
                    (SELECT COUNT(*) FROM play_events pe WHERE pe.user_id = ?1 AND pe.track_id = t.id) AS play_count
             FROM playlist_tracks pt
             JOIN tracks t ON t.id = pt.track_id
             JOIN libraries l ON l.id = t.library_id
             WHERE pt.playlist_id = ?2
               AND (l.is_shared = 1 OR l.owner_user_id = ?1
                    OR EXISTS (SELECT 1 FROM library_members lm WHERE lm.library_id = l.id AND lm.user_id = ?1))
             ORDER BY pt.position ASC",
        )?;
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn rename_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<CreatePlaylistRequest>,
) -> impl IntoResponse {
    let name = body.name.trim();
    if name.is_empty() || name.len() > 120 {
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
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn delete_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        c.execute(
            "DELETE FROM playlists WHERE id = ?1 AND user_id = ?2",
            params![id, user.id],
        )
    });
    match res {
        Ok(0) => StatusCode::NOT_FOUND.into_response(),
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn replace_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PlaylistTracksRequest>,
) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        let owns: Option<i64> = c
            .query_row(
                "SELECT 1 FROM playlists WHERE id = ?1 AND user_id = ?2",
                params![id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if owns.is_none() {
            return Ok(Ok(false));
        }
        for tid in &body.track_ids {
            if !track_accessible_with_conn(c, &user.id, tid)? {
                return Ok(Err("invalid_track"));
            }
        }
        c.execute("DELETE FROM playlist_tracks WHERE playlist_id = ?1", params![id])?;
        for (pos, tid) in body.track_ids.iter().enumerate() {
            let _ = c.execute(
                "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at)
                 VALUES (?1, ?2, ?3, ?4)",
                params![id, tid, pos as i64, now],
            );
        }
        c.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
        Ok(Ok(true))
    });

    match res {
        Ok(Ok(true)) => StatusCode::NO_CONTENT.into_response(),
        Ok(Ok(false)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(msg)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": msg })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn append_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PlaylistTracksRequest>,
) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        let owns: Option<i64> = c
            .query_row(
                "SELECT 1 FROM playlists WHERE id = ?1 AND user_id = ?2",
                params![id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if owns.is_none() {
            return Ok(Ok(None));
        }
        for tid in &body.track_ids {
            if !track_accessible_with_conn(c, &user.id, tid)? {
                return Ok(Err("invalid_track"));
            }
        }
        let mut pos: i64 = c.query_row(
            "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlist_id = ?1",
            params![id],
            |r| r.get(0),
        )?;
        let mut added = 0usize;
        for tid in &body.track_ids {
            if let Ok(changed) = c.execute(
                "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at)
                 VALUES (?1, ?2, ?3, ?4)",
                params![id, tid, pos, now],
            ) && changed > 0
            {
                pos += 1;
                added += 1;
            }
        }
        c.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
        Ok(Ok(Some(added)))
    });

    match res {
        Ok(Ok(Some(added))) => (StatusCode::OK, Json(serde_json::json!({ "added": added }))).into_response(),
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(msg)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": msg })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn remove_playlist_tracks(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<PlaylistTracksRequest>,
) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        let owns: Option<i64> = c
            .query_row(
                "SELECT 1 FROM playlists WHERE id = ?1 AND user_id = ?2",
                params![id, user.id],
                |r| r.get(0),
            )
            .optional()?;
        if owns.is_none() {
            return Ok(false);
        }
        for tid in &body.track_ids {
            c.execute(
                "DELETE FROM playlist_tracks WHERE playlist_id = ?1 AND track_id = ?2",
                params![id, tid],
            )?;
        }
        c.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
        Ok(true)
    });

    match res {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => StatusCode::NOT_FOUND.into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn import_m3u8(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<ImportM3u8Request>,
) -> impl IntoResponse {
    let name = body.name.trim();
    if name.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "error": "playlist name required" })),
        )
            .into_response();
    }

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

    // Build fast lookup maps (rel_path lower, filename lower, stem lower) -> track_id
    let lookup = state.db.with_conn(|c| {
        let mut by_rel = HashMap::new();
        let mut by_name = HashMap::new();
        let mut by_stem = HashMap::new();
        if allowed_libs.is_empty() {
            return Ok((by_rel, by_name, by_stem));
        }
        let sql = format!(
            "SELECT id, rel_path FROM tracks WHERE library_id IN ({})",
            in_clause(allowed_libs.len())
        );
        let vals: Vec<rusqlite::types::Value> = allowed_libs.iter().cloned().map(Into::into).collect();
        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(vals), |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?;
        for row in rows {
            let (id, rel) = row?;
            let norm = rel.replace('\\', "/").to_ascii_lowercase();
            let fname = norm.rsplit('/').next().unwrap_or(&norm).to_string();
            let stem = fname
                .rsplit_once('.')
                .map(|(s, _)| s.to_string())
                .unwrap_or_else(|| fname.clone());
            by_rel.insert(norm, id.clone());
            by_name.entry(fname).or_insert_with(|| id.clone());
            by_stem.entry(stem).or_insert(id);
        }
        Ok((by_rel, by_name, by_stem))
    });

    let (by_rel, by_name, by_stem) = match lookup {
        Ok(l) => l,
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    };

    let mut matched_ids = Vec::new();
    let mut unmatched = Vec::new();
    for line in body.content.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let norm = trimmed.replace('\\', "/").to_ascii_lowercase();
        let fname = norm.rsplit('/').next().unwrap_or(&norm);
        let stem = fname.rsplit_once('.').map(|(s, _)| s).unwrap_or(fname);

        if let Some(id) = by_rel
            .get(&norm)
            .or_else(|| by_name.get(fname))
            .or_else(|| by_stem.get(stem))
        {
            matched_ids.push(id.clone());
        } else {
            unmatched.push(trimmed.to_string());
        }
    }

    let pl_id = Uuid::now_v7().to_string();
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        let next_order: i64 = c.query_row(
            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM playlists WHERE user_id = ?1",
            params![user.id],
            |r| r.get(0),
        )?;
        c.execute(
            "INSERT INTO playlists (id, user_id, name, is_system, sort_order, created_at, updated_at)
             VALUES (?1, ?2, ?3, 0, ?4, ?5, ?6)",
            params![pl_id, user.id, name, next_order, now, now],
        )?;
        let mut pos = 0i64;
        for tid in &matched_ids {
            if let Ok(changed) = c.execute(
                "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at)
                 VALUES (?1, ?2, ?3, ?4)",
                params![pl_id, tid, pos, now],
            ) && changed > 0
            {
                pos += 1;
            }
        }
        Ok(pos)
    });

    match res {
        Ok(count) => (
            StatusCode::CREATED,
            Json(serde_json::json!({
                "playlist_id": pl_id,
                "name": name,
                "matched": count,
                "unmatched": unmatched.len(),
            })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn add_favorite(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> impl IntoResponse {
    let lib_id: Option<String> = state
        .db
        .with_conn(|c| {
            c.query_row(
                "SELECT library_id FROM tracks WHERE id = ?1",
                params![track_id],
                |r| r.get(0),
            )
            .optional()
        })
        .unwrap_or(None);

    let Some(lib_id) = lib_id else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if !user_can_access_library(&state.db, &user, &lib_id).unwrap_or(false) {
        return StatusCode::NOT_FOUND.into_response();
    }

    let now = now_unix();
    match state.db.with_conn(|c| {
        c.execute(
            "INSERT OR IGNORE INTO favorites (user_id, track_id, created_at) VALUES (?1, ?2, ?3)",
            params![user.id, track_id, now],
        )
    }) {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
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
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn list_smart_playlists(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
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
            Json(serde_json::json!({ "smart_playlists": Vec::<SmartPlaylistSummary>::new() })),
        )
            .into_response();
    }

    let counts = state.db.with_conn(|c| {
        let libs_in = in_clause(allowed_libs.len());
        let make_vals = |with_user: bool| -> Vec<rusqlite::types::Value> {
            let mut v = Vec::new();
            if with_user {
                v.push(user.id.clone().into());
            }
            for id in &allowed_libs {
                v.push(id.clone().into());
            }
            v
        };

        let fav_count: i64 = c.query_row(
            &format!(
                "SELECT COUNT(*) FROM favorites f
                 JOIN tracks t ON t.id = f.track_id
                 WHERE f.user_id = ? AND t.library_id IN ({libs_in})"
            ),
            params_from_iter(make_vals(true)),
            |r| r.get(0),
        )?;

        let recent_count: i64 = c
            .query_row(
                &format!("SELECT COUNT(*) FROM tracks WHERE library_id IN ({libs_in})"),
                params_from_iter(make_vals(false)),
                |r| r.get::<_, i64>(0),
            )?
            .min(50);

        let most_played: i64 = c
            .query_row(
                &format!(
                    "SELECT COUNT(DISTINCT pe.track_id) FROM play_events pe
                     JOIN tracks t ON t.id = pe.track_id
                     WHERE pe.user_id = ? AND t.library_id IN ({libs_in})"
                ),
                params_from_iter(make_vals(true)),
                |r| r.get::<_, i64>(0),
            )?
            .min(50);

        let never_played: i64 = c.query_row(
            &format!(
                "SELECT COUNT(*) FROM tracks t
                 WHERE t.library_id IN ({libs_in})
                   AND NOT EXISTS (
                       SELECT 1 FROM play_events pe
                       WHERE pe.user_id = ? AND pe.track_id = t.id
                   )"
            ),
            params_from_iter({
                let mut v: Vec<rusqlite::types::Value> =
                    allowed_libs.iter().cloned().map(Into::into).collect();
                v.push(user.id.clone().into());
                v
            }),
            |r| r.get(0),
        )?;

        Ok((fav_count, most_played, recent_count, never_played))
    });

    match counts {
        Ok((fav, most, recent, never)) => {
            let smart = vec![
                SmartPlaylistSummary {
                    kind: "favorites",
                    name: "Favorites",
                    description: "Tracks you hearted",
                    track_count: fav,
                },
                SmartPlaylistSummary {
                    kind: "most-played",
                    name: "Most Played",
                    description: "Your top 50 tracks by play count",
                    track_count: most,
                },
                SmartPlaylistSummary {
                    kind: "recently-added",
                    name: "Recently Added",
                    description: "Newest 50 tracks in your libraries",
                    track_count: recent,
                },
                SmartPlaylistSummary {
                    kind: "never-played",
                    name: "Never Played",
                    description: "Tracks waiting for their first listen",
                    track_count: never,
                },
            ];
            (
                StatusCode::OK,
                Json(serde_json::json!({ "smart_playlists": smart })),
            )
                .into_response()
        }
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn get_smart_playlist(
    State(state): State<AppState>,
    user: AuthUser,
    Path(kind): Path<String>,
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

    let title = match kind.as_str() {
        "favorites" => "Favorites",
        "most-played" => "Most Played",
        "recently-added" => "Recently Added",
        "never-played" => "Never Played",
        _ => {
            return (
                StatusCode::NOT_FOUND,
                Json(serde_json::json!({ "error": "unknown_smart_playlist" })),
            )
                .into_response();
        }
    };

    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({ "kind": kind, "name": title, "tracks": Vec::<TrackDto>::new() })),
        )
            .into_response();
    }

    let libs_in = in_clause(allowed_libs.len());
    let base_cols = "
        t.id, t.library_id, t.rel_path, t.file_size, t.format, t.duration_ms,
        t.bitrate_kbps, t.sample_rate, t.channels, t.title, t.artist, t.album_artist,
        t.album, t.track_number, t.disc_number, t.year, t.genre, t.cover_hash,
        t.replay_gain_db, t.created_at,
        EXISTS(SELECT 1 FROM favorites f WHERE f.user_id = ? AND f.track_id = t.id) AS is_favorite,
        (SELECT COUNT(*) FROM play_events pe WHERE pe.user_id = ? AND pe.track_id = t.id) AS play_count
    ";

    let (sql, extra_user_param) = match kind.as_str() {
        "favorites" => (
            format!(
                "SELECT {base_cols}
                 FROM favorites fav
                 JOIN tracks t ON t.id = fav.track_id
                 WHERE fav.user_id = ? AND t.library_id IN ({libs_in})
                 ORDER BY fav.created_at DESC"
            ),
            true,
        ),
        "most-played" => (
            format!(
                "SELECT {base_cols}
                 FROM tracks t
                 WHERE t.library_id IN ({libs_in})
                   AND EXISTS(SELECT 1 FROM play_events pe WHERE pe.user_id = ? AND pe.track_id = t.id)
                 ORDER BY play_count DESC, t.title COLLATE NOCASE ASC
                 LIMIT 50"
            ),
            true,
        ),
        "recently-added" => (
            format!(
                "SELECT {base_cols}
                 FROM tracks t
                 WHERE t.library_id IN ({libs_in})
                 ORDER BY t.created_at DESC, t.title COLLATE NOCASE ASC
                 LIMIT 50"
            ),
            false,
        ),
        "never-played" => (
            format!(
                "SELECT {base_cols}
                 FROM tracks t
                 WHERE t.library_id IN ({libs_in})
                   AND NOT EXISTS(SELECT 1 FROM play_events pe WHERE pe.user_id = ? AND pe.track_id = t.id)
                 ORDER BY t.artist COLLATE NOCASE ASC, t.title COLLATE NOCASE ASC
                 LIMIT 200"
            ),
            true,
        ),
        _ => unreachable!(),
    };

    let res = state.db.with_conn(|c| {
        let mut vals: Vec<rusqlite::types::Value> = vec![user.id.clone().into(), user.id.clone().into()];
        if kind == "favorites" {
            vals.push(user.id.clone().into());
            for id in &allowed_libs {
                vals.push(id.clone().into());
            }
        } else {
            for id in &allowed_libs {
                vals.push(id.clone().into());
            }
            if extra_user_param {
                vals.push(user.id.clone().into());
            }
        }

        let mut stmt = c.prepare(&sql)?;
        let rows = stmt.query_map(params_from_iter(vals), row_to_track_with_user)?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
    });

    match res {
        Ok(tracks) => (
            StatusCode::OK,
            Json(serde_json::json!({ "kind": kind, "name": title, "tracks": tracks })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}
