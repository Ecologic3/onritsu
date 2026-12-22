use crate::AppState;
use crate::analysis::{WAVEFORM_BUCKETS, blob_to_peaks, compute_waveform_ffmpeg};
use crate::auth::{AuthUser, user_can_access_library};
use crate::library::load_cover_bytes;
use axum::body::Body;
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::Json;
use onritsu_core::AudioFormat;
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use std::path::PathBuf;
use std::sync::OnceLock;
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::sync::Semaphore;
use tokio_util::io::ReaderStream;

fn transcode_semaphore() -> &'static Semaphore {
    static SEM: OnceLock<Semaphore> = OnceLock::new();
    SEM.get_or_init(|| Semaphore::new(4))
}

pub fn transcode_cache_size_bytes(cache_dir: &std::path::Path) -> u64 {
    let dir = cache_dir.join("transcodes");
    let Ok(entries) = std::fs::read_dir(dir) else {
        return 0;
    };
    entries
        .flatten()
        .filter_map(|e| e.metadata().ok())
        .filter(|m| m.is_file())
        .map(|m| m.len())
        .sum()
}

#[derive(Deserialize)]
pub struct CoverQuery {
    pub size: Option<u32>,
}

#[derive(Deserialize)]
pub struct StreamQuery {
    pub quality: Option<String>,
}

struct TrackFileLocation {
    library_id: String,
    abs_path: PathBuf,
    rel_path: String,
    format: String,
    bitrate_kbps: Option<i64>,
    mtime: i64,
    cover_hash: Option<String>,
}

fn resolve_track_location(state: &AppState, id: &str) -> rusqlite::Result<Option<TrackFileLocation>> {
    state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.format, t.bitrate_kbps, t.mtime, t.cover_hash
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1",
            params![id],
            |r| {
                let library_id: String = r.get(0)?;
                let root: String = r.get(1)?;
                let rel: String = r.get(2)?;
                let format: String = r.get(3)?;
                let bitrate_kbps: Option<i64> = r.get(4)?;
                let mtime: i64 = r.get(5)?;
                let cover_hash: Option<String> = r.get(6)?;
                Ok(TrackFileLocation {
                    library_id,
                    abs_path: PathBuf::from(root).join(&rel),
                    rel_path: rel,
                    format,
                    bitrate_kbps,
                    mtime,
                    cover_hash,
                })
            },
        )
        .optional()
    })
}

fn mime_for_format(format: &str, path: &std::path::Path) -> &'static str {
    match format {
        "opus" | "ogg" => "audio/ogg",
        "flac" => "audio/flac",
        "mp3" => "audio/mpeg",
        "m4a" => "audio/mp4",
        "wav" => "audio/wav",
        "webm" => "audio/webm",
        _ => AudioFormat::from_path(path)
            .map(|f| f.mime_type())
            .unwrap_or("application/octet-stream"),
    }
}

/// Parses a single HTTP `Range: bytes=start-end` header against `total_len`.
fn parse_range(header_val: &str, total_len: u64) -> Option<(u64, u64)> {
    let spec = header_val.strip_prefix("bytes=")?.trim();
    // Only handle single byte-range (browsers/audio players always send a single range).
    if spec.contains(',') || total_len == 0 {
        return None;
    }
    let (start_str, end_str) = spec.split_once('-')?;
    if start_str.is_empty() {
        let suffix: u64 = end_str.parse().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = total_len.saturating_sub(suffix);
        return Some((start, total_len - 1));
    }

    let start: u64 = start_str.parse().ok()?;
    if start >= total_len {
        return None;
    }
    let end = if end_str.is_empty() {
        total_len - 1
    } else {
        end_str.parse::<u64>().ok()?.min(total_len - 1)
    };
    if end < start {
        return None;
    }
    Some((start, end))
}

fn content_disposition(filename: &str) -> String {
    let fallback: String = filename
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ' ' | '(' | ')') {
                c
            } else {
                '_'
            }
        })
        .collect();
    let fallback = if fallback.trim().is_empty() {
        "download".to_string()
    } else {
        fallback
    };
    let encoded: String = filename
        .bytes()
        .map(|b| {
            if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
                (b as char).to_string()
            } else {
                format!("%{b:02X}")
            }
        })
        .collect();
    format!("attachment; filename=\"{fallback}\"; filename*=UTF-8''{encoded}")
}

