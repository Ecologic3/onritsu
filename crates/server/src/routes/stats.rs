use crate::AppState;
use crate::artists::Artists;
use crate::auth::{AuthUser, accessible_library_ids, hash_token, track_accessible_with_conn};
use crate::library::now_unix;
use crate::routes::internal_error;
use crate::routes::playlists::track_visible_with_conn;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{Connection, OptionalExtension, params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use uuid::Uuid;

const TOP_ARTISTS: usize = 12;
const DAY_SECS: i64 = 86_400;
/// 2000-01-01. Anything earlier is a device clock that was never set.
const EARLIEST_PLAY: i64 = 946_684_800;
/// How far a device clock may run ahead.
const CLOCK_SKEW_SECS: i64 = 300;
/// Presence outlives the calculated end of a track by this much before it counts as over.
const NOW_PLAYING_GRACE_MS: i64 = 30_000;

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

/// Longest id and source of a play that are stored as they are.
const MAX_PLAY_TEXT: usize = 64;

/// Clients repeat a batch that was refused, so a source that is too long is only cut.
fn short_source(source: &str) -> String {
    source.chars().take(MAX_PLAY_TEXT).collect()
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
    /// Minutes east of UTC, for the days of the daily buckets.
    pub tz_offset_minutes: Option<i64>,
}

#[derive(Serialize)]
pub struct TrackPlays {
    pub track_id: String,
    pub title: String,
    pub artist: String,
    pub album: Option<String>,
    pub cover_hash: Option<String>,
    pub plays: i64,
    pub listened_ms: i64,
}

#[derive(Serialize)]
pub struct ArtistPlays {
    pub artist: String,
    pub plays: i64,
    pub listened_ms: i64,
    /// Places in the list of tracks, the most played first.
    pub tracks: Vec<usize>,
}

#[derive(Serialize)]
pub struct DayPlays {
    pub day: String,
    /// The place in the list of tracks, the plays and the milliseconds listened.
    pub tracks: Vec<(usize, i64, i64)>,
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

pub(crate) fn is_possible_start(started_at: i64, now: i64) -> bool {
    (EARLIEST_PLAY..=now + CLOCK_SKEW_SECS).contains(&started_at)
}

/// Returns `(started_at, listened_ms, duration_ms)` within possible bounds, so that one wrong clock
/// or counter cannot distort every total. `track_ms` is the length the library knows, 0 if none.
pub(crate) fn clamp_play(
    now: i64,
    started_at: i64,
    listened_ms: i64,
    duration_ms: i64,
    track_ms: i64,
) -> (i64, i64, i64) {
    const DAY_MS: i64 = DAY_SECS * 1000;
    let started_at = if is_possible_start(started_at, now) { started_at } else { now };
    let duration_ms = duration_ms.clamp(0, DAY_MS);
    // At the slowest speed, 0.5x, a full listen takes twice the length of the track.
    let longest = match if track_ms > 0 { track_ms } else { duration_ms } {
        0 => DAY_MS,
        length => length.saturating_mul(2),
    };
    (started_at, listened_ms.clamp(0, longest), duration_ms)
}

/// Returns 0 when the track is not for this user or the play was sent before.
pub(super) fn insert_play(c: &Connection, user_id: &str, ev: &PlayEventInput, now: i64) -> rusqlite::Result<usize> {
    // A play of a track that went missing since is still history, so it is kept.
    if !track_accessible_with_conn(c, user_id, &ev.track_id)? {
        return Ok(0);
    }
    let track_ms: i64 = c.query_row(
        "SELECT duration_ms FROM tracks WHERE id = ?1",
        params![ev.track_id],
        |r| r.get(0),
    )?;
    let (started_at, listened_ms, duration_ms) =
        clamp_play(now, ev.started_at, ev.listened_ms, ev.duration_ms, track_ms);
    let id = ev
        .id
        .clone()
        .filter(|s| !s.trim().is_empty())
        // The hash is as good for telling that a play was sent before.
        .map(|s| if s.len() > MAX_PLAY_TEXT { hash_token(&s) } else { s })
        .unwrap_or_else(|| Uuid::now_v7().to_string());
    c.execute(
        "INSERT OR IGNORE INTO play_events
         (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        params![
            id,
            user_id,
            ev.track_id,
            started_at,
            listened_ms,
            duration_ms,
            if ev.completed { 1 } else { 0 },
            if ev.skipped { 1 } else { 0 },
            short_source(&ev.source),
        ],
    )
}

pub async fn record_plays(
    State(state): State<AppState>,
    user: AuthUser,
    Json(body): Json<RecordPlaysRequest>,
) -> impl IntoResponse {
    let now = now_unix();
    let res = state.db.with_tx(|tx| {
        let mut recorded = 0usize;
        for ev in &body.plays {
            recorded += insert_play(tx, &user.id, ev, now)?;
        }
        Ok(recorded)
    });

    match res {
        Ok(recorded) => (StatusCode::OK, Json(serde_json::json!({ "recorded": recorded }))).into_response(),
        Err(err) => internal_error("record_plays", err),
    }
}

/// The first second of a range. Ranges are whole days where the user is: 7 days, 5 weeks from Monday or
/// 12 months, each with the running one.
fn range_start(c: &rusqlite::Connection, range: &str, now: i64, tz_offset_secs: i64) -> rusqlite::Result<i64> {
    let steps = match range {
        "week" => "'start of day', '-6 days'",
        "month" => "'start of day', 'weekday 0', '-34 days'",
        "year" => "'start of month', '-11 months'",
        _ => return Ok(0),
    };
    let sql = format!("SELECT CAST(strftime('%s', ?1, 'unixepoch', {steps}) AS INTEGER)");
    Ok(c.query_row(&sql, [now + tz_offset_secs], |r| r.get::<_, i64>(0))? - tz_offset_secs)
}

pub async fn get_stats(
    State(state): State<AppState>,
    user: AuthUser,
    Query(query): Query<StatsQuery>,
) -> impl IntoResponse {
    let now = now_unix();
    let range = query.range.as_deref().unwrap_or("month");
    let tz_offset_secs = query.tz_offset_minutes.unwrap_or(0).clamp(-14 * 60, 14 * 60) * 60;

    let allowed_libs = match accessible_library_ids(&state.db, &user) {
        Ok(ids) => ids,
        Err(err) => return internal_error("get_stats", err),
    };
    if allowed_libs.is_empty() {
        return (
            StatusCode::OK,
            Json(serde_json::json!({
                "range": range,
                "total_plays": 0,
                "skipped_plays": 0,
                "total_listened_ms": 0,
                "completed_plays": 0,
                "tracks": [],
                "artists": [],
                "days": [],
            })),
        )
            .into_response();
    }
    // Play events of user ?1 since ?2, without future ones that older versions let through.
    let source = format!(
        "FROM play_events pe
         JOIN tracks t ON t.id = pe.track_id
         WHERE pe.user_id = ?1 AND pe.started_at BETWEEN ?2 AND ?3
           AND t.missing_since IS NULL AND t.library_id IN ({})",
        vec!["?"; allowed_libs.len()].join(", ")
    );

    let res = state.db.read(|c| {
        let since = range_start(c, range, now, tz_offset_secs)?;
        let mut base_values: Vec<rusqlite::types::Value> =
            vec![user.id.clone().into(), since.into(), (now + DAY_SECS).into()];
        base_values.extend(allowed_libs.iter().cloned().map(Into::into));

        // Time spent on a track counts even when it was skipped in the end. The play does not.
        let (total_plays, skipped_plays, total_listened_ms, completed_plays): (i64, i64, i64, i64) = c
            .query_row(
                &format!(
                    "SELECT COALESCE(SUM(pe.skipped = 0), 0), COALESCE(SUM(pe.skipped <> 0), 0),
                            COALESCE(SUM(pe.listened_ms), 0),
                            COALESCE(SUM(pe.completed <> 0 AND pe.skipped = 0), 0)
                     {source}"
                ),
                params_from_iter(base_values.clone()),
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )?;

        let tracks: Vec<TrackPlays> = c
            .prepare(&format!(
                "SELECT t.id, t.title, t.artist, t.album, t.cover_hash,
                        COUNT(*) AS plays, COALESCE(SUM(pe.listened_ms), 0) AS listened_ms
                 {source} AND pe.skipped = 0
                 GROUP BY t.id
                 ORDER BY plays DESC, listened_ms DESC, t.id"
            ))?
            .query_map(params_from_iter(base_values.clone()), |r| {
                Ok(TrackPlays {
                    track_id: r.get(0)?,
                    title: r.get(1)?,
                    artist: r.get(2)?,
                    album: r.get(3)?,
                    cover_hash: r.get(4)?,
                    plays: r.get(5)?,
                    listened_ms: r.get(6)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;

        let names = Artists::of_libraries(c, &allowed_libs)?;
        let mut by_artist: HashMap<&str, ArtistPlays> = HashMap::new();
        for (place, track) in tracks.iter().enumerate() {
            for key in names.keys_of(&track.artist) {
                let artist = by_artist.entry(key).or_insert_with(|| ArtistPlays {
                    artist: names.name_of(key).to_string(),
                    plays: 0,
                    listened_ms: 0,
                    tracks: Vec::new(),
                });
                artist.plays += track.plays;
                artist.listened_ms += track.listened_ms;
                artist.tracks.push(place);
            }
        }
        let mut artists: Vec<ArtistPlays> = by_artist.into_values().collect();
        artists.sort_by(|a, b| (b.plays, b.listened_ms).cmp(&(a.plays, a.listened_ms)).then_with(|| a.artist.cmp(&b.artist)));
        artists.truncate(TOP_ARTISTS);

        let places: HashMap<&str, usize> = tracks.iter().enumerate().map(|(i, t)| (t.track_id.as_str(), i)).collect();
        let mut day_stmt = c.prepare(&format!(
            "SELECT strftime('%Y-%m-%d', pe.started_at + ({tz_offset_secs}), 'unixepoch') AS day, t.id,
                    COUNT(*), COALESCE(SUM(pe.listened_ms), 0)
             {source} AND pe.skipped = 0
             GROUP BY day, t.id
             ORDER BY day"
        ))?;
        let mut days: Vec<DayPlays> = Vec::new();
        let mut rows = day_stmt.query(params_from_iter(base_values.clone()))?;
        while let Some(r) = rows.next()? {
            let day: String = r.get(0)?;
            if days.last().is_none_or(|last| last.day != day) {
                days.push(DayPlays { day, tracks: Vec::new() });
            }
            let id: String = r.get(1)?;
            if let (Some(last), Some(&place)) = (days.last_mut(), places.get(id.as_str())) {
                last.tracks.push((place, r.get(2)?, r.get(3)?));
            }
        }
        for day in &mut days {
            day.tracks.sort_by_key(|&(place, plays, _)| (-plays, place));
        }

        Ok(serde_json::json!({
            "range": range,
            "total_plays": total_plays,
            "skipped_plays": skipped_plays,
            "total_listened_ms": total_listened_ms,
            "completed_plays": completed_plays,
            "tracks": tracks,
            "artists": artists,
            "days": days,
        }))
    }).await;

    match res {
        Ok(payload) => (StatusCode::OK, Json(payload)).into_response(),
        Err(err) => internal_error("get_stats", err),
    }
}

pub async fn get_track_stats(
    State(state): State<AppState>,
    user: AuthUser,
    Path(track_id): Path<String>,
) -> impl IntoResponse {
    match state
        .db
        .with_conn(|c| track_visible_with_conn(c, &user.id, &track_id))
    {
        Ok(true) => {}
        Ok(false) => {
            return (
                StatusCode::NOT_FOUND,
                Json(serde_json::json!({ "error": "track_not_found" })),
            )
                .into_response();
        }
        Err(err) => return internal_error("get_track_stats", err),
    }
    let res = state.db.with_conn(|c| {
        c.query_row(
            "SELECT COALESCE(SUM(skipped = 0), 0), COALESCE(SUM(skipped <> 0), 0),
                    COALESCE(SUM(listened_ms), 0), COALESCE(SUM(completed <> 0 AND skipped = 0), 0),
                    MAX(CASE WHEN skipped = 0 THEN started_at END)
             FROM play_events WHERE user_id = ?1 AND track_id = ?2",
            params![user.id, track_id],
            |r| {
                Ok(serde_json::json!({
                    "track_id": track_id,
                    "plays": r.get::<_, i64>(0)?,
                    "skipped_plays": r.get::<_, i64>(1)?,
                    "listened_ms": r.get::<_, i64>(2)?,
                    "completed": r.get::<_, i64>(3)?,
                    "last_played_at": r.get::<_, Option<i64>>(4)?,
                }))
            },
        )
    });

    match res {
        Ok(payload) => (StatusCode::OK, Json(payload)).into_response(),
        Err(err) => internal_error("get_track_stats", err),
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
            .with_conn(|c| track_visible_with_conn(c, &user.id, track_id))
        {
            Ok(true) => {}
            Ok(false) => {
                return (
                    StatusCode::NOT_FOUND,
                    Json(serde_json::json!({ "error": "track_not_found" })),
                )
                    .into_response();
            }
            Err(err) => return internal_error("post_now_playing", err),
        }
    }
    match state.db.with_conn(|c| store_now_playing(c, &user.id, &body, now_unix())) {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => internal_error("post_now_playing", err),
    }
}

pub(super) fn store_now_playing(
    c: &Connection,
    user_id: &str,
    report: &NowPlayingInput,
    now: i64,
) -> rusqlite::Result<usize> {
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
            user_id,
            report.track_id,
            report.position_ms.max(0),
            report.speed.clamp(0.5, 2.0),
            if report.playing && report.track_id.is_some() { 1 } else { 0 },
            short_source(&report.source),
            now,
        ],
    )
}

/// Moves a reported position on by the time since the report. A client that vanished never says it
/// stopped, so playback counts as over once the track must have ended.
fn carry_now_playing(elapsed_ms: i64, position_ms: i64, duration_ms: i64, speed: f64) -> (i64, bool) {
    let position = position_ms.saturating_add((elapsed_ms as f64 * speed) as i64);
    let remaining_ms = ((duration_ms - position_ms).max(0) as f64 / speed) as i64;
    (
        position.min(duration_ms),
        elapsed_ms <= remaining_ms + NOW_PLAYING_GRACE_MS,
    )
}

pub async fn get_now_playing(State(state): State<AppState>, user: AuthUser) -> impl IntoResponse {
    match state.db.with_conn(|c| now_playing(c, &user.id, now_unix())) {
        Ok(payload) => (StatusCode::OK, Json(payload)).into_response(),
        Err(err) => internal_error("get_now_playing", err),
    }
}

pub(super) fn now_playing(c: &Connection, user_id: &str, now: i64) -> rusqlite::Result<serde_json::Value> {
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
        public_cover_url: Option<String>,
    }
    let row: Option<Row> = c
        .query_row(
            "SELECT np.track_id, np.position_ms, np.speed, np.playing, np.source, np.updated_at,
                    t.title, t.artist, t.album, t.duration_ms, t.public_cover_url
             FROM now_playing np
             LEFT JOIN tracks t ON t.id = np.track_id
             WHERE np.user_id = ?1",
            params![user_id],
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
                    public_cover_url: r.get(10)?,
                })
            },
        )
        .optional()?;

    let Some(r) = row else {
        return Ok(serde_json::json!({ "playing": false, "track_id": null }));
    };
    if let Some(ref track_id) = r.track_id
        && !track_visible_with_conn(c, user_id, track_id)?
    {
        return Ok(serde_json::json!({ "playing": false, "track_id": null }));
    }

    let (position_ms, playing) = if r.playing {
        carry_now_playing(
            (now - r.updated_at).max(0) * 1000,
            r.position_ms,
            r.duration_ms.unwrap_or(0),
            r.speed,
        )
    } else {
        (r.position_ms, false)
    };

    Ok(serde_json::json!({
        "track_id": r.track_id,
        "title": r.title,
        "artist": r.artist,
        "album": r.album,
        "duration_ms": r.duration_ms,
        "public_cover_url": r.public_cover_url,
        "position_ms": position_ms,
        "speed": r.speed,
        "playing": playing,
        "source": r.source,
        "updated_at": r.updated_at,
    }))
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
        _music: tempfile::TempDir,
        state: AppState,
        app: Router,
        token: String,
        tracks: Vec<String>,
    }

    impl Fixture {
        /// A library with tracks "0", "1" and "2" that claim to be 200 seconds long.
        async fn new() -> Self {
            let (data, state) = test_state();
            let music = tempfile::tempdir().unwrap();
            for name in ["0", "1", "2"] {
                std::fs::write(music.path().join(format!("{name}.wav")), minimal_wav_bytes()).unwrap();
            }
            let lib = library::create_library(&state.db, "Music", music.path(), None, true).unwrap();
            library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
            let tracks = state
                .db
                .with_conn(|c| {
                    c.execute("UPDATE tracks SET duration_ms = 200000, artist = 'Artist ' || title", [])?;
                    let mut stmt = c.prepare("SELECT id FROM tracks ORDER BY rel_path")?;
                    stmt.query_map([], |r| r.get(0))?.collect()
                })
                .unwrap();
            let app = build_app(state.clone());
            let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
            Self {
                _data: data,
                _music: music,
                state,
                app,
                token,
                tracks,
            }
        }

        async fn call(&self, method: &str, uri: &str, body: Value) -> (StatusCode, Value) {
            let uri = format!("/api/v1{uri}");
            let res = send(&self.app, method, &uri, Some(&self.token), None, Some(body)).await;
            let status = res.status();
            let has_json = res.headers().contains_key(header::CONTENT_TYPE);
            (status, if has_json { json_body(res).await } else { Value::Null })
        }

        async fn play(&self, track: usize, started_at: i64, listened_ms: i64, skipped: bool) {
            let (status, body) = self
                .call(
                    "POST",
                    "/plays",
                    json!({ "plays": [{
                        "track_id": self.tracks[track],
                        "started_at": started_at,
                        "listened_ms": listened_ms,
                        "duration_ms": 200_000,
                        "completed": !skipped,
                        "skipped": skipped,
                    }] }),
                )
                .await;
            assert_eq!((status, body), (StatusCode::OK, json!({ "recorded": 1 })));
        }

        async fn stats(&self, query: &str) -> Value {
            let (status, body) = self.call("GET", &format!("/stats?{query}"), Value::Null).await;
            assert_eq!(status, StatusCode::OK);
            body
        }

        fn sql(&self, sql: &str, args: impl rusqlite::Params) {
            self.state.db.with_conn(|c| c.execute(sql, args)).unwrap();
        }
    }

    #[tokio::test]
    async fn a_play_counts_for_every_artist_of_the_song() {
        let f = Fixture::new().await;
        f.sql("UPDATE tracks SET artist = 'Ado' WHERE id = ?1", [&f.tracks[0]]);
        f.sql("UPDATE tracks SET artist = 'Someone feat. Ado' WHERE id = ?1", [&f.tracks[1]]);
        f.play(0, now_unix(), 100_000, false).await;
        f.play(1, now_unix(), 200_000, false).await;
        let stats = f.stats("range=week").await;
        assert_eq!(stats["total_plays"], 2);
        // The second track was listened to longer, so it comes first.
        assert_eq!(stats["tracks"][0]["track_id"], f.tracks[1]);
        assert_eq!(stats["artists"], json!([
            { "artist": "Ado", "plays": 2, "listened_ms": 300_000, "tracks": [0, 1] },
            { "artist": "Someone", "plays": 1, "listened_ms": 200_000, "tracks": [0] },
        ]));
    }

    #[tokio::test]
    async fn skipped_plays_are_counted_apart() {
        let f = Fixture::new().await;
        let now = now_unix();
        f.play(0, now, 200_000, false).await;
        f.play(1, now, 60_000, true).await;
        f.play(1, now, 30_000, true).await;

        let stats = f.stats("range=week").await;
        assert_eq!(stats["total_plays"], 1);
        assert_eq!(stats["skipped_plays"], 2);
        assert_eq!(stats["completed_plays"], 1);
        assert_eq!(stats["total_listened_ms"], 290_000);
        assert_eq!(stats["tracks"].as_array().unwrap().len(), 1);
        assert_eq!(stats["tracks"][0]["track_id"], f.tracks[0]);
        assert_eq!(stats["artists"].as_array().unwrap().len(), 1);
        assert_eq!(stats["days"].as_array().unwrap().len(), 1);
        assert_eq!(stats["days"][0]["tracks"], json!([[0, 1, 200_000]]));

        let (_, track) = f.call("GET", &format!("/stats/tracks/{}", f.tracks[1]), Value::Null).await;
        assert_eq!(track["plays"], 0);
        assert_eq!(track["skipped_plays"], 2);
        assert_eq!(track["last_played_at"], Value::Null);
    }

    #[tokio::test]
    async fn plays_of_missing_tracks_are_kept_but_hidden() {
        let f = Fixture::new().await;
        f.play(0, now_unix(), 200_000, false).await;
        f.sql("UPDATE tracks SET missing_since = 1 WHERE id = ?1", params![f.tracks[0]]);
        // An offline client delivers a play after the file went away.
        f.play(0, now_unix(), 100_000, false).await;
        f.play(1, now_unix(), 1000, false).await;

        let stats = f.stats("range=all").await;
        assert_eq!(stats["total_plays"], 1);
        assert!(!stats.to_string().contains(&f.tracks[0]));
        let uri = format!("/stats/tracks/{}", f.tracks[0]);
        assert_eq!(f.call("GET", &uri, Value::Null).await.0, StatusCode::NOT_FOUND);

        f.sql("UPDATE tracks SET missing_since = NULL", []);
        assert_eq!(f.stats("range=all").await["total_plays"], 3);
    }

    #[tokio::test]
    async fn impossible_times_are_clamped_and_old_ones_do_not_break_stats() {
        let f = Fixture::new().await;
        let now = now_unix();
        f.play(0, now * 1000, i64::MAX, false).await;
        f.play(0, -5, i64::MIN, false).await;
        // Stored by a version that accepted anything. The day of this one is NULL.
        f.sql(
            "INSERT INTO play_events (id, user_id, track_id, started_at, listened_ms, duration_ms)
             SELECT 'old', id, ?1, ?2, 1, 1 FROM users",
            params![f.tracks[0], now * 1000],
        );

        let stats = f.stats("range=week").await;
        assert_eq!(stats["total_plays"], 2);
        assert_eq!(stats["total_listened_ms"], 400_000);
        assert_eq!(stats["days"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn clamps_plays_to_what_is_possible() {
        let now = 1_800_000_000;
        let started = |at| clamp_play(now, at, 0, 0, 0).0;
        assert_eq!(started(now - 86_400), now - 86_400);
        assert_eq!(started(now + 60), now + 60);
        for wrong in [now + 3600, now * 1000, 0, -1, i64::MAX, i64::MIN] {
            assert_eq!(started(wrong), now);
        }
        let listened = |ms, duration, track| clamp_play(now, now, ms, duration, track).1;
        assert_eq!(listened(150_000, 100_000, 100_000), 150_000);
        assert_eq!(listened(900_000, 900_000, 100_000), 200_000);
        assert_eq!(listened(900_000, 100_000, 0), 200_000);
        assert_eq!(listened(i64::MAX, 0, 0), DAY_SECS * 1000);
        assert_eq!(listened(-1, 0, 0), 0);
    }

    #[tokio::test]
    async fn daily_buckets_follow_the_clients_time_zone() {
        let f = Fixture::new().await;
        // The last UTC midnight, plus and minus half an hour.
        let midnight = now_unix() / DAY_SECS * DAY_SECS - DAY_SECS;
        f.play(0, midnight - 1800, 1000, false).await;
        f.play(0, midnight + 1800, 1000, false).await;
        let days = |stats: Value| -> Vec<i64> {
            stats["days"].as_array().unwrap().iter().map(|d| d["tracks"][0][1].as_i64().unwrap()).collect()
        };
        assert_eq!(days(f.stats("range=week").await), [1, 1]);
        assert_eq!(days(f.stats("range=week&tz_offset_minutes=60").await), [2]);
        assert_eq!(days(f.stats("range=week&tz_offset_minutes=-60").await), [2]);
        assert_eq!(days(f.stats("range=week&tz_offset_minutes=-9223372036854775808").await), [2]);
    }

    #[tokio::test]
    async fn days_list_their_songs_the_most_played_first() {
        let f = Fixture::new().await;
        let now = now_unix();
        let today = now - now % DAY_SECS;
        for (track, at) in [(0, today - DAY_SECS), (0, today - DAY_SECS), (0, today), (1, today), (1, today)] {
            f.play(track, at, 100_000, false).await;
        }
        let stats = f.stats("range=week").await;
        assert_eq!(stats["tracks"][0]["track_id"], f.tracks[0]);
        let days = stats["days"].as_array().unwrap();
        assert_eq!(days.len(), 2);
        assert_eq!(days[0]["tracks"], json!([[0, 2, 200_000]]));
        assert_eq!(days[1]["tracks"], json!([[1, 2, 200_000], [0, 1, 100_000]]));
    }

    #[test]
    fn ranges_are_whole_days_where_the_user_is() {
        let c = rusqlite::Connection::open_in_memory().unwrap();
        // Saturday, 26 December 2026, 23:30 UTC.
        let now = 1_798_327_800;
        let start = |range, now, offset| -> String {
            let at = range_start(&c, range, now, offset).unwrap() + offset;
            c.query_row("SELECT datetime(?1, 'unixepoch')", [at], |r| r.get(0)).unwrap()
        };
        assert_eq!(start("week", now, 0), "2026-12-20 00:00:00");
        assert_eq!(start("month", now, 0), "2026-11-23 00:00:00");
        assert_eq!(start("year", now, 0), "2026-01-01 00:00:00");
        assert_eq!(range_start(&c, "all", now, 0).unwrap(), 0);
        // Already Sunday in Slovakia, which still belongs to the same week. Monday starts the next.
        assert_eq!(start("week", now, 3600), "2026-12-21 00:00:00");
        assert_eq!(start("month", now, 3600), "2026-11-23 00:00:00");
        assert_eq!(start("month", now + DAY_SECS, 3600), "2026-11-30 00:00:00");
    }

    #[test]
    fn now_playing_ends_with_the_track() {
        // 100 s into a 200 s track.
        assert_eq!(carry_now_playing(50_000, 100_000, 200_000, 1.0), (150_000, true));
        assert_eq!(carry_now_playing(130_000, 100_000, 200_000, 1.0), (200_000, true));
        assert_eq!(carry_now_playing(131_000, 100_000, 200_000, 1.0), (200_000, false));
        assert_eq!(carry_now_playing(80_000, 100_000, 200_000, 2.0), (200_000, true));
        assert_eq!(carry_now_playing(81_000, 100_000, 200_000, 2.0), (200_000, false));
        assert_eq!(carry_now_playing(229_000, 100_000, 200_000, 0.5), (200_000, true));
    }

    #[tokio::test]
    async fn now_playing_expires_and_hides_missing_tracks() {
        let f = Fixture::new().await;
        let report = json!({ "track_id": f.tracks[0], "position_ms": 0, "playing": true });
        assert_eq!(f.call("POST", "/now-playing", report.clone()).await.0, StatusCode::NO_CONTENT);
        assert_eq!(f.call("GET", "/now-playing", Value::Null).await.1["playing"], true);

        f.sql("UPDATE now_playing SET updated_at = updated_at - 231", []);
        let (_, body) = f.call("GET", "/now-playing", Value::Null).await;
        assert_eq!(body["playing"], false);
        assert_eq!(body["track_id"], f.tracks[0]);

        f.call("POST", "/now-playing", report.clone()).await;
        f.sql("UPDATE tracks SET missing_since = 1", []);
        let (_, body) = f.call("GET", "/now-playing", Value::Null).await;
        assert_eq!(body, json!({ "playing": false, "track_id": null }));
        assert_eq!(f.call("POST", "/now-playing", report).await.0, StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn database_errors_stay_on_the_server() {
        let f = Fixture::new().await;
        f.sql("DROP TABLE play_events", []);
        let (status, body) = f.call("GET", "/stats", Value::Null).await;
        assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
        assert_eq!(body, json!({ "error": "internal_error" }));
    }

    #[tokio::test]
    async fn long_ids_and_sources_are_shortened_and_still_told_apart() {
        let f = Fixture::new().await;
        let long = "x".repeat(100_000);
        let play = |id: &str| {
            json!({ "id": id, "track_id": f.tracks[0], "started_at": now_unix(), "listened_ms": 1000,
                    "duration_ms": 200_000, "source": long })
        };
        for (id, recorded) in [(long.clone(), 1), (long.clone(), 0), (format!("{long}y"), 1), ("short".into(), 1)] {
            let (status, body) = f.call("POST", "/plays", json!({ "plays": [play(&id)] })).await;
            assert_eq!((status, &body["recorded"]), (StatusCode::OK, &json!(recorded)));
        }
        f.call("POST", "/now-playing", json!({ "track_id": f.tracks[0], "source": long })).await;
        let longest: (i64, i64, i64) = f
            .state
            .db
            .with_conn(|c| {
                c.query_row(
                    "SELECT MAX(LENGTH(p.id)), MAX(LENGTH(p.source)), MAX(LENGTH(n.source))
                     FROM play_events p, now_playing n",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
            })
            .unwrap();
        assert_eq!(longest, (64, 64, 64));
    }
}
