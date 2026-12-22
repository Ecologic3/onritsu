use crate::AppState;
use crate::auth::{AuthUser, user_can_access_library};
use crate::library::now_unix;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::Json;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use unicode_normalization::UnicodeNormalization;

#[derive(Deserialize)]
pub struct LyricsQuery {
    #[serde(default)]
    pub allow_lrclib: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncedLine {
    pub t: f64,
    pub text: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct LyricsResponse {
    pub found: bool,
    pub source: String,
    pub instrumental: bool,
    pub synced: Vec<SyncedLine>,
    pub plain: Option<String>,
}

/// Parses standard LRC timestamps (`[mm:ss.xx] lyric text`) into sorted [`SyncedLine`] entries.
pub fn parse_lrc(raw: &str) -> Vec<SyncedLine> {
    let mut out = Vec::new();
    for line in raw.lines() {
        let mut rest = line.trim();
        let mut stamps = Vec::new();
        while let Some(after_open) = rest.strip_prefix('[') {
            let Some(close) = after_open.find(']') else {
                break;
            };
            let tag = &after_open[..close];
            if let Some(secs) = parse_lrc_timestamp(tag) {
                stamps.push(secs);
                rest = &after_open[close + 1..];
            } else {
                break;
            }
        }
        if !stamps.is_empty() {
            let text = rest.trim().to_string();
            for t in stamps {
                out.push(SyncedLine {
                    t,
                    text: text.clone(),
                });
            }
        }
    }
    out.sort_by(|a, b| a.t.total_cmp(&b.t));
    out
}

fn parse_lrc_timestamp(tag: &str) -> Option<f64> {
    let (m_str, s_str) = tag.split_once(':')?;
    let mins: f64 = m_str.trim().parse().ok()?;
    let secs: f64 = s_str.trim().parse().ok()?;
    if mins.is_finite() && secs.is_finite() && mins >= 0.0 && secs >= 0.0 {
        Some((mins * 60.0 + secs * 100.0 / 100.0).max(0.0))
    } else {
        None
    }
}

struct TrackLyricsMeta {
    library_id: String,
    abs_path: PathBuf,
    title: String,
    artist: String,
    album: Option<String>,
    duration_ms: i64,
}

pub async fn get_track_lyrics(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<LyricsQuery>,
) -> impl IntoResponse {
    let meta = state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.title, t.artist, t.album, t.duration_ms
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1",
            params![id],
            |r| {
                let root: String = r.get(1)?;
                let rel: String = r.get(2)?;
                Ok(TrackLyricsMeta {
                    library_id: r.get(0)?,
                    abs_path: PathBuf::from(root).join(rel),
                    title: r.get(3)?,
                    artist: r.get(4)?,
                    album: r.get(5)?,
                    duration_ms: r.get(6)?,
                })
            },
        )
        .optional()
    });

    let meta = match meta {
        Ok(Some(m)) if user_can_access_library(&state.db, &user, &m.library_id).unwrap_or(false) => m,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": err.to_string() })),
            )
                .into_response();
        }
    };

    // 1. Always check local sidecar .lrc / .txt first (works 100% offline & commercially clean).
    let lrc_path = meta.abs_path.with_extension("lrc");
    if lrc_path.is_file()
        && let Ok(content) = tokio::fs::read_to_string(&lrc_path).await
    {
        let synced = parse_lrc(&content);
        let plain = if synced.is_empty() {
            Some(content.trim().to_string())
        } else {
            Some(
                synced
                    .iter()
                    .map(|l| l.text.as_str())
                    .collect::<Vec<_>>()
                    .join("\n"),
            )
        };
        return (
            StatusCode::OK,
            Json(LyricsResponse {
                found: true,
                source: "local_lrc".to_string(),
                instrumental: false,
                synced,
                plain,
            }),
        )
            .into_response();
    }

    let txt_path = meta.abs_path.with_extension("txt");
    if txt_path.is_file()
        && let Ok(content) = tokio::fs::read_to_string(&txt_path).await
    {
        let trimmed = content.trim().to_string();
        if !trimmed.is_empty() {
            return (
                StatusCode::OK,
                Json(LyricsResponse {
                    found: true,
                    source: "local_txt".to_string(),
                    instrumental: false,
                    synced: Vec::new(),
                    plain: Some(trimmed),
                }),
            )
                .into_response();
        }
    }

    if !query.allow_lrclib {
        return (
            StatusCode::OK,
            Json(LyricsResponse {
                found: false,
                source: "none".to_string(),
                instrumental: false,
                synced: Vec::new(),
                plain: None,
            }),
        )
            .into_response();
    }

    // 2. Check cached LRCLIB lookup (retry negative hits after 24 hours).
    let now = now_unix();
    let cached = state.db.with_conn(|c| {
        struct CacheRow {
            source: String,
            found: bool,
            instrumental: bool,
            synced_json: Option<String>,
            plain_text: Option<String>,
            fetched_at: i64,
        }
        c.query_row(
            "SELECT source, found, instrumental, synced_json, plain_text, fetched_at
             FROM lyrics_cache WHERE track_id = ?1",
            params![id],
            |r| {
                Ok(CacheRow {
                    source: r.get(0)?,
                    found: r.get::<_, i64>(1)? != 0,
                    instrumental: r.get::<_, i64>(2)? != 0,
                    synced_json: r.get(3)?,
                    plain_text: r.get(4)?,
                    fetched_at: r.get(5)?,
                })
            },
        )
        .optional()
    });

    if let Ok(Some(row)) = cached
        && (row.found || now - row.fetched_at < 86_400)
    {
        let synced: Vec<SyncedLine> = row
            .synced_json
            .as_deref()
            .and_then(|s| serde_json::from_str(s).ok())
            .unwrap_or_default();
        return (
            StatusCode::OK,
            Json(LyricsResponse {
                found: row.found,
                source: row.source,
                instrumental: row.instrumental,
                synced,
                plain: row.plain_text,
            }),
        )
            .into_response();
    }

    // 3. Query LRCLIB with NFC-normalized Unicode (fixes decomposed Japanese kana mismatches).
    let fetched = fetch_lrclib(&meta).await;
    let resp = match fetched {
        Some(r) => r,
        None => LyricsResponse {
            found: false,
            source: "lrclib".to_string(),
            instrumental: false,
            synced: Vec::new(),
            plain: None,
        },
    };

    let synced_json = serde_json::to_string(&resp.synced).ok();
    let _ = state.db.with_conn(|c| {
        c.execute(
            "INSERT INTO lyrics_cache (track_id, source, found, instrumental, synced_json, plain_text, fetched_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(track_id) DO UPDATE SET
               source = excluded.source,
               found = excluded.found,
               instrumental = excluded.instrumental,
               synced_json = excluded.synced_json,
               plain_text = excluded.plain_text,
               fetched_at = excluded.fetched_at",
            params![
                id,
                resp.source,
                if resp.found { 1 } else { 0 },
                if resp.instrumental { 1 } else { 0 },
                synced_json,
                resp.plain,
                now,
            ],
        )
    });

    (StatusCode::OK, Json(resp)).into_response()
}

