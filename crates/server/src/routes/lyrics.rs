use crate::AppState;
use crate::auth::{AuthUser, user_can_access_library};
use crate::library::now_unix;
use crate::routes::internal_error;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use encoding_rs::{Encoding, WINDOWS_1250, WINDOWS_1252};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use unicode_normalization::UnicodeNormalization;

const LRCLIB_URL: &str = "https://lrclib.net";
const LRCLIB_SOURCE: &str = "lrclib";
/// Cache entry for a lookup that failed, as opposed to one that found nothing.
const LRCLIB_ERROR_SOURCE: &str = "lrclib_error";
const NOT_FOUND_TTL_SECS: i64 = 24 * 3600;
const ERROR_TTL_SECS: i64 = 60;
/// How far the length of an LRCLIB search hit may be off.
const DURATION_TOLERANCE_MS: f64 = 3000.0;
const MAX_SIDECAR_BYTES: u64 = 1024 * 1024;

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

impl LyricsResponse {
    fn not_found(source: &str) -> Self {
        Self {
            found: false,
            source: source.to_string(),
            instrumental: false,
            synced: Vec::new(),
            plain: None,
        }
    }
}

/// Decodes a sidecar file: UTF-8, UTF-16 with a BOM, or the Windows code pages of Central and
/// Western Europe. `None` when it is none of these.
fn decode_sidecar(bytes: &[u8]) -> Option<String> {
    if let Some((encoding, bom_len)) = Encoding::for_bom(bytes) {
        let (text, _) = encoding.decode_without_bom_handling(&bytes[bom_len..]);
        return Some(text.into_owned());
    }
    let lossy = String::from_utf8_lossy(bytes);
    let broken = lossy.matches('\u{fffd}').count();
    let non_ascii = lossy.chars().filter(|c| !c.is_ascii()).count();
    if broken * 2 <= non_ascii {
        // UTF-8, at worst with a few damaged characters.
        return Some(lossy.into_owned());
    }

    let high = bytes.iter().filter(|b| !b.is_ascii()).count();
    let letters = bytes.iter().filter(|b| b.is_ascii_alphabetic()).count();
    let encoding = if is_central_european(bytes) { WINDOWS_1250 } else { WINDOWS_1252 };
    let (text, _) = encoding.decode_without_bom_handling(bytes);
    // Shift-JIS, GBK and Cyrillic text is mostly high bytes or hits unassigned ones.
    let foreign = high > letters || text.contains(|c| ('\u{80}'..='\u{9f}').contains(&c));
    (!foreign).then(|| text.into_owned())
}

/// Tells Windows-1250 from Windows-1252 by bytes that are letters in the first and, where they
/// stand, make no sense in the second.
fn is_central_european(bytes: &[u8]) -> bool {
    bytes.iter().enumerate().any(|(i, b)| {
        let after_letter = i > 0 && (bytes[i - 1].is_ascii_alphabetic() || bytes[i - 1] >= 0xc0);
        let before_vowel = bytes.get(i + 1).is_some_and(|n| b"aeiouAEIOU".contains(n));
        match b {
            0x8a | 0x8d..=0x8f | 0x9a | 0x9d | 0x9e => true, // Š Ť Ž Ź š ť ž
            0xb3 | 0xb9 | 0xbc | 0xbe | 0xbf => after_letter, // ł ą Ľ ľ ż, in 1252 ³ ¹ ¼ ¾ ¿
            0xc8 | 0xe8 => before_vowel,                      // Č č, in 1252 È è
            _ => false,
        }
    })
}

async fn read_sidecar(path: &std::path::Path) -> Option<String> {
    let meta = tokio::fs::metadata(path).await.ok()?;
    if !meta.is_file() || meta.len() > MAX_SIDECAR_BYTES {
        return None;
    }
    let text = decode_sidecar(&tokio::fs::read(path).await.ok()?)?;
    let trimmed = text.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_string())
}

