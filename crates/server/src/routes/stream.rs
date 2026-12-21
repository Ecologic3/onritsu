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
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio_util::io::ReaderStream;

#[derive(Deserialize)]
pub struct CoverQuery {
    pub size: Option<u32>,
}

struct TrackFileLocation {
    library_id: String,
    abs_path: PathBuf,
    rel_path: String,
    format: String,
    cover_hash: Option<String>,
}

fn resolve_track_location(state: &AppState, id: &str) -> rusqlite::Result<Option<TrackFileLocation>> {
    state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.format, t.cover_hash
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1",
            params![id],
            |r| {
                let library_id: String = r.get(0)?;
                let root: String = r.get(1)?;
                let rel: String = r.get(2)?;
                let format: String = r.get(3)?;
                let cover_hash: Option<String> = r.get(4)?;
                Ok(TrackFileLocation {
                    library_id,
                    abs_path: PathBuf::from(root).join(&rel),
                    rel_path: rel,
                    format,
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
        let safe_name = name.replace(['"', '\\', '\r', '\n'], "_");
        builder = builder.header(
            header::CONTENT_DISPOSITION,
            format!("attachment; filename=\"{safe_name}\""),
        );
    }

    builder
        .body(Body::from_stream(stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

pub async fn stream_track(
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
    let hash_for_etag = cover_hash.clone();

    let loaded = tokio::task::spawn_blocking(move || load_cover_bytes(&cache_dir, &cover_hash, size))
        .await;

    match loaded {
        Ok(Ok(Some((bytes, mime)))) => (
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, mime.to_string()),
                (
                    header::CACHE_CONTROL,
                    "public, max-age=31536000, immutable".to_string(),
                ),
                (header::ETAG, format!("\"{hash_for_etag}\"")),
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