#[derive(Deserialize)]
struct LrclibHit {
    #[serde(default)]
    instrumental: bool,
    #[serde(rename = "syncedLyrics")]
    synced_lyrics: Option<String>,
    #[serde(rename = "plainLyrics")]
    plain_lyrics: Option<String>,
}

async fn fetch_lrclib(meta: &TrackLyricsMeta) -> Option<LyricsResponse> {
    let client = reqwest::Client::builder()
        .user_agent(format!(
            "Onritsu/{} (https://github.com/Ecologic3/onritsu)",
            env!("CARGO_PKG_VERSION")
        ))
        .timeout(std::time::Duration::from_secs(8))
        .build()
        .ok()?;

    let title: String = meta.title.nfc().collect();
    let artist: String = meta.artist.nfc().collect();
    let duration_sec = (meta.duration_ms / 1000).max(1).to_string();

    let mut params = vec![
        ("track_name", title.clone()),
        ("artist_name", artist.clone()),
        ("duration", duration_sec),
    ];
    if let Some(ref album) = meta.album {
        let norm_album: String = album.nfc().collect();
        params.push(("album_name", norm_album));
    }

    if let Ok(res) = client
        .get("https://lrclib.net/api/get")
        .query(&params)
        .send()
        .await
        && res.status().is_success()
        && let Ok(hit) = res.json::<LrclibHit>().await
    {
        return Some(hit_to_response(hit));
    }

    // Fallback search when exact metadata/duration didn't match.
    if let Ok(res) = client
        .get("https://lrclib.net/api/search")
        .query(&[("track_name", title), ("artist_name", artist)])
        .send()
        .await
        && res.status().is_success()
        && let Ok(hits) = res.json::<Vec<LrclibHit>>().await
        && let Some(best) = hits
            .into_iter()
            .find(|h| h.synced_lyrics.is_some())
            .or(None)
    {
        return Some(hit_to_response(best));
    }

    None
}

fn hit_to_response(hit: LrclibHit) -> LyricsResponse {
    let synced = hit
        .synced_lyrics
        .as_deref()
        .map(parse_lrc)
        .unwrap_or_default();
    let plain = hit.plain_lyrics.filter(|s| !s.trim().is_empty());
    let found = hit.instrumental || !synced.is_empty() || plain.is_some();
    LyricsResponse {
        found,
        source: "lrclib".to_string(),
        instrumental: hit.instrumental,
        synced,
        plain,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_synced_lrc_lines() {
        let lrc = "[ar:Artist]\n[00:12.50]First line\n[01:05.00][01:10.25]Chorus\n";
        let lines = parse_lrc(lrc);
        assert_eq!(lines.len(), 3);
        assert!((lines[0].t - 12.5).abs() < 1e-6);
        assert_eq!(lines[0].text, "First line");
        assert!((lines[1].t - 65.0).abs() < 1e-6);
        assert_eq!(lines[2].text, "Chorus");
    }
}
