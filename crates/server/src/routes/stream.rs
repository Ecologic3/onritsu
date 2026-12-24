use crate::AppState;
use crate::analysis::{
    AnalysisError, WAVEFORM_BUCKETS, blob_to_peaks, compute_waveform_ffmpeg, is_stopping,
};
use crate::auth::{AuthUser, user_can_access_library};
use crate::library::{load_cover_bytes, now_unix, thumb_size};
use crate::routes::internal_error;
use axum::body::Body;
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::Json;
use onritsu_core::{AudioFormat, ffmpeg_input};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use std::collections::HashMap;
use std::path::PathBuf;
use std::pin::Pin;
use std::process::Stdio;
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::task::{Context, Poll, ready};
use std::time::{Duration, Instant};
use tokio::fs::File;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, DuplexStream, ReadBuf};
use tokio::sync::{Semaphore, watch};
use tokio_util::io::ReaderStream;

/// What a transcode is written as. The apps of Onritsu play WebM.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Container {
    Webm,
    Ogg,
    Mp3,
}

impl Container {
    fn mime(self) -> &'static str {
        match self {
            Self::Webm => "audio/webm",
            Self::Ogg => "audio/ogg",
            Self::Mp3 => "audio/mpeg",
        }
    }

    fn extension(self) -> &'static str {
        match self {
            Self::Webm => "webm",
            Self::Ogg => "ogg",
            Self::Mp3 => "mp3",
        }
    }
}

/// Players cannot seek in a growing transcode, because its size is not known yet. So a client gets
/// the finished file when the whole encode is expected to take no longer than this, as for most
/// songs, and what there is so far when it takes longer.
const TRANSCODE_WAIT: Duration = Duration::from_secs(4);
/// Encoding speed is measured this long before the rest is estimated from it.
const TRANSCODE_MEASURE: Duration = Duration::from_millis(400);
const TRANSCODE_POLL: Duration = Duration::from_millis(25);
/// ffmpeg is killed when it writes nothing for this long.
const TRANSCODE_STALL: Duration = Duration::from_secs(30);
/// ffmpeg is killed when nobody has wanted the file for this long. Players often reconnect, and
/// most songs are finished within it.
const TRANSCODE_LINGER: Duration = Duration::from_secs(if cfg!(test) { 1 } else { 5 });
/// A failed transcode is not tried again for this long. Until then every request gets the same
/// answer, so a client never continues one file with bytes of another.
const TRANSCODE_RETRY_AFTER: Duration = Duration::from_secs(600);
/// A file whose waveform could not be computed is not decoded again for this long.
const WAVEFORM_RETRY_SECS: i64 = 3600;
/// `Retry-After` in seconds while too many other files are being analyzed.
const WAVEFORM_BUSY_SECS: &str = "10";
const STREAM_CHUNK: usize = 64 * 1024;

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
    /// The cover hash the client knows. A match makes the response cacheable forever.
    pub v: Option<String>,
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
    file_size: i64,
    duration_ms: i64,
    channels: Option<i64>,
}

impl TrackFileLocation {
    /// The tagged bitrate, or the average over the whole file. `None` if neither is known.
    fn source_kbps(&self) -> Option<i64> {
        self.bitrate_kbps
            .filter(|kbps| *kbps > 0)
            .or_else(|| (self.file_size * 8).checked_div(self.duration_ms))
            .filter(|kbps| *kbps > 0)
    }
}

fn resolve_track_location(state: &AppState, id: &str) -> rusqlite::Result<Option<TrackFileLocation>> {
    state.db.with_conn(|c| {
        c.query_row(
            "SELECT t.library_id, l.root_path, t.rel_path, t.format, t.bitrate_kbps, t.mtime, t.cover_hash,
                    t.file_size, t.duration_ms, t.channels
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.id = ?1 AND t.missing_since IS NULL",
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
                    file_size: r.get(7)?,
                    duration_ms: r.get(8)?,
                    channels: r.get(9)?,
                })
            },
        )
        .optional()
    })
}

pub(super) fn mime_for_format(format: &str, path: &std::path::Path) -> &'static str {
    // Raw AAC is stored as "m4a" but is no MP4 file.
    if path.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("aac")) {
        return "audio/aac";
    }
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

#[derive(Debug, PartialEq, Eq)]
enum ByteRange {
    /// No usable `Range`: the whole file with status 200.
    Full,
    Part(u64, u64),
    Unsatisfiable,
}

/// Reads a `Range` header after RFC 9110. Unknown units and malformed or multiple ranges are
/// ignored. Only a valid range beyond the end of the file is an error.
fn parse_range(header_val: &str, total_len: u64) -> ByteRange {
    // `u64::parse` also takes a leading plus. More digits than fit mean "past the end".
    let number = |raw: &str| -> Option<u64> {
        let digits = !raw.is_empty() && raw.bytes().all(|b| b.is_ascii_digit());
        digits.then(|| raw.parse().unwrap_or(u64::MAX))
    };
    let Some((unit, spec)) = header_val.split_once('=') else {
        return ByteRange::Full;
    };
    let Some((start_str, end_str)) = spec.trim().split_once('-') else {
        return ByteRange::Full;
    };
    if !unit.trim().eq_ignore_ascii_case("bytes") || total_len == 0 {
        return ByteRange::Full;
    }
    let last = total_len - 1;
    match (number(start_str), number(end_str)) {
        (None, Some(0)) if start_str.is_empty() => ByteRange::Unsatisfiable,
        (None, Some(suffix)) if start_str.is_empty() => {
            ByteRange::Part(total_len.saturating_sub(suffix), last)
        }
        (Some(start), Some(end)) if end < start => ByteRange::Full,
        (Some(start), Some(_)) if start > last => ByteRange::Unsatisfiable,
        (Some(start), Some(end)) => ByteRange::Part(start, end.min(last)),
        (Some(start), None) if end_str.is_empty() && start > last => ByteRange::Unsatisfiable,
        (Some(start), None) if end_str.is_empty() => ByteRange::Part(start, last),
        _ => ByteRange::Full,
    }
}

/// True when the client asks for the file from its first byte on, without naming an end.
fn wants_whole_file(headers: &HeaderMap) -> bool {
    headers
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .is_none_or(|raw| {
            // The real length is not known yet.
            let range = parse_range(raw, u64::MAX);
            range == ByteRange::Full || range == ByteRange::Part(0, u64::MAX - 1)
        })
}

/// True unless the client's `Accept` header rules `mime` out.
fn accepts(headers: &HeaderMap, mime: &str) -> bool {
    let Some(accept) = headers.get(header::ACCEPT).and_then(|v| v.to_str().ok()) else {
        return true;
    };
    accept.split(',').any(|item| {
        let mut parts = item.split(';').map(str::trim);
        let range = parts.next().unwrap_or("");
        let refused = parts.any(|p| {
            p.strip_prefix("q=").is_some_and(|q| q.parse::<f32>().is_ok_and(|q| q == 0.0))
        });
        !refused && (matches!(range, "*/*" | "audio/*") || range.eq_ignore_ascii_case(mime))
    })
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

async fn serve_original(
    path: &std::path::Path,
    content_type: &'static str,
    headers: &HeaderMap,
    attachment_name: Option<&str>,
) -> Response {
    let Ok(file) = File::open(path).await else {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "audio_file_missing" })),
        )
            .into_response();
    };
    let modified = file.metadata().await.and_then(|m| m.modified()).ok();
    let version = modified
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_nanos());
    serve_file_with_range(file, &format!("{version:x}"), content_type, headers, attachment_name).await
}

