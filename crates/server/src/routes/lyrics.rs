use crate::AppState;
use crate::auth::{AuthUser, user_can_access_library};
use crate::library::now_unix;
use crate::routes::{internal_error, remote_json};
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use encoding_rs::{Encoding, WINDOWS_1250, WINDOWS_1252};
use reqwest::redirect::Policy;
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
/// A small file can repeat a long line thousands of times. The limits and the reading of a line are
/// the same as in `LrcParser` on Android.
const MAX_STAMPS_PER_LINE: usize = 50;
const MAX_LINES: usize = 5000;
const MAX_TEXT_BYTES: usize = 1024 * 1024;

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
    let mut out: Vec<SyncedLine> = Vec::new();
    let mut text_bytes = 0;
    let mut offset = 0.0;
    for line in raw.split(['\n', '\r']) {
        let mut rest = line.trim();
        if let Some(secs) = parse_lrc_offset(rest) {
            offset = secs;
        }
        let mut stamps = Vec::new();
        while let Some((secs, after)) = split_stamp(rest, '[', ']') {
            if stamps.len() < MAX_STAMPS_PER_LINE {
                stamps.push(secs);
            }
            rest = after;
        }
        if stamps.is_empty() {
            continue;
        }
        let text = without_word_stamps(rest);
        for t in stamps {
            text_bytes += text.len();
            if out.len() == MAX_LINES || text_bytes > MAX_TEXT_BYTES {
                return in_order(out, offset);
            }
            out.push(SyncedLine {
                t,
                text: text.clone(),
            });
        }
    }
    in_order(out, offset)
}

fn in_order(mut lines: Vec<SyncedLine>, offset: f64) -> Vec<SyncedLine> {
    for line in &mut lines {
        line.t = f64::max(line.t - offset, 0.0);
    }
    lines.sort_by(|a, b| a.t.total_cmp(&b.t));
    lines
}

/// Seconds of an `[offset:500]` tag.
fn parse_lrc_offset(line: &str) -> Option<f64> {
    let (name, value) = line.strip_prefix('[')?.split_once(']')?.0.split_once(':')?;
    let ms: i32 = value.trim().parse().ok()?;
    name.trim().eq_ignore_ascii_case("offset").then_some(f64::from(ms) / 1000.0)
}

/// Text without the times that the enhanced format has in front of every word.
fn without_word_stamps(text: &str) -> String {
    let mut out = String::new();
    let mut rest = text;
    let mut found = false;
    while let Some(open) = rest.find('<') {
        out.push_str(&rest[..open]);
        rest = &rest[open..];
        if let Some((_, after)) = split_stamp(rest, '<', '>') {
            rest = after;
            found = true;
        } else {
            out.push('<');
            rest = &rest[1..];
        }
    }
    if !found {
        return text.trim().to_string();
    }
    out.push_str(rest);
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Reads a time like `[mm:ss.xx]` at the start of `text`. Returns its seconds and the text after it.
fn split_stamp(text: &str, open: char, close: char) -> Option<(f64, &str)> {
    let inner = text.strip_prefix(open)?;
    // Ends at the first character no time has, so a text full of `<` is not searched again and again.
    let len = inner.find(|c: char| !(c.is_ascii_digit() || c.is_whitespace() || c == ':' || c == '.'))?;
    let after = inner[len..].strip_prefix(close)?;
    let (mins, secs) = inner[..len].split_once(':')?;
    let (mins, secs) = (mins.trim(), secs.trim());
    let (whole, fraction) = secs.split_once('.').unwrap_or((secs, "0"));
    let is_number = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    if ![mins, whole, fraction].into_iter().all(is_number) {
        return None;
    }
    let time = mins.parse::<f64>().ok()? * 60.0 + secs.parse::<f64>().ok()?;
    time.is_finite().then_some((time, after))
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
    let meta = match lyrics_meta(state, user, id) {
        Ok(Some(meta)) => meta,
        Ok(None) => return StatusCode::NOT_FOUND.into_response(),
        Err(err) => return internal_error("get_track_lyrics", err),
    };
    let found = match (sidecar_lyrics(&meta).await, lrclib) {
        (Some(found), _) => found,
        (None, None) => LyricsResponse::not_found("none"),
        (None, Some(lrclib)) => match cached_lyrics(state, id, &meta) {
            Some(found) => found,
            None => lrclib_lyrics(state, id, &meta, lrclib).await,
        },
    };
    (StatusCode::OK, Json(found)).into_response()
}

/// Lyrics that are on this server, without asking anyone. `None` when the user has no such track.
pub(super) async fn stored_lyrics(
    state: &AppState,
    user: &AuthUser,
    id: &str,
) -> rusqlite::Result<Option<LyricsResponse>> {
    let Some(meta) = lyrics_meta(state, user, id)? else {
        return Ok(None);
    };
    let found = match sidecar_lyrics(&meta).await {
        Some(found) => Some(found),
        None => cached_lyrics(state, id, &meta),
    };
    Ok(Some(found.unwrap_or_else(|| LyricsResponse::not_found("none"))))
}

/// `None` when the user has no such track.
fn lyrics_meta(state: &AppState, user: &AuthUser, id: &str) -> rusqlite::Result<Option<TrackLyricsMeta>> {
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
    })?;
    Ok(meta.filter(|m| user_can_access_library(&state.db, user, &m.library_id).unwrap_or(false)))
}

