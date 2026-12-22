use crate::AppState;
use crate::auth::{AuthUser, accessible_library_ids, track_accessible_with_conn};
use crate::library::now_unix;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Deserialize)]
pub struct PlayEventInput {
    pub id: Option<String>,
    pub track_id: String,
    pub started_at: i64,
    pub listened_ms: i64,
    pub duration_ms: i64,
    #[serde(default)]
    pub completed: bool,
    #[serde(default)]
    pub skipped: bool,
    #[serde(default = "default_source")]
    pub source: String,
}

fn default_source() -> String {
    "web".to_string()
}

#[derive(Deserialize)]
pub struct RecordPlaysRequest {
    pub plays: Vec<PlayEventInput>,
}

#[derive(Deserialize)]
pub struct StatsQuery {
    pub range: Option<String>,
}

#[derive(Serialize)]
pub struct TopTrackStat {
    pub track_id: String,
    pub title: String,
    pub artist: String,
    pub album: Option<String>,
    pub has_cover: bool,
    pub plays: i64,
    pub listened_ms: i64,
}

#[derive(Serialize)]
pub struct TopArtistStat {
    pub artist: String,
    pub plays: i64,
    pub listened_ms: i64,
}

#[derive(Serialize)]
pub struct DailyActivity {
    pub day: String,
    pub plays: i64,
    pub listened_ms: i64,
}

#[derive(Deserialize)]
pub struct NowPlayingInput {
    pub track_id: Option<String>,
    #[serde(default)]
    pub position_ms: i64,
    #[serde(default = "default_speed")]
    pub speed: f64,
    #[serde(default)]
    pub playing: bool,
    #[serde(default = "default_source")]
    pub source: String,
}

fn default_speed() -> f64 {
    1.0
}