async fn serve_file_with_range(
    path: &std::path::Path,
    content_type: &'static str,
    headers: &HeaderMap,
    attachment_name: Option<&str>,
) -> Response {
    let mut file = match tokio::fs::File::open(path).await {
        Ok(f) => f,
        Err(_) => {
            return (
                StatusCode::NOT_FOUND,
                Json(serde_json::json!({ "error": "audio_file_missing" })),
            )
                .into_response();
        }
    };

    let total_len = match file.metadata().await {
        Ok(m) => m.len(),
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let range_hdr = headers.get(header::RANGE).and_then(|v| v.to_str().ok());

    let (status, start, end) = if let Some(raw_range) = range_hdr {
        match parse_range(raw_range, total_len) {
            Some((s, e)) => (StatusCode::PARTIAL_CONTENT, s, e),
            None => {
                let mut res = StatusCode::RANGE_NOT_SATISFIABLE.into_response();
                if let Ok(val) = HeaderValue::from_str(&format!("bytes */{total_len}")) {
                    res.headers_mut().insert(header::CONTENT_RANGE, val);
                }
                return res;
            }
        }
    } else {
        (StatusCode::OK, 0, total_len.saturating_sub(1))
    };

    if start > 0 && file.seek(std::io::SeekFrom::Start(start)).await.is_err() {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }

    let chunk_len = if total_len == 0 { 0 } else { end - start + 1 };
    let limited = file.take(chunk_len);
    let stream = ReaderStream::new(limited);

    let mut builder = Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, chunk_len.to_string());

    if status == StatusCode::PARTIAL_CONTENT {
        builder = builder.header(
            header::CONTENT_RANGE,
            format!("bytes {start}-{end}/{total_len}"),
        );
    }

    if let Some(name) = attachment_name {
        builder = builder.header(header::CONTENT_DISPOSITION, content_disposition(name));
    }

    builder
        .body(Body::from_stream(stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

fn touch_mtime(path: &std::path::Path) {
    if let Ok(file) = std::fs::OpenOptions::new().write(true).open(path) {
        let _ = file.set_modified(std::time::SystemTime::now());
    }
}

/// Evicts oldest-used `.ogg` transcodes when total cache size exceeds `max_bytes`,
/// and cleans up abandoned `.tmp.ogg` files older than one hour.
pub fn prune_transcode_cache(
    dir: &std::path::Path,
    max_bytes: u64,
    keep: Option<&std::path::Path>,
) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let now = std::time::SystemTime::now();
    let mut files: Vec<(PathBuf, u64, std::time::SystemTime)> = Vec::new();
    let mut total_bytes: u64 = 0;

    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        if !meta.is_file() {
            continue;
        }
        let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("");
        let modified = meta.modified().unwrap_or(std::time::UNIX_EPOCH);
        if name.ends_with(".tmp.ogg") {
            if now.duration_since(modified).unwrap_or_default()
                > std::time::Duration::from_secs(3600)
            {
                let _ = std::fs::remove_file(&path);
            }
            continue;
        }
        if !name.ends_with(".ogg") {
            continue;
        }
        let len = meta.len();
        total_bytes = total_bytes.saturating_add(len);
        files.push((path, len, modified));
    }

    if total_bytes <= max_bytes {
        return;
    }

    files.sort_by_key(|(_, _, mtime)| *mtime);
    for (path, len, _) in files {
        if total_bytes <= max_bytes {
            break;
        }
        if keep.is_some_and(|k| k == path) {
            continue;
        }
        if std::fs::remove_file(&path).is_ok() {
            total_bytes = total_bytes.saturating_sub(len);
        }
    }
}

fn ensure_opus_transcode(
    cache_dir: &std::path::Path,
    max_cache_bytes: u64,
    track_id: &str,
    mtime: i64,
    src_path: &std::path::Path,
    quality: &str,
    bitrate_k: u32,
) -> anyhow::Result<PathBuf> {
    let dir = cache_dir.join("transcodes");
    std::fs::create_dir_all(&dir)?;
    let out = dir.join(format!("{track_id}_{mtime}_{quality}.ogg"));
    if out.is_file() {
        touch_mtime(&out);
        return Ok(out);
    }
    let tmp = dir.join(format!(
        "{track_id}_{mtime}_{quality}.{}.tmp.ogg",
        uuid::Uuid::now_v7()
    ));
    let status = std::process::Command::new("ffmpeg")
        .args(["-v", "error", "-y", "-i"])
        .arg(src_path)
        .args([
            "-map",
            "0:a",
            "-vn",
            "-c:a",
            "libopus",
            "-b:a",
            &format!("{bitrate_k}k"),
            "-f",
            "ogg",
        ])
        .arg(&tmp)
        .status()?;
    if !status.success() {
        let _ = std::fs::remove_file(&tmp);
        anyhow::bail!("ffmpeg transcode failed");
    }
    std::fs::rename(&tmp, &out)?;
    prune_transcode_cache(&dir, max_cache_bytes, Some(&out));
    Ok(out)
}

pub async fn stream_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<StreamQuery>,
    headers: HeaderMap,
) -> Response {
    let loc = match resolve_track_location(&state, &id) {
        Ok(Some(l)) if user_can_access_library(&state.db, &user, &l.library_id).unwrap_or(false) => l,
        Ok(_) => {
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
    };

    let target_quality = match query.quality.as_deref() {
        Some("high") => Some(("high", 192u32)),
        Some("medium") => Some(("medium", 128u32)),
        Some("low") => Some(("low", 64u32)),
        _ => None,
    };

    if let Some((q_name, kbps)) = target_quality {
        let already_efficient = matches!(loc.format.as_str(), "opus" | "webm")
            && loc.bitrate_kbps.is_some_and(|b| b > 0 && b <= i64::from(kbps) + 16);

        if !already_efficient {
            let _permit = transcode_semaphore().acquire().await.ok();
            let cache_dir = state.config.cache_dir();
            let max_cache_bytes = state.config.transcode_cache_max_bytes();
            let src = loc.abs_path.clone();
            let tid = id.clone();
            let mtime = loc.mtime;
            let transcoded = tokio::task::spawn_blocking(move || {
                ensure_opus_transcode(&cache_dir, max_cache_bytes, &tid, mtime, &src, q_name, kbps)
            })
            .await;

            if let Ok(Ok(cached_path)) = transcoded {
                return serve_file_with_range(&cached_path, "audio/ogg", &headers, None).await;
            }
        }
    }

    let mime = mime_for_format(&loc.format, &loc.abs_path);
    serve_file_with_range(&loc.abs_path, mime, &headers, None).await
}

pub async fn download_track_file(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Response {
    let loc = match resolve_track_location(&state, &id) {
        Ok(Some(l)) if user_can_access_library(&state.db, &user, &l.library_id).unwrap_or(false) => l,
        Ok(_) => {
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
    };

    let filename = loc
        .abs_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(&loc.rel_path);
    let mime = mime_for_format(&loc.format, &loc.abs_path);
    serve_file_with_range(&loc.abs_path, mime, &headers, Some(filename)).await
}

pub async fn get_track_cover(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<CoverQuery>,
    headers: HeaderMap,
) -> Response {
    let loc = match resolve_track_location(&state, &id) {
        Ok(Some(l)) if user_can_access_library(&state.db, &user, &l.library_id).unwrap_or(false) => l,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let Some(cover_hash) = loc.cover_hash else {
        return StatusCode::NOT_FOUND.into_response();
    };

    let cache_dir = state.config.cache_dir();
    let size = query.size;
    let etag = format!(
        "\"{}-{}\"",
        cover_hash,
        size.map(|s| s.clamp(64, 1024)).unwrap_or(0)
    );
    if headers
        .get(header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.split(',').any(|candidate| candidate.trim() == etag))
    {
        return StatusCode::NOT_MODIFIED.into_response();
    }

    let loaded = tokio::task::spawn_blocking(move || load_cover_bytes(&cache_dir, &cover_hash, size))
        .await;

    match loaded {
        Ok(Ok(Some((bytes, mime)))) => (
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, mime.to_string()),
                (header::CACHE_CONTROL, "private, no-cache".to_string()),
                (header::ETAG, etag),
            ],
            bytes,
        )
            .into_response(),
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        _ => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub async fn get_track_waveform(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Response {
    let loc = match resolve_track_location(&state, &id) {
        Ok(Some(l)) if user_can_access_library(&state.db, &user, &l.library_id).unwrap_or(false) => l,
        Ok(_) => return StatusCode::NOT_FOUND.into_response(),
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    let cached: Option<Vec<u8>> = state
        .db
        .with_conn(|c| {
            c.query_row(
                "SELECT waveform_blob FROM tracks WHERE id = ?1",
                params![id],
                |r| r.get(0),
            )
            .optional()
            .map(|opt| opt.flatten())
        })
        .unwrap_or(None);

    if let Some(blob) = cached
        && blob.len() == WAVEFORM_BUCKETS
    {
        return (
            StatusCode::OK,
            Json(serde_json::json!({ "peaks": blob_to_peaks(&blob) })),
        )
            .into_response();
    }

    let abs_path = loc.abs_path;
    let db = state.db.clone();
    let tid = id.clone();

    let computed = tokio::task::spawn_blocking(move || {
        let blob = compute_waveform_ffmpeg(&abs_path)
            .unwrap_or_else(|_| vec![64u8; WAVEFORM_BUCKETS]);
        let _ = db.with_conn(|c| {
            c.execute(
                "UPDATE tracks SET waveform_blob = ?1 WHERE id = ?2",
                params![blob, tid],
            )
        });
        blob
    })
    .await;

    match computed {
        Ok(blob) => (
            StatusCode::OK,
            Json(serde_json::json!({ "peaks": blob_to_peaks(&blob) })),
        )
            .into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}