/// `version` changes whenever the content of the file does.
async fn serve_file_with_range(
    mut file: File,
    version: &str,
    content_type: &'static str,
    headers: &HeaderMap,
    attachment_name: Option<&str>,
) -> Response {
    let total_len = match file.metadata().await {
        Ok(m) => m.len(),
        Err(err) => return internal_error("serve_file_with_range", err),
    };
    let etag = format!("\"{version}-{total_len:x}\"");

    // A range of another version of the file would not fit what the client already has.
    let same_version = headers
        .get(header::IF_RANGE)
        .is_none_or(|v| v.as_bytes() == etag.as_bytes());
    let range = headers
        .get(header::RANGE)
        .filter(|_| same_version)
        .and_then(|v| v.to_str().ok())
        .map_or(ByteRange::Full, |raw| parse_range(raw, total_len));

    let (status, start, end) = match range {
        ByteRange::Part(s, e) => (StatusCode::PARTIAL_CONTENT, s, e),
        ByteRange::Full => (StatusCode::OK, 0, total_len.saturating_sub(1)),
        ByteRange::Unsatisfiable => {
            let mut res = StatusCode::RANGE_NOT_SATISFIABLE.into_response();
            if let Ok(val) = HeaderValue::from_str(&format!("bytes */{total_len}")) {
                res.headers_mut().insert(header::CONTENT_RANGE, val);
            }
            return res;
        }
    };

    if start > 0
        && let Err(err) = file.seek(std::io::SeekFrom::Start(start)).await
    {
        return internal_error("serve_file_with_range", err);
    }

    let chunk_len = if total_len == 0 { 0 } else { end - start + 1 };
    let limited = file.take(chunk_len);
    let stream = ReaderStream::with_capacity(limited, STREAM_CHUNK);

    let mut builder = Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::ETAG, etag)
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

/// Evicts oldest-used transcodes when total cache size exceeds `max_bytes`, and cleans up
/// abandoned temporary files older than one hour.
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
        let Some(stem) = [".webm", ".ogg", ".mp3"].iter().find_map(|ext| name.strip_suffix(ext)) else {
            continue;
        };
        if stem.ends_with(".tmp") {
            if now.duration_since(modified).unwrap_or_default()
                > std::time::Duration::from_secs(3600)
            {
                let _ = std::fs::remove_file(&path);
            }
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

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TranscodeState {
    Running,
    Done,
    Failed,
}

#[derive(Debug, Clone, Copy)]
struct TranscodeProgress {
    state: TranscodeState,
    /// When ffmpeg started, after any wait for a free encoder.
    started: Option<Instant>,
    /// Bytes on disk. ffmpeg only appends, apart from header fields it fills in at the end, so
    /// offsets stay valid and a client can continue a growing file from the finished one.
    written: u64,
}

struct TranscodeSpec {
    container: Container,
    src: PathBuf,
    out: PathBuf,
    tmp: PathBuf,
    kbps: u32,
    duration_ms: i64,
    channels: Option<i64>,
    max_cache_bytes: u64,
}

struct TranscodeJob {
    tmp: PathBuf,
    /// Every client holds a receiver, so the job knows when nobody is left.
    progress: Arc<watch::Sender<TranscodeProgress>>,
}

/// Running and recently failed transcodes by the path of the finished file.
#[derive(Default)]
struct TranscodeJobs {
    running: HashMap<PathBuf, TranscodeJob>,
    failed: HashMap<PathBuf, Instant>,
}

fn transcode_jobs() -> std::sync::MutexGuard<'static, TranscodeJobs> {
    static JOBS: OnceLock<Mutex<TranscodeJobs>> = OnceLock::new();
    JOBS.get_or_init(Mutex::default)
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
}

pub(crate) fn is_transcoding() -> bool {
    !transcode_jobs().running.is_empty()
}

/// Joins the running transcode of the same file or starts one. Returns the growing file and its
/// progress, or `None` if this transcode failed a short while ago.
fn join_transcode(spec: TranscodeSpec) -> Option<(PathBuf, watch::Receiver<TranscodeProgress>)> {
    let mut jobs = transcode_jobs();
    jobs.failed.retain(|_, at| at.elapsed() < TRANSCODE_RETRY_AFTER);
    if jobs.failed.contains_key(&spec.out) {
        return None;
    }
    if let Some(job) = jobs.running.get(&spec.out) {
        return Some((job.tmp.clone(), job.progress.subscribe()));
    }
    let finished_meanwhile = spec.out.is_file();
    let (progress, client) = watch::channel(TranscodeProgress {
        state: if finished_meanwhile {
            TranscodeState::Done
        } else {
            TranscodeState::Running
        },
        started: None,
        written: 0,
    });
    let tmp = spec.tmp.clone();
    if !finished_meanwhile {
        let progress = Arc::new(progress);
        jobs.running.insert(
            spec.out.clone(),
            TranscodeJob {
                tmp: tmp.clone(),
                progress: progress.clone(),
            },
        );
        tokio::spawn(run_transcode(spec, progress));
    }
    Some((tmp, client))
}

async fn run_transcode(spec: TranscodeSpec, progress: Arc<watch::Sender<TranscodeProgress>>) {
    // Dropping the encode kills ffmpeg.
    let encoded = tokio::select! {
        encoded = encode(&spec, &progress) => encoded,
        () = abandoned(&spec.out, &progress) => {
            let _ = tokio::fs::remove_file(&spec.tmp).await;
            return;
        }
    };
    let result = match encoded {
        Ok(()) => tokio::fs::rename(&spec.tmp, &spec.out).await.map_err(Into::into),
        Err(err) => Err(err),
    };
    if let Err(err) = &result {
        tracing::error!("Transcoding '{}' failed: {err:#}", spec.src.display());
        let _ = tokio::fs::remove_file(&spec.tmp).await;
    }
    let state = {
        let mut jobs = transcode_jobs();
        jobs.running.remove(&spec.out);
        if result.is_ok() {
            TranscodeState::Done
        } else {
            jobs.failed.insert(spec.out.clone(), Instant::now());
            TranscodeState::Failed
        }
    };
    progress.send_modify(|p| p.state = state);

    if state == TranscodeState::Done {
        let _ = tokio::task::spawn_blocking(move || {
            if let Some(dir) = spec.out.parent() {
                prune_transcode_cache(dir, spec.max_cache_bytes, Some(&spec.out));
            }
        })
        .await;
    }
}

/// Resolves once nobody has wanted the transcode for a while, and takes it off the list.
async fn abandoned(out: &std::path::Path, progress: &watch::Sender<TranscodeProgress>) {
    loop {
        progress.closed().await;
        tokio::time::sleep(TRANSCODE_LINGER).await;
        // Clients join under the same lock, so none can appear between the check and the removal.
        let mut jobs = transcode_jobs();
        if progress.receiver_count() == 0 {
            jobs.running.remove(out);
            return;
        }
    }
}