/// Reads the `.lrc` or `.txt` next to the song. They are read on every request and never cached, so
/// edits show at once.
async fn sidecar_lyrics(meta: &TrackLyricsMeta) -> Option<LyricsResponse> {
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
        return Some(LyricsResponse {
            found: true,
            source: "local_lrc".to_string(),
            instrumental: false,
            synced,
            plain,
        });
    }

    let content = read_sidecar(&meta.abs_path.with_extension("txt")).await?;
    Some(LyricsResponse {
        found: true,
        source: "local_txt".to_string(),
        instrumental: false,
        synced: Vec::new(),
        plain: Some(content),
    })
}

/// The last answer of LRCLIB. Misses are asked for again after a day, failures after a minute.
fn cached_lyrics(state: &AppState, id: &str, meta: &TrackLyricsMeta) -> Option<LyricsResponse> {
    struct CacheRow {
        source: String,
        found: bool,
        instrumental: bool,
        synced_json: Option<String>,
        plain_text: Option<String>,
        fetched_at: i64,
    }
    let cached = state.db.with_conn(|c| {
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
    let row = cached.ok().flatten()?;
    // A lookup made for older tags says nothing about the current ones.
    let is_current = row.fetched_at >= meta.updated_at
        && (row.found || now_unix() - row.fetched_at < retry_after_secs(&row.source));
    is_current.then(|| LyricsResponse {
        found: row.found,
        source: row.source,
        instrumental: row.instrumental,
        synced: row.synced_json.as_deref().and_then(|s| serde_json::from_str(s).ok()).unwrap_or_default(),
        plain: row.plain_text,
    })
}

/// Asks LRCLIB with NFC-normalized Unicode, which fixes decomposed Japanese kana mismatches.
async fn lrclib_lyrics(state: &AppState, id: &str, meta: &TrackLyricsMeta, lrclib: &str) -> LyricsResponse {
    let now = now_unix();
    let resp = match fetch_lrclib(lrclib, meta).await {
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

    resp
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
async fn fetch_lrclib(base_url: &str, meta: &TrackLyricsMeta) -> anyhow::Result<Option<LyricsResponse>> {
    let client = reqwest::Client::builder()
        .user_agent(format!(
            "Onritsu/{} (https://github.com/Ecologic3/onritsu)",
            env!("CARGO_PKG_VERSION")
        ))
        .timeout(std::time::Duration::from_secs(8))
        .redirect(Policy::none())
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
        let hit = hit_to_response(remote_json::<LrclibHit>(res.error_for_status()?).await?);
        if hit.found {
            return Ok(Some(hit));
        }
    }

    // Fallback search when exact metadata/duration didn't match.
    let res = client
        .get(format!("{base_url}/api/search"))
        .query(&[("track_name", title), ("artist_name", artist)])
        .send()
        .await?
        .error_for_status()?;
    let best = remote_json::<Vec<LrclibHit>>(res)
        .await?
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

    #[test]
    fn a_small_file_cannot_become_a_huge_answer() {
        let count = |raw: &str| parse_lrc(raw).len();
        assert_eq!(count(&format!("{}la", "[00:01.00]".repeat(3000))), MAX_STAMPS_PER_LINE);
        assert_eq!(count(&"[00:01.00]\n".repeat(MAX_LINES + 5)), MAX_LINES);
        // Two bytes a letter, 40 000 bytes a line. The 26 lines that fit are kept.
        let long = format!("{}{}\n", "[00:01.00]".repeat(20), "č".repeat(20_000)).repeat(20);
        assert_eq!(count(&long), MAX_TEXT_BYTES / 40_000);

        let started = std::time::Instant::now();
        let open = format!("[00:01.00]{}", "<".repeat(1_000_000));
        assert_eq!(parse_lrc(&open)[0].text.len(), 1_000_000);
        assert!(started.elapsed() < std::time::Duration::from_secs(5));
    }

    /// The cases of `LyricsTest` on Android and a few more, so that a file reads the same on both
    /// sides.
    #[test]
    fn reads_lines_like_the_android_app() {
        let read = |raw: &str| -> Vec<(f64, String)> { parse_lrc(raw).into_iter().map(|l| (l.t, l.text)).collect() };
        let line = |t: f64, text: &str| (t, text.to_string());
        assert_eq!(read("[ 1 : 02.5 ]a\r[00:01]b"), [line(1.0, "b"), line(62.5, "a")]);
        assert_eq!(read("[ OFFSET : +500 ]\n[00:01.00]a"), [line(0.5, "a")]);
        // Spaces only change together with word stamps.
        assert_eq!(read("[00:01.00] a  b "), [line(1.0, "a  b")]);
        assert_eq!(read("[00:01.00]< 00:01 > a  <00:02.5>b"), [line(1.0, "a b")]);
        assert_eq!(read("[00:01.00]<3 <1:x> <00:01.>"), [line(1.0, "<3 <1:x> <00:01.>")]);
        let words = "[00:12.00]<00:12.00> When <00:12.50> the  <00:13> sun\n[00:15.00]Hel<00:15.20>lo\n[00:16.00]I <3  you";
        assert_eq!(read(words), [line(12.0, "When the sun"), line(15.0, "Hello"), line(16.0, "I <3  you")]);
        assert_eq!(
            read("[ar:Artist]\n[00:12.50][01:02]Chorus [00:99.00] text\n[00:01.250] First\nplain"),
            [line(1.25, "First"), line(12.5, "Chorus [00:99.00] text"), line(62.0, "Chorus [00:99.00] text")]
        );
        for (offset, times) in [("[offset:-1500]", [1.7, 11.5]), ("[offset:soon]", [0.2, 10.0])] {
            let lines = parse_lrc(&format!("[00:00.20]a\n{offset}\n[00:10.00]b"));
            assert_eq!([lines[0].t, lines[1].t], times);
        }
        let (fifty, long) = ("[00:01.00]".repeat(50), "ž".repeat(50_000));
        let lines = read(&format!("[00:00.50]first\n{fifty}{long}\n[00:02.00]last"));
        assert_eq!(lines.len(), 11, "nothing after the line that did not fit");
        assert!(lines[1..].iter().all(|(_, text)| *text == long));
        for no_time in ["[1e1:00]a", "[-1:00]a", "[00:12:50]a", "[00:]a", "a[00:01]", "[00:01"] {
            assert!(read(no_time).is_empty(), "{no_time}");
        }
    }

    #[tokio::test]
    async fn redirects_and_endless_answers_of_lrclib_are_failed_lookups() {
        let hits = Arc::new(Mutex::new(Some(serde_json::json!([hit("Song", "Artist", 200.0, "la")]))));
        let (elsewhere, searches) = fake_lrclib(hits.clone()).await;
        let to = format!("{elsewhere}/api/search");
        let app = Router::new()
            .route("/api/get", get(|| async { StatusCode::NOT_FOUND }))
            .route("/api/search", get(move || async move { axum::response::Redirect::temporary(&to) }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let redirecting = format!("http://{}", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, app).await });
        assert_eq!(Fixture::new().lyrics(Some(&redirecting)).await["source"], LRCLIB_ERROR_SOURCE);
        assert_eq!(searches.load(Ordering::SeqCst), 0);

        let endless = "x".repeat(crate::routes::MAX_REMOTE_JSON_BYTES);
        *hits.lock().unwrap() = Some(serde_json::json!([hit("Song", "Artist", 200.0, &endless)]));
        assert_eq!(Fixture::new().lyrics(Some(&elsewhere)).await["source"], LRCLIB_ERROR_SOURCE);
    }
}