pub async fn record_plays(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<RecordPlaysRequest>,
) -> impl IntoResponse {
    let res = state.db.with_conn(|c| {
        let mut recorded = 0usize;
        for ev in &body.plays {
            if !track_accessible_with_conn(c, &user.id, &ev.track_id)? {
                continue;
            }
            let id = ev
                .id
                .clone()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| Uuid::now_v7().to_string());
            if let Ok(changed) = c.execute(
                "INSERT OR IGNORE INTO play_events
                 (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
                params![
                    id,
                    user.id,
                    ev.track_id,
                    ev.started_at,
                    ev.listened_ms.max(0),
                    ev.duration_ms.max(0),
                    if ev.completed { 1 } else { 0 },
                    if ev.skipped { 1 } else { 0 },
                    ev.source,
                ],
            ) && changed > 0
            {
                recorded += 1;
            }
        }
        Ok(recorded)
    });

    match res {
        Ok(recorded) => (StatusCode::OK, Json(serde_json::json!({ "recorded": recorded }))).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn get_stats(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<StatsQuery>,
) -> impl IntoResponse {
    let now = now_unix();
    let range = query.range.as_deref().unwrap_or("month");
    let since: i64 = match range {
        "week" => now - 7 * 86_400,
        "month" => now - 30 * 86_400,
        "year" => now - 365 * 86_400,
        _ => 0,
    };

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
            Json(serde_json::json!({
                "range": range,
                "total_plays": 0,
                "total_listened_ms": 0,
                "completed_plays": 0,
                "top_tracks": [],
                "top_artists": [],
                "daily": [],
            })),
        )
            .into_response();
    }
    let libs_in = vec!["?"; allowed_libs.len()].join(", ");

    let res = state.db.with_conn(|c| {
        let mut base_values: Vec<rusqlite::types::Value> =
            vec![user.id.clone().into(), since.into()];
        base_values.extend(allowed_libs.iter().cloned().map(Into::into));

        let (total_plays, total_listened_ms, completed_plays): (i64, i64, i64) = c.query_row(
            &format!(
                "SELECT COUNT(*), COALESCE(SUM(pe.listened_ms), 0), COALESCE(SUM(pe.completed), 0)
                 FROM play_events pe
                 JOIN tracks t ON t.id = pe.track_id
                 WHERE pe.user_id = ?1 AND pe.started_at >= ?2 AND t.library_id IN ({libs_in})"
            ),
            params_from_iter(base_values.clone()),
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;

        let mut tt_stmt = c.prepare(&format!(
            "SELECT t.id, t.title, t.artist, t.album, t.cover_hash IS NOT NULL,
                    COUNT(*) AS plays, COALESCE(SUM(pe.listened_ms), 0) AS listened_ms
             FROM play_events pe
             JOIN tracks t ON t.id = pe.track_id
             WHERE pe.user_id = ?1 AND pe.started_at >= ?2 AND t.library_id IN ({libs_in})
             GROUP BY t.id
             ORDER BY plays DESC, listened_ms DESC
             LIMIT 15"
        ))?;
        let top_tracks: Vec<TopTrackStat> = tt_stmt
            .query_map(params_from_iter(base_values.clone()), |r| {
                Ok(TopTrackStat {
                    track_id: r.get(0)?,
                    title: r.get(1)?,
                    artist: r.get(2)?,
                    album: r.get(3)?,
                    has_cover: r.get(4)?,
                    plays: r.get(5)?,
                    listened_ms: r.get(6)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;

        let mut ta_stmt = c.prepare(&format!(
            "SELECT t.artist, COUNT(*) AS plays, COALESCE(SUM(pe.listened_ms), 0) AS listened_ms
             FROM play_events pe
             JOIN tracks t ON t.id = pe.track_id
             WHERE pe.user_id = ?1 AND pe.started_at >= ?2 AND t.library_id IN ({libs_in})
             GROUP BY t.artist
             ORDER BY listened_ms DESC, plays DESC
             LIMIT 12"
        ))?;
        let top_artists: Vec<TopArtistStat> = ta_stmt
            .query_map(params_from_iter(base_values.clone()), |r| {
                Ok(TopArtistStat {
                    artist: r.get(0)?,
                    plays: r.get(1)?,
                    listened_ms: r.get(2)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;

        let mut daily_stmt = c.prepare(&format!(
            "SELECT day, plays, listened_ms FROM (
                SELECT strftime('%Y-%m-%d', pe.started_at, 'unixepoch') AS day,
                       COUNT(*) AS plays, COALESCE(SUM(pe.listened_ms), 0) AS listened_ms
                FROM play_events pe
                JOIN tracks t ON t.id = pe.track_id
                WHERE pe.user_id = ?1 AND pe.started_at >= ?2 AND t.library_id IN ({libs_in})
                GROUP BY day
                ORDER BY day DESC
                LIMIT 60
             ) ORDER BY day ASC"
        ))?;
        let daily: Vec<DailyActivity> = daily_stmt
            .query_map(params_from_iter(base_values.clone()), |r| {
                Ok(DailyActivity {
                    day: r.get(0)?,
                    plays: r.get(1)?,
                    listened_ms: r.get(2)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;

        Ok(serde_json::json!({
            "range": range,
            "total_plays": total_plays,
            "total_listened_ms": total_listened_ms,
            "completed_plays": completed_plays,
            "top_tracks": top_tracks,
            "top_artists": top_artists,
            "daily": daily,
        }))
    });

    match res {
        Ok(payload) => (StatusCode::OK, Json(payload)).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn get_track_stats(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> impl IntoResponse {
    match state
        .db
        .with_conn(|c| track_accessible_with_conn(c, &user.id, &track_id))
    {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::NOT_FOUND,
                Json(serde_json::json!({ "error": "track_not_found" })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    }
    let res = state.db.with_conn(|c| {
        c.query_row(
            "SELECT COUNT(*), COALESCE(SUM(listened_ms), 0), COALESCE(SUM(completed), 0), MAX(started_at)
             FROM play_events WHERE user_id = ?1 AND track_id = ?2",
            params![user.id, track_id],
            |r| {
                Ok(serde_json::json!({
                    "track_id": track_id,
                    "plays": r.get::<_, i64>(0)?,
                    "listened_ms": r.get::<_, i64>(1)?,
                    "completed": r.get::<_, i64>(2)?,
                    "last_played_at": r.get::<_, Option<i64>>(3)?,
                }))
            },
        )
    });

    match res {
        Ok(payload) => (StatusCode::OK, Json(payload)).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn post_now_playing(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<NowPlayingInput>,
) -> impl IntoResponse {
    if let Some(ref track_id) = body.track_id {
        match state
            .db
            .with_conn(|c| track_accessible_with_conn(c, &user.id, track_id))
        {
            Ok(true) => {}
            Ok(false) => {
                return (
                    StatusCode::NOT_FOUND,
                    Json(serde_json::json!({ "error": "track_not_found" })),
                )
                    .into_response();
            }
            Err(err) => {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(serde_json::json!({ "error": err.to_string() })),
                )
                    .into_response();
            }
        }
    }
    let now = now_unix();
    let speed = body.speed.clamp(0.5, 2.0);
    let res = state.db.with_conn(|c| {
        c.execute(
            "INSERT INTO now_playing (user_id, track_id, position_ms, speed, playing, source, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(user_id) DO UPDATE SET
               track_id = excluded.track_id,
               position_ms = excluded.position_ms,
               speed = excluded.speed,
               playing = excluded.playing,
               source = excluded.source,
               updated_at = excluded.updated_at",
            params![
                user.id,
                body.track_id,
                body.position_ms.max(0),
                speed,
                if body.playing { 1 } else { 0 },
                body.source,
                now,
            ],
        )
    });

    match res {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

pub async fn get_now_playing(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_conn(|c| {
        struct Row {
            track_id: Option<String>,
            position_ms: i64,
            speed: f64,
            playing: bool,
            source: String,
            updated_at: i64,
            title: Option<String>,
            artist: Option<String>,
            album: Option<String>,
            duration_ms: Option<i64>,
        }
        let row: Option<Row> = c
            .query_row(
                "SELECT np.track_id, np.position_ms, np.speed, np.playing, np.source, np.updated_at,
                        t.title, t.artist, t.album, t.duration_ms
                 FROM now_playing np
                 LEFT JOIN tracks t ON t.id = np.track_id
                 WHERE np.user_id = ?1",
                params![user.id],
                |r| {
                    Ok(Row {
                        track_id: r.get(0)?,
                        position_ms: r.get(1)?,
                        speed: r.get(2)?,
                        playing: r.get::<_, i64>(3)? != 0,
                        source: r.get(4)?,
                        updated_at: r.get(5)?,
                        title: r.get(6)?,
                        artist: r.get(7)?,
                        album: r.get(8)?,
                        duration_ms: r.get(9)?,
                    })
                },
            )
            .optional()?;

        let Some(r) = row else {
            return Ok(serde_json::json!({ "playing": false, "track_id": null }));
        };
        if let Some(ref track_id) = r.track_id
            && !track_accessible_with_conn(c, &user.id, track_id)?
        {
            return Ok(serde_json::json!({ "playing": false, "track_id": null }));
        }

        let elapsed_ms = ((now - r.updated_at).max(0) as f64 * 1000.0 * r.speed) as i64;
        let carried = if r.playing {
            let pos = r.position_ms + elapsed_ms;
            if let Some(dur) = r.duration_ms {
                pos.min(dur)
            } else {
                pos
            }
        } else {
            r.position_ms
        };

        Ok(serde_json::json!({
            "track_id": r.track_id,
            "title": r.title,
            "artist": r.artist,
            "album": r.album,
            "duration_ms": r.duration_ms,
            "position_ms": carried,
            "speed": r.speed,
            "playing": r.playing,
            "source": r.source,
            "updated_at": r.updated_at,
        }))
    });

    match res {
        Ok(payload) => (StatusCode::OK, Json(payload)).into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}