async fn encode(
    spec: &TranscodeSpec,
    progress: &watch::Sender<TranscodeProgress>,
) -> anyhow::Result<()> {
    let _permit = transcode_semaphore().acquire().await?;
    if let Some(dir) = spec.tmp.parent() {
        tokio::fs::create_dir_all(dir).await?;
    }

    let mut cmd = tokio::process::Command::new("ffmpeg");
    cmd.args(["-nostdin", "-v", "error", "-abort_on", "empty_output", "-y"])
        .args(ffmpeg_input(&spec.src))
        .args(["-map", "0:a:0", "-vn", "-c:a"])
        .arg(if spec.container == Container::Mp3 { "libmp3lame" } else { "libopus" })
        .arg("-b:a")
        .arg(format!("{}k", spec.kbps));
    if spec.container == Container::Mp3 {
        // The header with the length is only known at the end. Without it, players go by the bitrate.
        cmd.args(["-write_xing", "0"]);
    } else if spec.kbps >= 128 {
        // Half the encoding time of the default 10. The difference is only heard at low bitrates.
        cmd.args(["-compression_level", "5"]);
    }
    if spec.channels.is_some_and(|n| n > 2) {
        // MP3 has no surround, and libopus refuses some layouts, 5.1 with side channels among them.
        cmd.args(["-ac", "2"]);
    }
    if spec.duration_ms > 0 && spec.container == Container::Webm {
        // Written into the header, so clients know the length while the file still grows.
        let ms = spec.duration_ms;
        cmd.arg("-metadata:s:a:0").arg(format!(
            "DURATION={:02}:{:02}:{:02}.{:03}",
            ms / 3_600_000,
            ms / 60_000 % 60,
            ms / 1000 % 60,
            ms % 1000
        ));
    }
    let mut child = cmd
        .args(["-flush_packets", "1", "-f", spec.container.extension()])
        .arg(&spec.tmp)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let stderr = child.stderr.take();
    let messages = tokio::spawn(async move {
        let mut text = Vec::new();
        if let Some(mut pipe) = stderr {
            let _ = (&mut pipe).take(4096).read_to_end(&mut text).await;
            // Read on, or ffmpeg would block on a full pipe.
            let _ = tokio::io::copy(&mut pipe, &mut tokio::io::sink()).await;
        }
        String::from_utf8_lossy(&text).trim().to_string()
    });

    let started = Instant::now();
    progress.send_modify(|p| p.started = Some(started));
    // An encode slower than playback is of no use to anyone.
    let longest = Duration::from_secs(60) + Duration::from_millis(spec.duration_ms.max(0) as u64);
    let mut written = 0;
    let mut last_growth = started;
    let status = loop {
        let exited = tokio::select! {
            status = child.wait() => Some(status?),
            () = tokio::time::sleep(TRANSCODE_POLL) => None,
        };
        let len = tokio::fs::metadata(&spec.tmp).await.map_or(0, |m| m.len());
        if len > written {
            written = len;
            last_growth = Instant::now();
            progress.send_modify(|p| p.written = written);
        }
        if let Some(status) = exited {
            break status;
        }
        if is_stopping() {
            child.kill().await?;
            anyhow::bail!("the server is stopping");
        }
        if last_growth.elapsed() > TRANSCODE_STALL
            || (spec.duration_ms > 0 && started.elapsed() > longest)
        {
            child.kill().await?;
            anyhow::bail!("ffmpeg timed out after {} s", started.elapsed().as_secs());
        }
    };
    let messages = messages.await.unwrap_or_default();
    anyhow::ensure!(status.success() && written > 0, "ffmpeg ended with {status}: {messages}");
    if !messages.is_empty() {
        tracing::warn!("ffmpeg while transcoding '{}': {messages}", spec.src.display());
    }
    Ok(())
}

/// Whether a running encode is expected to end within [`TRANSCODE_WAIT`] of its start.
fn finishes_soon(elapsed: Duration, written: u64, expected_bytes: u64) -> bool {
    if elapsed < TRANSCODE_MEASURE {
        return true;
    }
    let share_done = (written as f64 / expected_bytes.max(1) as f64).clamp(f64::EPSILON, 1.0);
    elapsed.as_secs_f64() / share_done <= TRANSCODE_WAIT.as_secs_f64()
}

enum Transcode {
    Finished(File),
    Growing(File, watch::Receiver<TranscodeProgress>),
    Failed,
}

/// Returns the finished file, or the growing one if finishing takes too long and the client
/// wants it from the start. Requests for other ranges wait, because the length is not known yet.
async fn transcode(spec: TranscodeSpec, whole_file: bool) -> Transcode {
    let out = spec.out.clone();
    if let Ok(file) = File::open(&out).await {
        touch_mtime(&out);
        return Transcode::Finished(file);
    }
    if !tokio::fs::try_exists(&spec.src).await.unwrap_or(false) {
        return Transcode::Failed;
    }
    let expected_bytes = u64::from(spec.kbps) * spec.duration_ms.max(0) as u64 / 8;
    let Some((tmp, mut client)) = join_transcode(spec) else {
        return Transcode::Failed;
    };
    loop {
        let now = *client.borrow_and_update();
        match now.state {
            TranscodeState::Done => {
                return File::open(&out).await.map_or(Transcode::Failed, Transcode::Finished);
            }
            TranscodeState::Failed => return Transcode::Failed,
            TranscodeState::Running => {}
        }
        if whole_file
            && now.written > 0
            && now.started.is_some_and(|at| !finishes_soon(at.elapsed(), now.written, expected_bytes))
            && let Ok(file) = File::open(&tmp).await
        {
            return Transcode::Growing(file, client);
        }
        if client.changed().await.is_err() {
            return Transcode::Failed;
        }
    }
}

/// Reads a file that is still being written, up to its real end.
struct GrowingFile {
    pipe: DuplexStream,
    /// Also keeps the job alive for as long as the client reads.
    progress: watch::Receiver<TranscodeProgress>,
}

impl GrowingFile {
    fn new(file: File, progress: watch::Receiver<TranscodeProgress>) -> Self {
        let (pipe, writer) = tokio::io::duplex(STREAM_CHUNK);
        tokio::spawn(copy_growing(file, writer, progress.clone()));
        Self { pipe, progress }
    }
}

async fn copy_growing(
    mut file: File,
    mut writer: DuplexStream,
    mut progress: watch::Receiver<TranscodeProgress>,
) -> std::io::Result<()> {
    let mut sent = 0;
    loop {
        let now = *progress.borrow_and_update();
        if sent < now.written {
            let mut part = (&mut file).take(now.written - sent);
            sent += tokio::io::copy(&mut part, &mut writer).await?;
        } else if now.state != TranscodeState::Running || progress.changed().await.is_err() {
            return Ok(());
        }
    }
}

impl AsyncRead for GrowingFile {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        ready!(Pin::new(&mut self.pipe).poll_read(cx, buf))?;
        let at_end = buf.filled().len() == before;
        if at_end && self.progress.borrow().state != TranscodeState::Done {
            // An error breaks the connection. A normal end would look like the end of the song.
            return Poll::Ready(Err(std::io::Error::other("transcode failed")));
        }
        Poll::Ready(Ok(()))
    }
}