/// Parses standard LRC timestamps (`[mm:ss.xx] lyric text`) into sorted [`SyncedLine`] entries.
///
/// `[offset:500]` shows all lines half a second earlier. Word stamps (`<mm:ss.xx>`) are left out.
pub fn parse_lrc(raw: &str) -> Vec<SyncedLine> {
    let mut out = Vec::new();
    let mut offset = 0.0;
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
                if let Some(ms) = tag.strip_prefix("offset:").and_then(|v| v.trim().parse::<i64>().ok()) {
                    offset = ms as f64 / 1000.0;
                }
                break;
            }
        }
        if !stamps.is_empty() {
            let text = without_word_stamps(rest);
            for t in stamps {
                out.push(SyncedLine {
                    t,
                    text: text.clone(),
                });
            }
        }
    }
    for line in &mut out {
        line.t = f64::max(line.t - offset, 0.0);
    }
    out.sort_by(|a, b| a.t.total_cmp(&b.t));
    out
}

fn without_word_stamps(text: &str) -> String {
    let mut out = String::new();
    let mut rest = text;
    while let Some(open) = rest.find('<') {
        let stamp = rest[open + 1..].find('>').map(|len| open + 1 + len);
        let end = match stamp {
            Some(close) if parse_lrc_timestamp(&rest[open + 1..close]).is_some() => {
                out.push_str(&rest[..open]);
                close + 1
            }
            _ => {
                out.push_str(&rest[..=open]);
                open + 1
            }
        };
        rest = &rest[end..];
    }
    out.push_str(rest);
    out.split_whitespace().collect::<Vec<_>>().join(" ")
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
    updated_at: i64,
}

pub async fn get_track_lyrics(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<LyricsQuery>,
) -> impl IntoResponse {
    find_lyrics(&state, &user, &id, query.allow_lrclib.then_some(LRCLIB_URL)).await
}