/// Whether the client can be given the original instead of a transcode.
fn can_play_original(loc: &TrackFileLocation, mime: &str, headers: &HeaderMap) -> bool {
    // AAC never gets near this bitrate. In an MP4 file it is ALAC, which browsers cannot decode.
    let is_alac = mime == "audio/mp4" && loc.source_kbps().is_some_and(|kbps| kbps > 512);
    !is_alac && accepts(headers, mime)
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
        Err(err) => return internal_error("stream_track", err),
    };
    let mime = mime_for_format(&loc.format, &loc.abs_path);

    let target_quality = match query.quality.as_deref() {
        Some("high") => Some(("high", 192u32)),
        Some("medium") => Some(("medium", 128u32)),
        Some("low") => Some(("low", 64u32)),
        _ => None,
    };

    // A transcode near or above the bitrate of the source only loses quality.
    if let Some((q_name, kbps)) = target_quality
        && loc.source_kbps().is_none_or(|source| source > i64::from(kbps) + 16)
    {
        let version = format!("{id}_{}_{q_name}", loc.mtime);
        if let Some(res) = serve_transcode(&state, &loc, &version, Container::Webm, kbps, &headers).await {
            return res;
        }
        if !can_play_original(&loc, mime, &headers) {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({ "error": "transcode_failed" })),
            )
                .into_response();
        }
    }

    serve_original(&loc.abs_path, mime, &headers, None).await
}

/// `version` names the file in the cache. `None` when it could not be made.
async fn serve_transcode(
    state: &AppState,
    loc: &TrackFileLocation,
    version: &str,
    container: Container,
    kbps: u32,
    headers: &HeaderMap,
) -> Option<Response> {
    let dir = state.config.cache_dir().join("transcodes");
    let extension = container.extension();
    let spec = TranscodeSpec {
        container,
        src: loc.abs_path.clone(),
        out: dir.join(format!("{version}.{extension}")),
        tmp: dir.join(format!("{version}.{}.tmp.{extension}", uuid::Uuid::now_v7())),
        kbps,
        duration_ms: loc.duration_ms,
        channels: loc.channels,
        max_cache_bytes: state.config.transcode_cache_max_bytes(),
    };
    match transcode(spec, wants_whole_file(headers)).await {
        Transcode::Finished(file) => {
            Some(serve_file_with_range(file, version, container.mime(), headers, None).await)
        }
        Transcode::Growing(file, progress) => {
            let stream = ReaderStream::with_capacity(GrowingFile::new(file, progress), STREAM_CHUNK);
            Some(
                (
                    [
                        (header::CONTENT_TYPE, container.mime()),
                        (header::ACCEPT_RANGES, "none"),
                        (header::CACHE_CONTROL, "no-store"),
                    ],
                    Body::from_stream(stream),
                )
                    .into_response(),
            )
        }
        Transcode::Failed => None,
    }
}

const SUBSONIC_KBPS: [u32; 9] = [32, 48, 64, 96, 128, 160, 192, 256, 320];
/// When an app asks for another format without a bitrate.
const SUBSONIC_DEFAULT_KBPS: u32 = 192;

/// What an app of the Subsonic API gets for a format and a bitrate, 0 being any. `None` is the
/// original file.
fn subsonic_transcode(loc: &TrackFileLocation, format: Option<&str>, max_kbps: u32) -> Option<(Container, u32)> {
    let format = format.map(str::to_ascii_lowercase).filter(|f| !f.is_empty());
    if format.as_deref() == Some("raw") {
        return None;
    }
    let extension = loc.abs_path.extension().and_then(|ext| ext.to_str()).unwrap_or_default();
    let is_other_format =
        format.as_deref().is_some_and(|f| f != loc.format && !extension.eq_ignore_ascii_case(f));
    let is_too_big = max_kbps > 0 && loc.source_kbps().is_none_or(|source| source > i64::from(max_kbps));
    if !is_other_format && !is_too_big {
        return None;
    }
    let container = match format.as_deref() {
        Some("opus" | "ogg" | "oga") => Container::Ogg,
        Some("webm") => Container::Webm,
        // What everything can play.
        _ => Container::Mp3,
    };
    let wanted = if max_kbps > 0 { max_kbps } else { SUBSONIC_DEFAULT_KBPS };
    let [lowest, ..] = SUBSONIC_KBPS;
    Some((container, SUBSONIC_KBPS.into_iter().rfind(|kbps| *kbps <= wanted).unwrap_or(lowest)))
}

/// `None` when the user has no such track.
pub(super) async fn stream_subsonic(
    state: &AppState,
    user: &AuthUser,
    id: &str,
    format: Option<&str>,
    max_kbps: u32,
    headers: &HeaderMap,
) -> rusqlite::Result<Option<Response>> {
    let Some(loc) = resolve_track_location(state, id)? else {
        return Ok(None);
    };
    if !user_can_access_library(&state.db, user, &loc.library_id)? {
        return Ok(None);
    }
    if let Some((container, kbps)) = subsonic_transcode(&loc, format, max_kbps) {
        let version = format!("{id}_{}_{kbps}k", loc.mtime);
        if let Some(res) = serve_transcode(state, &loc, &version, container, kbps, headers).await {
            return Ok(Some(res));
        }
    }
    let mime = mime_for_format(&loc.format, &loc.abs_path);
    Ok(Some(serve_original(&loc.abs_path, mime, headers, None).await))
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
        Err(err) => return internal_error("download_track_file", err),
    };

    let filename = loc
        .abs_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(&loc.rel_path);
    let mime = mime_for_format(&loc.format, &loc.abs_path);
    serve_original(&loc.abs_path, mime, &headers, Some(filename)).await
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
        Err(err) => return internal_error("get_track_cover", err),
    };

    let Some(cover_hash) = loc.cover_hash else {
        return StatusCode::NOT_FOUND.into_response();
    };

    let is_known = query.v.as_deref() == Some(cover_hash.as_str());
    serve_cover(&state, cover_hash, query.size, is_known, &headers).await
}

/// With `is_forever` the address can never mean another picture.
pub(super) async fn serve_cover(
    state: &AppState,
    cover_hash: String,
    size: Option<u32>,
    is_forever: bool,
    headers: &HeaderMap,
) -> Response {
    let cache_dir = state.config.cache_dir();
    let etag = format!(
        "\"{}-{}\"",
        cover_hash,
        size.map(thumb_size).unwrap_or(0)
    );
    let cache_control = if is_forever {
        "private, max-age=31536000, immutable"
    } else {
        "private, no-cache"
    };
    if headers
        .get(header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.split(',').any(|candidate| candidate.trim() == etag))
    {
        return (
            StatusCode::NOT_MODIFIED,
            [(header::CACHE_CONTROL, cache_control.to_string()), (header::ETAG, etag)],
        )
            .into_response();
    }

    let loaded = tokio::task::spawn_blocking(move || load_cover_bytes(&cache_dir, &cover_hash, size))
        .await;

    match loaded {
        Ok(Ok(Some((bytes, mime)))) => (
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, mime.to_string()),
                (header::CACHE_CONTROL, cache_control.to_string()),
                (header::ETAG, etag),
            ],
            bytes,
        )
            .into_response(),
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(err)) => internal_error("get_track_cover", err),
        Err(err) => internal_error("get_track_cover", err),
    }
}

/// Stores a waveform, or that the file has none. Errors that say nothing about the file are not
/// stored.
fn store_waveform(
    c: &rusqlite::Connection,
    id: &str,
    mtime: i64,
    computed: &Result<Vec<u8>, AnalysisError>,
) -> rusqlite::Result<()> {
    let (blob, failed_at) = match computed {
        Ok(blob) => (Some(blob), None),
        Err(AnalysisError::Timeout(_) | AnalysisError::Failed(_)) => (None, Some(now_unix())),
        Err(AnalysisError::Busy | AnalysisError::FfmpegNotFound) => return Ok(()),
    };
    // The file may have been replaced meanwhile. Then the result belongs to the old one.
    c.execute(
        "UPDATE tracks SET waveform_blob = ?1, waveform_failed_at = ?2 WHERE id = ?3 AND mtime = ?4",
        params![blob, failed_at, id, mtime],
    )?;
    Ok(())
}

fn waveform_unavailable() -> Response {
    (
        StatusCode::NOT_FOUND,
        Json(serde_json::json!({ "error": "waveform_unavailable" })),
    )
        .into_response()
}

fn waveform_response(computed: Result<Vec<u8>, AnalysisError>, rel_path: &str) -> Response {
    match computed {
        Ok(blob) => (
            StatusCode::OK,
            Json(serde_json::json!({ "peaks": blob_to_peaks(&blob) })),
        )
            .into_response(),
        Err(AnalysisError::Busy) => (
            StatusCode::SERVICE_UNAVAILABLE,
            [(header::RETRY_AFTER, WAVEFORM_BUSY_SECS)],
            Json(serde_json::json!({ "error": "waveform_busy" })),
        )
            .into_response(),
        Err(err) => {
            tracing::warn!("Waveform failed for '{rel_path}': {err}");
            waveform_unavailable()
        }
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
        Err(err) => return internal_error("get_track_waveform", err),
    };

    let cached: rusqlite::Result<(Option<Vec<u8>>, Option<i64>)> = state.db.with_conn(|c| {
        c.query_row(
            "SELECT waveform_blob, waveform_failed_at FROM tracks WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
    });
    let (blob, failed_at) = match cached {
        Ok(row) => row,
        Err(err) => return internal_error("get_track_waveform", err),
    };

    if let Some(blob) = blob
        && blob.len() == WAVEFORM_BUCKETS
    {
        return waveform_response(Ok(blob), &loc.rel_path);
    }
    if failed_at.is_some_and(|at| now_unix() - at < WAVEFORM_RETRY_SECS) {
        return waveform_unavailable();
    }

    let abs_path = loc.abs_path;
    let db = state.db.clone();

    let computed = tokio::task::spawn_blocking(move || {
        let computed = compute_waveform_ffmpeg(&abs_path);
        db.with_conn(|c| store_waveform(c, &id, loc.mtime, &computed))?;
        anyhow::Ok(computed)
    })
    .await;

    match computed {
        Ok(Ok(computed)) => waveform_response(computed, &loc.rel_path),
        Ok(Err(err)) => internal_error("get_track_waveform", err),
        Err(err) => internal_error("get_track_waveform", err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::{json_body, minimal_wav_bytes, setup_owner_bearer, test_state};
    use crate::{build_app, library};
    use axum::Router;
    use axum::http::Request;
    use tower::ServiceExt;

    const EBML_MAGIC: &[u8] = b"\x1a\x45\xdf\xa3";

    #[test]
    fn range_headers_follow_the_rfc() {
        use ByteRange::{Full, Part, Unsatisfiable};
        for (raw, expected) in [
            ("bytes=0-", Part(0, 99)),
            ("bytes=0-0", Part(0, 0)),
            ("Bytes = 10-19", Part(10, 19)),
            ("bytes=90-500", Part(90, 99)),
            ("bytes=90-99999999999999999999999", Part(90, 99)),
            ("bytes=-10", Part(90, 99)),
            ("bytes=-500", Part(0, 99)),
            // Valid, but nothing there.
            ("bytes=100-", Unsatisfiable),
            ("bytes=100-200", Unsatisfiable),
            ("bytes=99999999999999999999999-", Unsatisfiable),
            ("bytes=-0", Unsatisfiable),
            // Malformed, unknown or multiple ranges are as good as none.
            ("bytes=20-10", Full),
            ("bytes=abc", Full),
            ("bytes=a-b", Full),
            ("bytes=5-b", Full),
            ("bytes=+5-10", Full),
            ("bytes=-", Full),
            ("bytes=", Full),
            ("bytes", Full),
            ("seconds=0-10", Full),
            ("bytes=0-10,20-30", Full),
        ] {
            assert_eq!(parse_range(raw, 100), expected, "{raw}");
        }
        assert_eq!(parse_range("bytes=0-", 0), Full);
    }

    #[test]
    fn only_open_requests_from_the_start_can_use_a_growing_file() {
        let whole = |range: Option<&str>| {
            let mut headers = HeaderMap::new();
            if let Some(range) = range {
                headers.insert(header::RANGE, range.parse().unwrap());
            }
            wants_whole_file(&headers)
        };
        assert!(whole(None) && whole(Some("bytes=0-")) && whole(Some("bytes=nonsense")));
        assert!(!whole(Some("bytes=0-1")) && !whole(Some("bytes=5-")) && !whole(Some("bytes=-5")));
    }

    #[test]
    fn clients_wait_only_for_transcodes_that_end_soon() {
        let secs = Duration::from_secs_f64;
        assert!(finishes_soon(secs(0.1), 1, 1_000_000));
        assert!(finishes_soon(secs(0.5), 500_000, 1_000_000));
        assert!(finishes_soon(secs(2.0), 1_200_000, 1_000_000));
        assert!(!finishes_soon(secs(0.5), 10_000, 1_000_000));
        let late = TRANSCODE_WAIT + secs(0.1);
        assert!(!finishes_soon(late, 1_000_000, 1_000_000));
        assert!(!finishes_soon(late, 1_000, 0));
    }

    #[test]
    fn accept_header_decides_whether_the_original_will_do() {
        let ok = |accept: Option<&str>| {
            let mut headers = HeaderMap::new();
            if let Some(accept) = accept {
                headers.insert(header::ACCEPT, accept.parse().unwrap());
            }
            accepts(&headers, "audio/flac")
        };
        assert!(ok(None) && ok(Some("*/*")) && ok(Some("audio/webm, audio/*;q=0.9")));
        assert!(ok(Some("audio/ogg;q=1, Audio/FLAC")));
        assert!(!ok(Some("audio/webm,audio/ogg")) && !ok(Some("audio/webm, audio/flac;q=0")));
    }

    fn growing(dir: &std::path::Path) -> (std::fs::File, watch::Sender<TranscodeProgress>, PathBuf) {
        let path = dir.join("x.tmp.webm");
        let file = std::fs::File::create(&path).unwrap();
        let (progress, _) = watch::channel(TranscodeProgress {
            state: TranscodeState::Running,
            started: Some(Instant::now()),
            written: 0,
        });
        (file, progress, path)
    }

    #[tokio::test]
    async fn a_growing_file_is_sent_as_it_grows_and_ends_with_the_encode() {
        use std::io::Write;
        let dir = tempfile::tempdir().unwrap();
        let (mut file, progress, path) = growing(dir.path());
        let mut body = GrowingFile::new(File::open(&path).await.unwrap(), progress.subscribe());

        let mut expected = Vec::new();
        for round in 0..3u8 {
            // Larger than the buffer between the file and the client.
            let part = vec![round; STREAM_CHUNK * 2 + 7];
            file.write_all(&part).unwrap();
            expected.extend_from_slice(&part);
            progress.send_modify(|p| p.written = expected.len() as u64);
            let mut got = vec![0; part.len()];
            body.read_exact(&mut got).await.unwrap();
            assert!(got == part);
        }
        let mut one = [0; 1];
        let waiting = tokio::time::timeout(Duration::from_millis(50), body.read(&mut one)).await;
        assert!(waiting.is_err(), "the end of the file so far is not the end of the song");

        file.write_all(b"end").unwrap();
        progress.send_modify(|p| {
            p.written += 3;
            p.state = TranscodeState::Done;
        });
        let mut rest = Vec::new();
        body.read_to_end(&mut rest).await.unwrap();
        assert_eq!(rest, b"end");
    }

    #[tokio::test]
    async fn a_transcode_that_breaks_off_is_an_error_for_the_client() {
        use std::io::Write;
        let dir = tempfile::tempdir().unwrap();
        let (mut file, progress, path) = growing(dir.path());
        let mut body = GrowingFile::new(File::open(&path).await.unwrap(), progress.subscribe());
        file.write_all(b"half").unwrap();
        progress.send_modify(|p| {
            p.written = 4;
            p.state = TranscodeState::Failed;
        });
        let mut got = Vec::new();
        assert!(body.read_to_end(&mut got).await.is_err());
        assert_eq!(got, b"half");
        // Leaving frees the job at once.
        drop(body);
        tokio::time::timeout(Duration::from_secs(1), progress.closed()).await.unwrap();
    }

    struct Fixture {
        data: tempfile::TempDir,
        music: tempfile::TempDir,
        state: AppState,
        app: Router,
        token: String,
    }

    impl Fixture {
        async fn new() -> Self {
            let (data, state) = test_state();
            let music = tempfile::tempdir().unwrap();
            library::create_library(&state.db, "Music", music.path(), None, true).unwrap();
            let app = build_app(state.clone());
            let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
            Self {
                data,
                music,
                state,
                app,
                token,
            }
        }

        /// Adds a track whose id is its file name, without scanning.
        fn add(&self, name: &str, bytes: &[u8], format: &str, kbps: Option<i64>, duration_ms: i64) {
            let path = self.music.path().join(name);
            if !path.exists() {
                std::fs::write(&path, bytes).unwrap();
            }
            let size = std::fs::metadata(&path).unwrap().len() as i64;
            self.sql(
                "INSERT INTO tracks (id, library_id, rel_path, file_size, mtime, format, duration_ms,
                                     bitrate_kbps, channels, title, artist, created_at, updated_at)
                 SELECT ?1, id, ?1, ?2, 1, ?3, ?4, ?5, 2, ?1, 'Artist', 0, 0 FROM libraries",
                params![name, size, format, duration_ms, kbps],
            );
        }

        /// Has ffmpeg make a two second tone with the given output arguments.
        fn add_tone(&self, name: &str, format: &str, kbps: i64, args: &[&str]) {
            let path = self.music.path().join(name);
            let status = std::process::Command::new("ffmpeg")
                .args(["-v", "error", "-f", "lavfi", "-i", "sine=duration=2"])
                .args(args)
                .arg(&path)
                .status()
                .unwrap();
            assert!(status.success());
            self.add(name, b"", format, Some(kbps), 2000);
        }

        async fn get(&self, uri: &str, extra: &[(header::HeaderName, &str)]) -> Response {
            let mut req = Request::builder()
                .uri(format!("/api/v1/tracks/{uri}"))
                .header(header::AUTHORIZATION, format!("Bearer {}", self.token));
            for (name, value) in extra {
                req = req.header(name, *value);
            }
            self.app.clone().oneshot(req.body(Body::empty()).unwrap()).await.unwrap()
        }

        fn sql(&self, sql: &str, args: impl rusqlite::Params) {
            self.state.db.with_conn(|c| c.execute(sql, args)).unwrap();
        }

        fn transcodes(&self) -> Vec<String> {
            let dir = self.data.path().join("cache/transcodes");
            std::fs::read_dir(dir)
                .map(|d| d.flatten().map(|e| e.file_name().into_string().unwrap()).collect())
                .unwrap_or_default()
        }

        fn spec(&self, name: &str) -> TranscodeSpec {
            let dir = self.data.path().join("cache/transcodes");
            TranscodeSpec {
                container: Container::Webm,
                src: self.music.path().join(name),
                out: dir.join(format!("{name}.webm")),
                tmp: dir.join(format!("{name}.{}.tmp.webm", uuid::Uuid::now_v7())),
                kbps: 64,
                duration_ms: 2000,
                channels: Some(2),
                max_cache_bytes: u64::MAX,
            }
        }
    }

    fn head<'a>(res: &'a Response, name: &header::HeaderName) -> &'a str {
        res.headers().get(name).map_or("", |v| v.to_str().unwrap())
    }

    async fn body(res: Response) -> Vec<u8> {
        axum::body::to_bytes(res.into_body(), usize::MAX).await.unwrap().to_vec()
    }

    #[tokio::test]
    async fn transcodes_are_cached_seekable_and_need_no_encoder_the_second_time() {
        let f = Fixture::new().await;
        // Six channels in the layout libopus refuses.
        let surround = "pan=5.1(side)|FL=c0|FR=c0|FC=c0|LFE=c0|SL=c0|SR=c0";
        f.add_tone("t.flac", "flac", 900, &["-af", surround]);
        f.sql("UPDATE tracks SET channels = 6", []);

        let res = f.get("t.flac/stream?quality=high", &[(header::RANGE, "bytes=0-")]).await;
        assert_eq!(res.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(head(&res, &header::CONTENT_TYPE), "audio/webm");
        let etag = head(&res, &header::ETAG).to_string();
        let whole = body(res).await;
        assert!(whole.starts_with(EBML_MAGIC));
        assert_eq!(f.transcodes(), ["t.flac_1_high.webm"]);

        let all_encoders = transcode_semaphore().acquire_many(4).await.unwrap();
        let cached = tokio::time::timeout(
            Duration::from_secs(5),
            f.get(
                "t.flac/stream?quality=high",
                &[(header::RANGE, "bytes=100-199"), (header::IF_RANGE, &etag)],
            ),
        )
        .await
        .expect("a cached transcode must not wait for an encoder");
        drop(all_encoders);
        assert_eq!(cached.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            head(&cached, &header::CONTENT_RANGE),
            format!("bytes 100-199/{}", whole.len())
        );
        assert_eq!(body(cached).await, whole[100..200]);
    }

    #[tokio::test]
    async fn every_accepted_container_can_be_transcoded_but_no_list_of_files() {
        let f = Fixture::new().await;
        let fixtures = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../core/tests/fixtures");
        let (progress, _) = watch::channel(TranscodeProgress {
            state: TranscodeState::Running,
            started: None,
            written: 0,
        });
        for entry in std::fs::read_dir(&fixtures).unwrap() {
            let src = entry.unwrap().path();
            for container in [Container::Webm, Container::Ogg, Container::Mp3] {
                let spec = TranscodeSpec { src: src.clone(), container, ..f.spec("t") };
                assert!(encode(&spec, &progress).await.is_ok(), "{} {container:?}", src.display());
            }
        }

        let song = fixtures.join("tagged.mp3");
        std::fs::write(f.music.path().join("list.webm"), format!("ffconcat version 1.0\nfile '{}'\n", song.display()))
            .unwrap();
        assert!(encode(&f.spec("list.webm"), &progress).await.is_err());
    }

    #[test]
    fn subsonic_apps_get_the_original_unless_they_need_something_else() {
        let song = |name: &str, format: &str, kbps: i64| TrackFileLocation {
            library_id: String::new(),
            abs_path: PathBuf::from(name),
            rel_path: name.to_string(),
            format: format.to_string(),
            bitrate_kbps: Some(kbps),
            mtime: 1,
            cover_hash: None,
            file_size: 1,
            duration_ms: 1000,
            channels: Some(2),
        };
        let (flac, mp3) = (song("a.FLAC", "flac", 900), song("a.mp3", "mp3", 192));
        for (loc, format, max_kbps, expected) in [
            (&flac, None, 0, None),
            (&flac, Some(""), 0, None),
            (&flac, Some("raw"), 128, None),
            (&flac, Some("flac"), 0, None),
            (&flac, None, 1000, None),
            (&flac, None, 320, Some((Container::Mp3, 320))),
            (&flac, Some("opus"), 130, Some((Container::Ogg, 128))),
            (&flac, Some("mp3"), 0, Some((Container::Mp3, 192))),
            (&flac, Some("aac"), 9999, Some((Container::Mp3, 320))),
            (&mp3, Some("MP3"), 192, None),
            (&mp3, Some("mp3"), 100, Some((Container::Mp3, 96))),
            (&mp3, None, 1, Some((Container::Mp3, 32))),
        ] {
            assert_eq!(subsonic_transcode(loc, format, max_kbps), expected, "{} {format:?} {max_kbps}", loc.rel_path);
        }
    }

    #[tokio::test]
    async fn never_transcodes_to_more_than_the_source_has() {
        let f = Fixture::new().await;
        f.add_tone("t.mp3", "mp3", 128, &["-b:a", "128k"]);
        let original = std::fs::read(f.music.path().join("t.mp3")).unwrap();
        for quality in ["high", "medium"] {
            let res = f.get(&format!("t.mp3/stream?quality={quality}"), &[]).await;
            assert_eq!(head(&res, &header::CONTENT_TYPE), "audio/mpeg");
            assert_eq!(body(res).await, original);
        }
        // Without a tagged bitrate the average counts.
        f.sql("UPDATE tracks SET bitrate_kbps = NULL", []);
        let res = f.get("t.mp3/stream?quality=high", &[]).await;
        assert_eq!(head(&res, &header::CONTENT_TYPE), "audio/mpeg");
        assert_eq!(f.transcodes(), Vec::<String>::new());

        let res = f.get("t.mp3/stream?quality=low", &[]).await;
        assert_eq!(head(&res, &header::CONTENT_TYPE), "audio/webm");
        assert!(body(res).await.len() < original.len());
    }

    #[tokio::test]
    async fn a_failed_transcode_falls_back_only_to_what_the_client_can_play() {
        let f = Fixture::new().await;
        let junk = vec![7u8; 5000];
        f.add("junk.flac", &junk, "flac", Some(900), 60_000);
        f.add("alac.m4a", &junk, "m4a", Some(900), 60_000);

        for range in [None, Some("bytes=1000-")] {
            let extra: Vec<_> = range.map(|r| (header::RANGE, r)).into_iter().collect();
            let res = f.get("junk.flac/stream?quality=high", &extra).await;
            assert!(res.status().is_success());
            assert_eq!(head(&res, &header::CONTENT_TYPE), "audio/flac");
            assert_eq!(body(res).await.len(), if range.is_some() { 4000 } else { 5000 });
        }
        for (uri, accept) in [("junk.flac", "audio/webm"), ("alac.m4a", "*/*")] {
            let res = f
                .get(&format!("{uri}/stream?quality=high"), &[(header::ACCEPT, accept)])
                .await;
            assert_eq!(res.status(), StatusCode::INTERNAL_SERVER_ERROR);
            assert_eq!(json_body(res).await["error"], "transcode_failed");
        }
        assert_eq!(f.transcodes(), Vec::<String>::new());
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn clients_share_one_encode_that_dies_when_all_have_left() {
        use std::os::unix::fs::OpenOptionsExt;
        const O_NONBLOCK: i32 = 0o4000;
        let f = Fixture::new().await;
        // ffmpeg waits forever for a pipe that nobody writes to.
        let pipe = f.music.path().join("pipe.flac");
        assert!(std::process::Command::new("mkfifo").arg(&pipe).status().unwrap().success());
        let ffmpeg_reads = || {
            std::fs::OpenOptions::new()
                .write(true)
                .custom_flags(O_NONBLOCK)
                .open(&pipe)
                .is_ok()
        };

        let (tmp, first) = join_transcode(f.spec("pipe.flac")).unwrap();
        let (same, second) = join_transcode(f.spec("pipe.flac")).unwrap();
        assert_eq!(tmp, same);
        drop(first);
        tokio::time::sleep(TRANSCODE_LINGER + Duration::from_millis(300)).await;
        drop(second);
        // A client that comes back in time finds its encode again.
        let (same, third) = join_transcode(f.spec("pipe.flac")).unwrap();
        assert_eq!(tmp, same);
        drop(third);

        let out = f.spec("pipe.flac").out;
        let gone = async {
            while transcode_jobs().running.contains_key(&out) || ffmpeg_reads() {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        };
        tokio::time::timeout(Duration::from_secs(10), gone).await.expect("ffmpeg still runs");
        assert_eq!(f.transcodes(), Vec::<String>::new());
    }

    #[tokio::test]
    async fn originals_answer_ranges_and_raw_aac_has_its_own_type() {
        let f = Fixture::new().await;
        let bytes: Vec<u8> = (0..=255).collect();
        f.add("raw.aac", &bytes, "m4a", None, 0);

        let res = f.get("raw.aac/stream", &[]).await;
        assert_eq!(head(&res, &header::CONTENT_TYPE), "audio/aac");
        let etag = head(&res, &header::ETAG).to_string();
        for (extra, status, len) in [
            (vec![(header::RANGE, "bytes=10-19")], 206, 10),
            (vec![(header::RANGE, "bytes=10-19,30-39")], 200, 256),
            (vec![(header::RANGE, "bytes=x-y")], 200, 256),
            (vec![(header::RANGE, "bytes=256-")], 416, 0),
            (vec![(header::RANGE, "bytes=10-19"), (header::IF_RANGE, etag.as_str())], 206, 10),
            (vec![(header::RANGE, "bytes=10-19"), (header::IF_RANGE, "\"old\"")], 200, 256),
        ] {
            let res = f.get("raw.aac/stream", &extra).await;
            assert_eq!(res.status().as_u16(), status, "{extra:?}");
            assert_eq!(body(res).await.len(), len, "{extra:?}");
        }
        let res = f.get("raw.aac/stream", &[(header::RANGE, "bytes=256-")]).await;
        assert_eq!(head(&res, &header::CONTENT_RANGE), "bytes */256");
    }

    #[tokio::test]
    async fn covers_are_immutable_only_under_their_current_hash() {
        let f = Fixture::new().await;
        f.add("a.wav", &minimal_wav_bytes(), "wav", None, 100);
        f.sql("UPDATE tracks SET cover_hash = 'abc'", []);
        let covers = f.data.path().join("cache/covers");
        std::fs::create_dir_all(&covers).unwrap();
        std::fs::write(covers.join("abc.orig"), b"\x89PNG\r\n\x1a\n").unwrap();

        for (uri, cache) in [
            ("a.wav/cover", "private, no-cache"),
            ("a.wav/cover?v=old", "private, no-cache"),
            ("a.wav/cover?v=abc", "private, max-age=31536000, immutable"),
        ] {
            let res = f.get(uri, &[]).await;
            assert_eq!(res.status(), StatusCode::OK);
            assert_eq!(head(&res, &header::CACHE_CONTROL), cache);
            let etag = head(&res, &header::ETAG).to_string();
            let res = f.get(uri, &[(header::IF_NONE_MATCH, &etag)]).await;
            assert_eq!(res.status(), StatusCode::NOT_MODIFIED);
            assert_eq!(head(&res, &header::CACHE_CONTROL), cache);
        }
    }

    #[tokio::test]
    async fn sizes_that_give_the_same_cover_share_its_etag() {
        let f = Fixture::new().await;
        f.add("a.wav", &minimal_wav_bytes(), "wav", None, 100);
        f.sql("UPDATE tracks SET cover_hash = 'abc'", []);
        let covers = f.data.path().join("cache/covers");
        std::fs::create_dir_all(&covers).unwrap();
        std::fs::write(covers.join("abc.orig"), b"\x89PNG\r\n\x1a\n").unwrap();
        for (size, etag) in [(1, 128), (128, 128), (300, 512), (512, 512), (9999, 1024)] {
            let res = f.get(&format!("a.wav/cover?size={size}"), &[]).await;
            assert_eq!(head(&res, &header::ETAG), format!("\"abc-{etag}\""));
        }

        // Too many pixels, from before there was a limit.
        std::fs::write(covers.join("abc.orig"), crate::tests::huge_png_bytes()).unwrap();
        for uri in ["a.wav/cover", "a.wav/cover?size=128"] {
            assert_eq!(f.get(uri, &[]).await.status(), StatusCode::NOT_FOUND);
        }
    }

    #[tokio::test]
    async fn failed_waveforms_are_not_stored_as_results() {
        let f = Fixture::new().await;
        f.add("junk.flac", &[7u8; 5000], "flac", None, 1000);
        let res = f.get("junk.flac/waveform", &[]).await;
        assert_eq!(res.status(), StatusCode::NOT_FOUND);
        let (blob, failed): (Option<Vec<u8>>, Option<i64>) = f
            .state
            .db
            .with_conn(|c| {
                c.query_row("SELECT waveform_blob, waveform_failed_at FROM tracks", [], |r| {
                    Ok((r.get(0)?, r.get(1)?))
                })
            })
            .unwrap();
        assert!(blob.is_none() && failed.is_some());

        // The file is fine again, and the failure is old enough to try once more.
        std::fs::write(f.music.path().join("junk.flac"), minimal_wav_bytes()).unwrap();
        assert_eq!(f.get("junk.flac/waveform", &[]).await.status(), StatusCode::NOT_FOUND);
        f.sql("UPDATE tracks SET waveform_failed_at = waveform_failed_at - ?1", [WAVEFORM_RETRY_SECS]);
        let res = f.get("junk.flac/waveform", &[]).await;
        assert_eq!(res.status(), StatusCode::OK);
        assert_eq!(json_body(res).await["peaks"].as_array().unwrap().len(), WAVEFORM_BUCKETS);
    }

    #[tokio::test]
    async fn a_busy_server_is_no_waveform_failure() {
        let f = Fixture::new().await;
        f.add("a.wav", &minimal_wav_bytes(), "wav", None, 100);
        let failed_at = |computed: Result<Vec<u8>, AnalysisError>| -> Option<i64> {
            f.state
                .db
                .with_conn(|c| {
                    store_waveform(c, "a.wav", 1, &computed)?;
                    c.query_row("SELECT waveform_failed_at FROM tracks", [], |r| r.get(0))
                })
                .unwrap()
        };
        assert_eq!(failed_at(Err(AnalysisError::Busy)), None);
        assert_eq!(failed_at(Err(AnalysisError::FfmpegNotFound)), None);
        let res = waveform_response(Err(AnalysisError::Busy), "a.wav");
        assert_eq!(res.status(), StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(head(&res, &header::RETRY_AFTER), WAVEFORM_BUSY_SECS);
        assert_eq!(f.get("a.wav/waveform", &[]).await.status(), StatusCode::OK);

        assert!(failed_at(Err(AnalysisError::Failed("x".into()))).is_some());
        // A success clears the old failure.
        assert_eq!(failed_at(Ok(vec![1; WAVEFORM_BUCKETS])), None);
    }

    #[tokio::test]
    async fn missing_tracks_are_not_served() {
        let f = Fixture::new().await;
        f.add("a.wav", &minimal_wav_bytes(), "wav", Some(900), 100);
        f.sql("UPDATE tracks SET missing_since = 1, cover_hash = 'abc'", []);
        for uri in ["stream", "stream?quality=low", "file", "cover", "waveform"] {
            let res = f.get(&format!("a.wav/{uri}"), &[]).await;
            assert_eq!(res.status(), StatusCode::NOT_FOUND, "{uri}");
        }
    }

    #[test]
    fn new_and_old_transcodes_share_the_cache_limit() {
        let dir = tempfile::tempdir().unwrap();
        for (name, age) in [("old.ogg", 300), ("a.webm", 200), ("b.webm", 100), ("c.tmp.webm", 7200)] {
            let file = std::fs::File::create(dir.path().join(name)).unwrap();
            file.set_len(400).unwrap();
            file.set_modified(std::time::SystemTime::now() - Duration::from_secs(age)).unwrap();
        }
        prune_transcode_cache(dir.path(), 850, None);
        let left = |name: &str| dir.path().join(name).exists();
        assert!(!left("old.ogg") && left("a.webm") && left("b.webm") && !left("c.tmp.webm"));
    }
}