/// `lrclib` is the LRCLIB server to ask when there is no sidecar file, if any.
async fn find_lyrics(state: &AppState, user: &AuthUser, id: &str, lrclib: Option<&str>) -> Response {
    let meta = state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.title, t.artist, t.album, t.duration_ms,
                    t.updated_at
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1 AND t.missing_since IS NULL",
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
                    updated_at: r.get(7)?,
                })
            },
        )
        .optional()
    });

    let meta = match meta {
        Ok(Some(m)) if user_can_access_library(&state.db, user, &m.library_id).unwrap_or(false) => m,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("get_track_lyrics", err),
    };

    // 1. Always check local sidecar .lrc / .txt first (works 100% offline & commercially clean).
    // They are read on every request and never cached, so edits show at once.
    if let Some(content) = read_sidecar(&meta.abs_path.with_extension("lrc")).await {
        let synced = parse_lrc(&content);
        let plain = if synced.is_empty() {
            Some(content)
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

    if let Some(content) = read_sidecar(&meta.abs_path.with_extension("txt")).await {
        return (
            StatusCode::OK,
            Json(LyricsResponse {
                found: true,
                source: "local_txt".to_string(),
                instrumental: false,
                synced: Vec::new(),
                plain: Some(content),
            }),
        )
            .into_response();
    }

    let Some(lrclib) = lrclib else {
        return (StatusCode::OK, Json(LyricsResponse::not_found("none"))).into_response();
    };

    // 2. Check cached LRCLIB lookup (misses are retried after a day, failures after a minute).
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

    // A lookup made for older tags says nothing about the current ones.
    if let Ok(Some(row)) = cached
        && row.fetched_at >= meta.updated_at
        && (row.found || now - row.fetched_at < retry_after_secs(&row.source))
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
    let resp = match fetch_lrclib(lrclib, &meta).await {
        Ok(Some(r)) => r,
        Ok(None) => LyricsResponse::not_found(LRCLIB_SOURCE),
        Err(err) => {
            tracing::warn!("LRCLIB lookup failed: {err}");
            LyricsResponse::not_found(LRCLIB_ERROR_SOURCE)
        }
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

fn retry_after_secs(source: &str) -> i64 {
    if source == LRCLIB_ERROR_SOURCE {
        ERROR_TTL_SECS
    } else {
        NOT_FOUND_TTL_SECS
    }
}

#[derive(Deserialize)]
struct LrclibHit {
    #[serde(rename = "trackName")]
    track_name: Option<String>,
    #[serde(rename = "artistName")]
    artist_name: Option<String>,
    /// Seconds.
    duration: Option<f64>,
    #[serde(default)]
    instrumental: bool,
    #[serde(rename = "syncedLyrics")]
    synced_lyrics: Option<String>,
    #[serde(rename = "plainLyrics")]
    plain_lyrics: Option<String>,
}

/// Lower case letters and digits only, without a guest credit.
fn name_key(raw: &str) -> String {
    let lower: String = raw.nfkc().flat_map(char::to_lowercase).collect();
    let main = ["(feat", "[feat", " feat.", " feat ", "(ft", "[ft", " ft.", " ft "]
        .iter()
        .filter_map(|credit| lower.find(credit))
        .min()
        .map_or(lower.as_str(), |at| &lower[..at]);
    main.chars().filter(|c| c.is_alphanumeric()).collect()
}

/// True when both credits name at least one artist in common.
fn same_artist(a: &str, b: &str) -> bool {
    let names = |raw: &str| -> Vec<String> {
        std::iter::once(raw)
            .chain(raw.split([',', ';', '&', '/']))
            .map(name_key)
            .filter(|key| !key.is_empty())
            .collect()
    };
    let others = names(b);
    names(a).iter().any(|key| others.contains(key))
}

impl LrclibHit {
    /// How far the hit's length is off, or `None` if it is another song or another recording.
    fn distance_ms(&self, meta: &TrackLyricsMeta) -> Option<f64> {
        let title = name_key(self.track_name.as_deref()?);
        if title.is_empty()
            || title != name_key(&meta.title)
            || !same_artist(self.artist_name.as_deref()?, &meta.artist)
        {
            return None;
        }
        let distance = (self.duration? * 1000.0 - meta.duration_ms as f64).abs();
        (meta.duration_ms > 0 && distance <= DURATION_TOLERANCE_MS).then_some(distance)
    }
}

/// `Ok(None)` means LRCLIB answered and has nothing. `Err` means it could not be asked.
async fn fetch_lrclib(base_url: &str, meta: &TrackLyricsMeta) -> reqwest::Result<Option<LyricsResponse>> {
    let client = reqwest::Client::builder()
        .user_agent(format!(
            "Onritsu/{} (https://github.com/Ecologic3/onritsu)",
            env!("CARGO_PKG_VERSION")
        ))
        .timeout(std::time::Duration::from_secs(8))
        .build()?;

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

    let res = client
        .get(format!("{base_url}/api/get"))
        .query(&params)
        .send()
        .await?;
    // 404 is the normal "no exact match", and the search may still know the song.
    if res.status() != StatusCode::NOT_FOUND {
        let hit = hit_to_response(res.error_for_status()?.json::<LrclibHit>().await?);
        if hit.found {
            return Ok(Some(hit));
        }
    }

    // Fallback search when exact metadata/duration didn't match.
    let hits = client
        .get(format!("{base_url}/api/search"))
        .query(&[("track_name", title), ("artist_name", artist)])
        .send()
        .await?
        .error_for_status()?
        .json::<Vec<LrclibHit>>()
        .await?;
    let best = hits
        .into_iter()
        .filter_map(|hit| Some((hit.synced_lyrics.is_none(), hit.distance_ms(meta)?, hit)))
        .min_by(|a, b| a.0.cmp(&b.0).then(a.1.total_cmp(&b.1)))
        .map(|(_, _, hit)| hit_to_response(hit))
        .filter(|hit| hit.found);
    Ok(best)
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
        source: LRCLIB_SOURCE.to_string(),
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
    use crate::library;
    use crate::tests::{json_body, minimal_wav_bytes, test_state};
    use axum::Router;
    use axum::routing::get;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::{Arc, Mutex};

    #[test]
    fn decodes_the_encodings_sidecar_files_really_use() {
        let slovak = "[00:01.00]Môj život, čo láska dá\n[00:02.00]Žltý kôň spí\n";
        let polish = "Był sobie król, a że się bał, poszedł z nią";
        let french = "¿Qué? À la mère, un cœur d'été, très près de l'hôtel";
        for (encoding, text) in [(WINDOWS_1250, slovak), (WINDOWS_1250, polish), (WINDOWS_1252, french)] {
            let (bytes, _, lossy) = encoding.encode(text);
            assert!(!lossy);
            assert_eq!(decode_sidecar(&bytes).as_deref(), Some(text));
        }
        assert_eq!(decode_sidecar(slovak.as_bytes()).as_deref(), Some(slovak));

        let mut damaged = slovak.as_bytes().to_vec();
        damaged.push(0xc5);
        assert!(decode_sidecar(&damaged).unwrap().starts_with(slovak));

        let (japanese, _, _) = encoding_rs::SHIFT_JIS.encode("[00:01.00]夜に駆ける、沈むように\n");
        assert_eq!(decode_sidecar(&japanese), None);
    }

    #[test]
    fn applies_the_offset_and_drops_word_stamps() {
        let lines = parse_lrc("[offset:500]\n[00:00.20]<00:00.20>One <00:00.80>two\n[00:12.00]I <3 you\n");
        assert_eq!(lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>(), ["One two", "I <3 you"]);
        assert_eq!((lines[0].t, lines[1].t), (0.0, 11.5));
    }

    #[test]
    fn a_byte_order_mark_does_not_cost_the_first_line() {
        let text = "[00:01.00]Prvý riadok\n[00:02.00]Druhý\n";
        let utf16 = |bom: [u8; 2], unit: fn(u16) -> [u8; 2]| {
            let mut bytes = bom.to_vec();
            bytes.extend(text.encode_utf16().flat_map(unit));
            bytes
        };
        for bytes in [
            [b"\xef\xbb\xbf", text.as_bytes()].concat(),
            utf16([0xff, 0xfe], u16::to_le_bytes),
            utf16([0xfe, 0xff], u16::to_be_bytes),
        ] {
            let lines = parse_lrc(&decode_sidecar(&bytes).unwrap());
            assert_eq!(lines.len(), 2);
            assert_eq!(lines[0].text, "Prvý riadok");
        }
    }

    struct Fixture {
        _data: tempfile::TempDir,
        music: tempfile::TempDir,
        state: AppState,
        user: AuthUser,
        track_id: String,
    }

    impl Fixture {
        /// One track, "Song" by "Artist", 200 seconds long.
        fn new() -> Self {
            let (data, state) = test_state();
            let music = tempfile::tempdir().unwrap();
            std::fs::write(music.path().join("Song.wav"), minimal_wav_bytes()).unwrap();
            let lib = library::create_library(&state.db, "Music", music.path(), None, true).unwrap();
            library::scan_library(&state.db, &state.config.cache_dir(), &lib.id).unwrap();
            let (user_id, track_id) = state
                .db
                .with_conn(|c| {
                    c.execute(
                        "INSERT INTO users (id, username, password_hash, role, created_at)
                         VALUES ('u', 'adam', '', 'owner', 0)",
                        [],
                    )?;
                    c.execute("UPDATE tracks SET artist = 'Artist', duration_ms = 200000", [])?;
                    c.query_row("SELECT 'u', id FROM tracks", [], |r| Ok((r.get(0)?, r.get(1)?)))
                })
                .unwrap();
            let user = AuthUser {
                id: user_id,
                username: "adam".to_string(),
                role: "owner".to_string(),
                session_hash: String::new(),
            };
            Self {
                _data: data,
                music,
                state,
                user,
                track_id,
            }
        }

        async fn lyrics(&self, lrclib: Option<&str>) -> serde_json::Value {
            let res = find_lyrics(&self.state, &self.user, &self.track_id, lrclib).await;
            assert_eq!(res.status(), StatusCode::OK);
            json_body(res).await
        }

        fn sql(&self, sql: &str) {
            self.state.db.with_conn(|c| c.execute(sql, [])).unwrap();
        }
    }

    /// An LRCLIB without exact matches whose search returns `hits`, or a 503 while that is `None`.
    async fn fake_lrclib(hits: Arc<Mutex<Option<serde_json::Value>>>) -> (String, Arc<AtomicUsize>) {
        let searches = Arc::new(AtomicUsize::new(0));
        let counter = searches.clone();
        let app = Router::new()
            .route("/api/get", get(|| async { StatusCode::NOT_FOUND }))
            .route(
                "/api/search",
                get(move || {
                    counter.fetch_add(1, Ordering::SeqCst);
                    let hits = hits.lock().unwrap().clone();
                    async move { hits.map(Json).ok_or(StatusCode::SERVICE_UNAVAILABLE) }
                }),
            );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, app).await });
        (url, searches)
    }

    fn hit(title: &str, artist: &str, duration: f64, line: &str) -> serde_json::Value {
        serde_json::json!({
            "trackName": title,
            "artistName": artist,
            "duration": duration,
            "instrumental": false,
            "syncedLyrics": format!("[00:01.00]{line}"),
            "plainLyrics": line,
        })
    }

    #[tokio::test]
    async fn edited_and_removed_sidecar_files_show_at_once() {
        let f = Fixture::new();
        let lrc = f.music.path().join("Song.lrc");
        std::fs::write(&lrc, "[00:01.00]old\n").unwrap();
        assert_eq!(f.lyrics(None).await["synced"][0]["text"], "old");
        std::fs::write(&lrc, "[00:01.00]new\n").unwrap();
        assert_eq!(f.lyrics(None).await["synced"][0]["text"], "new");

        // An empty file is no lyrics, so the plain text next to it is used.
        std::fs::write(&lrc, "\u{feff}\n").unwrap();
        std::fs::write(f.music.path().join("Song.txt"), b"\x8elt\xfd").unwrap();
        let body = f.lyrics(None).await;
        assert_eq!((&body["source"], &body["plain"]), (&"local_txt".into(), &"Žltý".into()));

        std::fs::remove_file(&lrc).unwrap();
        std::fs::remove_file(f.music.path().join("Song.txt")).unwrap();
        assert_eq!(f.lyrics(None).await["found"], false);
    }

    #[tokio::test]
    async fn a_failed_lookup_is_retried_soon_and_a_miss_is_not() {
        let f = Fixture::new();
        let hits = Arc::new(Mutex::new(None));
        let (url, searches) = fake_lrclib(hits.clone()).await;
        let url = Some(url.as_str());

        assert_eq!(f.lyrics(url).await["source"], LRCLIB_ERROR_SOURCE);
        // Not again right away, or every play would wait for a server that is down.
        assert_eq!(f.lyrics(url).await["found"], false);
        assert_eq!(searches.load(Ordering::SeqCst), 1);

        *hits.lock().unwrap() = Some(serde_json::json!([]));
        f.sql("UPDATE lyrics_cache SET fetched_at = fetched_at - 61");
        f.sql("UPDATE tracks SET updated_at = 0");
        assert_eq!(f.lyrics(url).await["source"], LRCLIB_SOURCE);
        f.sql("UPDATE lyrics_cache SET fetched_at = fetched_at - 3600");
        assert_eq!(f.lyrics(url).await["found"], false);
        assert_eq!(searches.load(Ordering::SeqCst), 2);

        // New tags make the old answer worthless.
        *hits.lock().unwrap() = Some(serde_json::json!([hit("Song", "Artist", 200.0, "la")]));
        f.sql("UPDATE tracks SET updated_at = unixepoch()");
        assert_eq!(f.lyrics(url).await["found"], true);
        assert_eq!(f.lyrics(url).await["synced"][0]["text"], "la");
        assert_eq!(searches.load(Ordering::SeqCst), 3);
    }

    #[tokio::test]
    async fn a_search_hit_must_be_the_same_recording() {
        let wrong = [
            hit("Song", "Artist", 240.0, "live version"),
            hit("Song", "Somebody", 200.0, "cover"),
            hit("Song Two", "Artist", 200.0, "other song"),
        ];
        let cases = [
            (serde_json::json!(wrong), serde_json::Value::Null),
            (
                serde_json::json!([
                    wrong[0],
                    hit("Song", "Artist", 202.5, "near"),
                    hit("SONG (feat. Guest)", "Artist, Guest", 199.0, "nearest"),
                ]),
                "nearest".into(),
            ),
        ];
        for (hits, expected) in cases {
            let f = Fixture::new();
            let (url, _) = fake_lrclib(Arc::new(Mutex::new(Some(hits)))).await;
            assert_eq!(f.lyrics(Some(&url)).await["synced"][0]["text"], expected);
        }
    }

    #[tokio::test]
    async fn missing_tracks_have_no_lyrics() {
        let f = Fixture::new();
        f.sql("UPDATE tracks SET missing_since = 1");
        let res = find_lyrics(&f.state, &f.user, &f.track_id, None).await;
        assert_eq!(res.status(), StatusCode::NOT_FOUND);
    }
}
