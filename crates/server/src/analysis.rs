use crate::db::Database;
use crate::library::{library_available, now_unix};
use crate::routes::stream::is_transcoding;
use onritsu_core::{compute_even_volume_gain, ffmpeg_input};
use rusqlite::{OptionalExtension, ToSql, params, params_from_iter};
use std::collections::HashSet;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Condvar, Mutex, PoisonError};
use std::time::{Duration, Instant};

pub const WAVEFORM_BUCKETS: usize = 120;
/// Shortest limit for one ffmpeg run, long recordings get more.
const FFMPEG_TIMEOUT: Duration = Duration::from_secs(90);
/// ffmpeg runs at the same time, background analysis and requests together.
const MAX_PARALLEL_JOBS: usize = 2;
const JOB_SLOT_TIMEOUT: Duration = Duration::from_secs(60);
/// Pause before a file that could not be analyzed is tried again.
const RETRY_FAILED_SECS: i64 = 86_400;
/// How long the tracks of an unavailable library are left alone.
const OFFLINE_RECHECK: Duration = Duration::from_secs(60);
const MAX_STDERR_BYTES: usize = 256 * 1024;
const MAX_MICRO_WINDOWS: usize = 4800;

#[derive(Debug)]
pub enum AnalysisError {
    FfmpegNotFound,
    Timeout(Duration),
    /// Too many other jobs are running.
    Busy,
    Failed(String),
}

impl std::fmt::Display for AnalysisError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AnalysisError::FfmpegNotFound => write!(f, "ffmpeg executable not found in PATH"),
            AnalysisError::Timeout(limit) => write!(f, "ffmpeg timed out after {}s", limit.as_secs()),
            AnalysisError::Busy => write!(f, "too many analysis jobs are running"),
            AnalysisError::Failed(msg) => write!(f, "{msg}"),
        }
    }
}

impl std::error::Error for AnalysisError {}

static STOPPING: AtomicBool = AtomicBool::new(false);

/// Whether the server is about to exit, so that running ffmpeg processes have to end.
pub(crate) fn is_stopping() -> bool {
    STOPPING.load(Ordering::Relaxed)
}

/// Ends all ffmpeg processes, which would outlive the server otherwise.
pub async fn stop_ffmpeg() {
    const LONGEST: Duration = Duration::from_secs(1);
    STOPPING.store(true, Ordering::Relaxed);
    let started = Instant::now();
    let is_running = || *RUNNING_JOBS.lock().unwrap_or_else(PoisonError::into_inner) > 0 || is_transcoding();
    while is_running() && started.elapsed() < LONGEST {
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

static RUNNING_JOBS: Mutex<usize> = Mutex::new(0);
static JOB_FINISHED: Condvar = Condvar::new();

/// Permission to run one ffmpeg process, given back on drop.
struct JobSlot;

impl JobSlot {
    fn acquire(timeout: Duration) -> Result<Self, AnalysisError> {
        let running = RUNNING_JOBS.lock().unwrap_or_else(PoisonError::into_inner);
        let (mut running, _) = JOB_FINISHED
            .wait_timeout_while(running, timeout, |n| *n >= MAX_PARALLEL_JOBS)
            .unwrap_or_else(PoisonError::into_inner);
        if *running >= MAX_PARALLEL_JOBS || is_stopping() {
            return Err(AnalysisError::Busy);
        }
        *running += 1;
        Ok(Self)
    }
}

impl Drop for JobSlot {
    fn drop(&mut self) {
        *RUNNING_JOBS.lock().unwrap_or_else(PoisonError::into_inner) -= 1;
        JOB_FINISHED.notify_one();
    }
}

/// ffmpeg decodes far faster than ten times real time, even on small machines.
fn timeout_for(duration_ms: i64) -> Duration {
    FFMPEG_TIMEOUT.max(Duration::from_millis(duration_ms.max(0) as u64 / 10))
}

fn wait_with_timeout(child: &mut Child, timeout: Duration) -> Result<std::process::ExitStatus, AnalysisError> {
    let start = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return Ok(status),
            Ok(None) => {
                if is_stopping() {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(AnalysisError::Busy);
                }
                if start.elapsed() >= timeout {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(AnalysisError::Timeout(timeout));
                }
                std::thread::sleep(Duration::from_millis(40));
            }
            Err(err) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(AnalysisError::Failed(err.to_string()));
            }
        }
    }
}

fn read_tail_limited<R: Read>(mut reader: R, limit: usize) -> Vec<u8> {
    let mut out = Vec::new();
    let mut buf = [0u8; 8192];
    while let Ok(n) = reader.read(&mut buf) {
        if n == 0 {
            break;
        }
        out.extend_from_slice(&buf[..n]);
        if out.len() > limit * 2 {
            let drain_to = out.len() - limit;
            out.drain(..drain_to);
        }
    }
    if out.len() > limit {
        let drain_to = out.len() - limit;
        out.drain(..drain_to);
    }
    out
}

/// Measures EBU R128 integrated loudness (LUFS) and true peak (dBFS) using external `ffmpeg`.
pub fn measure_loudness_ffmpeg(path: &Path) -> Result<(f64, f64, f64), AnalysisError> {
    measure_loudness_with_timeout(path, FFMPEG_TIMEOUT)
}

fn measure_loudness_with_timeout(
    path: &Path,
    timeout: Duration,
) -> Result<(f64, f64, f64), AnalysisError> {
    let _slot = JobSlot::acquire(JOB_SLOT_TIMEOUT)?;
    let mut child = Command::new("ffmpeg")
        .args(["-hide_banner", "-nostats"])
        .args(ffmpeg_input(path))
        .args(["-map", "0:a:0", "-af", "ebur128=peak=true", "-f", "null", "-"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| {
            if e.kind() == std::io::ErrorKind::NotFound {
                AnalysisError::FfmpegNotFound
            } else {
                AnalysisError::Failed(e.to_string())
            }
        })?;

    let stderr_pipe = child.stderr.take();
    let stderr_handle = std::thread::spawn(move || {
        stderr_pipe
            .map(|pipe| read_tail_limited(pipe, MAX_STDERR_BYTES))
            .unwrap_or_default()
    });

    let wait_res = wait_with_timeout(&mut child, timeout);
    let stderr_bytes = stderr_handle.join().unwrap_or_default();
    let status = wait_res?;

    if !status.success() {
        return Err(AnalysisError::Failed(format!(
            "ffmpeg ebur128 exited with status {status}"
        )));
    }

    let stderr = String::from_utf8_lossy(&stderr_bytes);
    let (lufs, true_peak) = parse_ebur128_summary(&stderr)
        .ok_or_else(|| AnalysisError::Failed("could not parse ffmpeg ebur128 output".into()))?;
    // Silence has no level to correct.
    let gain = if lufs <= SILENCE_LUFS {
        0.0
    } else {
        compute_even_volume_gain(lufs, true_peak)
    };
    Ok((lufs, true_peak, gain))
}

/// Absolute gate of EBU R128, reported when nothing in the file is louder.
const SILENCE_LUFS: f64 = -70.0;
const SILENCE_PEAK_DB: f64 = -120.0;

pub fn parse_ebur128_summary(stderr: &str) -> Option<(f64, f64)> {
    // Take the Summary block at the end of ffmpeg's ebur128 stderr output.
    let summary = stderr.rsplit("Summary:").next()?;
    let mut integrated: Option<f64> = None;
    let mut true_peak: Option<f64> = None;

    for line in summary.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("I:")
            && let Some(num) = rest.split_whitespace().next()
            && let Ok(val) = num.parse::<f64>()
        {
            integrated = Some(val);
        } else if let Some(rest) = trimmed.strip_prefix("Peak:")
            && let Some(num) = rest.split_whitespace().next()
            && let Ok(val) = num.parse::<f64>()
        {
            true_peak = Some(val);
        }
    }

    match (integrated, true_peak) {
        (Some(i), Some(p)) if i.is_finite() && p.is_finite() => Some((i, p)),
        (Some(i), Some(f64::NEG_INFINITY)) if i.is_nan() || i <= SILENCE_LUFS => {
            Some((SILENCE_LUFS, SILENCE_PEAK_DB))
        }
        (Some(i), None) if i.is_finite() => Some((i, -1.0)),
        _ => None,
    }
}

/// Streaming bounded-memory RMS accumulator for mono 16-bit LE PCM.
/// Adaptively merges micro-windows so peak RAM stays under ~100 KiB for any track duration.
pub struct StreamingWaveformAccumulator {
    windows: Vec<(f64, u64)>,
    window_target: u64,
    cur_sum_sq: f64,
    cur_count: u64,
    leftover_byte: Option<u8>,
}

impl Default for StreamingWaveformAccumulator {
    fn default() -> Self {
        Self::new()
    }
}

impl StreamingWaveformAccumulator {
    pub fn new() -> Self {
        Self {
            windows: Vec::with_capacity(MAX_MICRO_WINDOWS),
            window_target: 64,
            cur_sum_sq: 0.0,
            cur_count: 0,
            leftover_byte: None,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.windows.is_empty() && self.cur_count == 0
    }

    pub fn push_bytes(&mut self, mut bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        if let Some(prev) = self.leftover_byte.take() {
            self.push_sample(i16::from_le_bytes([prev, bytes[0]]));
            bytes = &bytes[1..];
        }
        let (pairs, remainder) = bytes.as_chunks::<2>();
        for &pair in pairs {
            self.push_sample(i16::from_le_bytes(pair));
        }
        if let Some(&rem) = remainder.first() {
            self.leftover_byte = Some(rem);
        }
    }

    fn push_sample(&mut self, sample_i16: i16) {
        let s = sample_i16 as f64 / 32768.0;
        self.cur_sum_sq += s * s;
        self.cur_count += 1;
        if self.cur_count >= self.window_target {
            self.windows.push((self.cur_sum_sq, self.cur_count));
            self.cur_sum_sq = 0.0;
            self.cur_count = 0;
            if self.windows.len() >= MAX_MICRO_WINDOWS {
                self.compact_windows();
            }
        }
    }

    fn compact_windows(&mut self) {
        let mut merged = Vec::with_capacity(self.windows.len().div_ceil(2));
        let mut iter = self.windows.drain(..);
        while let Some((sq1, c1)) = iter.next() {
            if let Some((sq2, c2)) = iter.next() {
                merged.push((sq1 + sq2, c1 + c2));
            } else {
                merged.push((sq1, c1));
            }
        }
        drop(iter);
        self.windows = merged;
        self.window_target = self.window_target.saturating_mul(2);
    }

    pub fn finish(mut self) -> Vec<u8> {
        if self.cur_count > 0 {
            self.windows.push((self.cur_sum_sq, self.cur_count));
        }
        let total_samples: u64 = self.windows.iter().map(|(_, c)| *c).sum();
        if total_samples == 0 {
            return vec![32u8; WAVEFORM_BUCKETS];
        }

        let mut bucket_sum_sq = [0.0f64; WAVEFORM_BUCKETS];
        let mut bucket_count = [0u64; WAVEFORM_BUCKETS];
        let mut offset: u64 = 0;
        for (sq, cnt) in self.windows {
            let mid = offset + cnt / 2;
            let b = ((mid as u128 * WAVEFORM_BUCKETS as u128) / total_samples as u128)
                .min((WAVEFORM_BUCKETS - 1) as u128) as usize;
            bucket_sum_sq[b] += sq;
            bucket_count[b] += cnt;
            offset += cnt;
        }

        let raw: Vec<f64> = (0..WAVEFORM_BUCKETS)
            .map(|b| {
                if bucket_count[b] == 0 {
                    0.0
                } else {
                    (bucket_sum_sq[b] / bucket_count[b] as f64).sqrt()
                }
            })
            .collect();

        normalize_waveform_rms(raw)
    }
}

fn normalize_waveform_rms(raw: Vec<f64>) -> Vec<u8> {
    let mut sorted = raw.clone();
    sorted.sort_by(|a, b| a.total_cmp(b));
    let lo = sorted[(WAVEFORM_BUCKETS as f64 * 0.05) as usize];
    let hi = sorted[((WAVEFORM_BUCKETS as f64 * 0.98) as usize).min(WAVEFORM_BUCKETS - 1)];
    let span = (hi - lo).max(1e-6);

    raw.into_iter()
        .map(|v| {
            let norm = if hi < 1e-5 {
                0.1
            } else {
                0.08 + 0.92 * ((v - lo) / span).clamp(0.0, 1.0)
            };
            (norm * 255.0).round().clamp(1.0, 255.0) as u8
        })
        .collect()
}

/// Computes 120 stretched RMS waveform peaks (0..255) via streaming external `ffmpeg` mono PCM decode.
pub fn compute_waveform_ffmpeg(path: &Path) -> Result<Vec<u8>, AnalysisError> {
    compute_waveform_with_timeout(path, FFMPEG_TIMEOUT)
}

fn compute_waveform_with_timeout(path: &Path, timeout: Duration) -> Result<Vec<u8>, AnalysisError> {
    let _slot = JobSlot::acquire(JOB_SLOT_TIMEOUT)?;
    let mut child = Command::new("ffmpeg")
        .args(["-v", "error"])
        .args(ffmpeg_input(path))
        .args(["-map", "0:a:0", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| {
            if e.kind() == std::io::ErrorKind::NotFound {
                AnalysisError::FfmpegNotFound
            } else {
                AnalysisError::Failed(e.to_string())
            }
        })?;

    let stdout_pipe = child.stdout.take();
    let stderr_pipe = child.stderr.take();

    let stdout_handle = std::thread::spawn(move || {
        let mut acc = StreamingWaveformAccumulator::new();
        if let Some(mut pipe) = stdout_pipe {
            let mut buf = [0u8; 32 * 1024];
            while let Ok(n) = pipe.read(&mut buf) {
                if n == 0 {
                    break;
                }
                acc.push_bytes(&buf[..n]);
            }
        }
        (!acc.is_empty()).then(|| acc.finish())
    });

    let stderr_handle = std::thread::spawn(move || {
        stderr_pipe
            .map(|pipe| read_tail_limited(pipe, 16 * 1024))
            .unwrap_or_default()
    });

    let wait_res = wait_with_timeout(&mut child, timeout);
    let peaks = stdout_handle.join().ok().flatten();
    let _ = stderr_handle.join();
    let status = wait_res?;

    if !status.success() {
        return Err(AnalysisError::Failed(format!(
            "ffmpeg waveform decode exited with status {status}"
        )));
    }

    peaks.ok_or_else(|| AnalysisError::Failed("no audio samples".into()))
}

/// Computes stretched RMS peaks (`0..255`, length [`WAVEFORM_BUCKETS`]) from mono 16-bit LE PCM.
pub fn compute_waveform_from_pcm_s16le(pcm: &[u8]) -> Vec<u8> {
    let total_samples = pcm.len() / 2;
    if total_samples == 0 {
        return vec![32u8; WAVEFORM_BUCKETS];
    }

    let mut raw = Vec::with_capacity(WAVEFORM_BUCKETS);
    for b in 0..WAVEFORM_BUCKETS {
        let start = b * total_samples / WAVEFORM_BUCKETS;
        let end = ((b + 1) * total_samples / WAVEFORM_BUCKETS)
            .max(start + 1)
            .min(total_samples);
        let mut sum_sq = 0.0f64;
        let count = (end - start).max(1) as f64;
        for s in start..end {
            let idx = s * 2;
            let sample = i16::from_le_bytes([pcm[idx], pcm[idx + 1]]) as f64 / 32768.0;
            sum_sq += sample * sample;
        }
        raw.push((sum_sq / count).sqrt());
    }

    normalize_waveform_rms(raw)
}

pub fn blob_to_peaks(blob: &[u8]) -> Vec<f32> {
    blob.iter().map(|&b| (b as f32) / 255.0).collect()
}

struct AnalysisJob {
    track_id: String,
    library_id: String,
    root: PathBuf,
    path: PathBuf,
    file_size: i64,
    mtime: i64,
    duration_ms: i64,
    need_loudness: bool,
    need_waveform: bool,
}

/// Finds the newest visible track that lacks a result and did not fail recently.
fn next_job(db: &Database, now: i64, offline: &HashSet<String>) -> rusqlite::Result<Option<AnalysisJob>> {
    let retry_before = now - RETRY_FAILED_SECS;
    db.with_conn(|c| {
        let sql = format!(
            "SELECT t.id, t.library_id, l.root_path, t.rel_path, t.file_size, t.mtime, t.duration_ms,
                    t.replay_gain_db IS NULL AND COALESCE(t.loudness_failed_at, 0) <= {retry_before}
                        AS need_loudness,
                    t.waveform_blob IS NULL AND COALESCE(t.waveform_failed_at, 0) <= {retry_before}
                        AS need_waveform
             FROM tracks t
             JOIN libraries l ON l.id = t.library_id
             WHERE t.missing_since IS NULL
               AND t.library_id NOT IN ({})
               AND (need_loudness OR need_waveform)
             ORDER BY t.created_at DESC
             LIMIT 1",
            vec!["?"; offline.len()].join(", ")
        );
        c.query_row(&sql, params_from_iter(offline), |r| {
            let root = PathBuf::from(r.get::<_, String>(2)?);
            Ok(AnalysisJob {
                track_id: r.get(0)?,
                library_id: r.get(1)?,
                path: root.join(r.get::<_, String>(3)?),
                root,
                file_size: r.get(4)?,
                mtime: r.get(5)?,
                duration_ms: r.get(6)?,
                need_loudness: r.get(7)?,
                need_waveform: r.get(8)?,
            })
        })
        .optional()
    })
}

#[derive(Debug, PartialEq, Eq)]
enum JobOutcome {
    Done,
    /// The library folder is away. Its tracks are neither analyzed nor marked as failed.
    LibraryOffline,
    FfmpegMissing,
    Busy,
}

/// Why an error says nothing about the file itself, so that the track is not marked as failed.
fn unrelated_to_file(err: &AnalysisError) -> Option<JobOutcome> {
    match err {
        AnalysisError::FfmpegNotFound => Some(JobOutcome::FfmpegMissing),
        AnalysisError::Busy => Some(JobOutcome::Busy),
        AnalysisError::Timeout(_) | AnalysisError::Failed(_) => None,
    }
}

/// Runs what a track needs and stores the results, or when it failed.
fn run_job(db: &Database, job: &AnalysisJob, now: i64) -> rusqlite::Result<JobOutcome> {
    let timeout = timeout_for(job.duration_ms);
    // A result only counts for the file it was measured from.
    let store = |set: &str, values: &[&dyn ToSql]| {
        let mut all: Vec<&dyn ToSql> = values.to_vec();
        all.extend([&job.track_id as &dyn ToSql, &job.file_size, &job.mtime]);
        db.with_conn(|c| {
            c.execute(
                &format!("UPDATE tracks SET {set} WHERE id = ? AND file_size = ? AND mtime = ?"),
                all.as_slice(),
            )
        })
    };
    let failure = |err: AnalysisError, what: &str| {
        if let Some(outcome) = unrelated_to_file(&err) {
            return Some(outcome);
        }
        if !library_available(db, &job.library_id, &job.root) {
            return Some(JobOutcome::LibraryOffline);
        }
        tracing::debug!("{what} analysis of '{}' failed: {err}", job.path.display());
        None
    };

    if job.need_loudness {
        match measure_loudness_with_timeout(&job.path, timeout) {
            Ok((lufs, peak, gain)) => {
                store(
                    "lufs = ?, true_peak_db = ?, replay_gain_db = ?, loudness_failed_at = NULL",
                    &[&lufs, &peak, &gain],
                )?;
            }
            Err(err) => {
                if let Some(outcome) = failure(err, "Loudness") {
                    return Ok(outcome);
                }
                store("loudness_failed_at = ?", &[&now])?;
            }
        }
    }
    if job.need_waveform {
        match compute_waveform_with_timeout(&job.path, timeout) {
            Ok(blob) => {
                store("waveform_blob = ?, waveform_failed_at = NULL", &[&blob])?;
            }
            Err(err) => {
                if let Some(outcome) = failure(err, "Waveform") {
                    return Ok(outcome);
                }
                store("waveform_failed_at = ?", &[&now])?;
            }
        }
    }
    Ok(JobOutcome::Done)
}

/// Older versions stored made-up values for tracks they could not analyze: a gain of zero without
/// a loudness, and flat waveforms. No real measurement looks like that.
fn forget_placeholder_results(db: &Database) -> rusqlite::Result<usize> {
    db.with_tx(|tx| {
        let loudness = tx.execute(
            "UPDATE tracks SET replay_gain_db = NULL WHERE replay_gain_db = 0 AND lufs IS NULL",
            [],
        )?;
        let waveforms = tx.execute(
            "UPDATE tracks SET waveform_blob = NULL WHERE waveform_blob IN (?1, ?2)",
            params![[32u8; WAVEFORM_BUCKETS], [64u8; WAVEFORM_BUCKETS]],
        )?;
        Ok(loudness + waveforms)
    })
}

/// Spawns a background worker that gradually measures EBU R128 loudness and waveforms
/// for newly indexed tracks without blocking HTTP requests.
pub fn spawn_analysis_worker(db: Database) {
    std::thread::Builder::new()
        .name("onritsu-analysis".into())
        .spawn(move || {
            match forget_placeholder_results(&db) {
                Ok(0) => {}
                Ok(n) => tracing::info!("Discarded {n} placeholder results, analyzing those tracks again"),
                Err(err) => tracing::warn!("Could not clear placeholder results: {err}"),
            }
            let mut warned_missing_ffmpeg = false;
            let mut offline: HashSet<String> = HashSet::new();
            let mut offline_since = Instant::now();
            loop {
                if offline_since.elapsed() >= OFFLINE_RECHECK {
                    offline.clear();
                }
                let now = now_unix();
                let outcome = next_job(&db, now, &offline)
                    .and_then(|job| job.map(|j| Ok((run_job(&db, &j, now)?, j))).transpose());
                match outcome {
                    Ok(Some((JobOutcome::Done, _))) => warned_missing_ffmpeg = false,
                    Ok(Some((JobOutcome::Busy, _))) => {} // It has waited for a slot already.
                    Ok(Some((JobOutcome::LibraryOffline, job))) => {
                        if offline.is_empty() {
                            offline_since = Instant::now();
                        }
                        offline.insert(job.library_id);
                    }
                    Ok(Some((JobOutcome::FfmpegMissing, _))) => {
                        if !warned_missing_ffmpeg {
                            tracing::warn!(
                                "ffmpeg not found in PATH; deferring loudness/waveform analysis"
                            );
                            warned_missing_ffmpeg = true;
                        }
                        std::thread::sleep(Duration::from_secs(60));
                    }
                    Ok(None) => std::thread::sleep(Duration::from_secs(6)),
                    Err(err) => {
                        tracing::warn!("Track analysis failed: {err}");
                        std::thread::sleep(Duration::from_secs(60));
                    }
                }
            }
        })
        .ok();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::library::{create_library, scan_library};
    use crate::tests::test_state;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use tempfile::tempdir;

    fn fixture(name: &str) -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../core/tests/fixtures").join(name)
    }

    #[test]
    fn failed_analysis_is_retried_and_never_stored_as_a_result() {
        let (_data, state) = test_state();
        let root = tempdir().unwrap();
        std::fs::copy(fixture("tagged.flac"), root.path().join("song.flac")).unwrap();
        let lib = create_library(&state.db, "Music", root.path(), None, true).unwrap().id;
        scan_library(&state.db, &state.config.cache_dir(), &lib).unwrap();
        let results = || -> (Option<f64>, Option<Vec<u8>>, Option<i64>, Option<i64>) {
            state
                .db
                .with_conn(|c| {
                    c.query_row(
                        "SELECT replay_gain_db, waveform_blob, loudness_failed_at, waveform_failed_at
                         FROM tracks",
                        [],
                        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                    )
                })
                .unwrap()
        };
        let next = |now| next_job(&state.db, now, &HashSet::new()).unwrap();
        let day = 1_800_000_000;

        // Unreadable content behind an unchanged row.
        let intact = std::fs::read(root.path().join("song.flac")).unwrap();
        std::fs::write(root.path().join("song.flac"), b"broken").unwrap();
        let job = next(day).unwrap();
        assert!(job.need_loudness && job.need_waveform);
        assert_eq!(run_job(&state.db, &job, day).unwrap(), JobOutcome::Done);
        assert_eq!(results(), (None, None, Some(day), Some(day)));
        assert!(next(day + 3600).is_none(), "retried at once");

        std::fs::write(root.path().join("song.flac"), intact).unwrap();
        let job = next(day + RETRY_FAILED_SECS).unwrap();
        assert_eq!(run_job(&state.db, &job, day).unwrap(), JobOutcome::Done);
        let (gain, wave, loudness_failed, waveform_failed) = results();
        assert!(gain.is_some());
        assert_eq!(wave.unwrap().len(), WAVEFORM_BUCKETS);
        assert_eq!((loudness_failed, waveform_failed), (None, None));
        assert!(next(day * 2).is_none());

        // A result measured from a file that was replaced meanwhile is dropped.
        state
            .db
            .with_conn(|c| c.execute("UPDATE tracks SET replay_gain_db = NULL, mtime = 1", []))
            .unwrap();
        run_job(&state.db, &AnalysisJob { need_loudness: true, ..job }, day).unwrap();
        assert_eq!(results().0, None);
    }

    #[test]
    fn offline_library_is_skipped_without_marking_tracks_as_failed() {
        let (_data, state) = test_state();
        let parent = tempdir().unwrap();
        let root = parent.path().join("music");
        std::fs::create_dir(&root).unwrap();
        std::fs::copy(fixture("tagged.flac"), root.join("song.flac")).unwrap();
        let lib = create_library(&state.db, "Music", &root, None, true).unwrap().id;
        scan_library(&state.db, &state.config.cache_dir(), &lib).unwrap();
        std::fs::rename(&root, parent.path().join("away")).unwrap();

        let next = |offline: &HashSet<String>| next_job(&state.db, 1_800_000_000, offline).unwrap();
        let job = next(&HashSet::new()).unwrap();
        assert_eq!(run_job(&state.db, &job, 5).unwrap(), JobOutcome::LibraryOffline);
        assert!(next(&HashSet::from([lib])).is_none());
        assert!(next(&HashSet::new()).is_some());

        state
            .db
            .with_conn(|c| c.execute("UPDATE tracks SET missing_since = 1", []))
            .unwrap();
        assert!(next(&HashSet::new()).is_none());
    }

    #[test]
    fn placeholder_results_of_older_versions_are_forgotten() {
        let (_data, state) = test_state();
        let blob = |v: u8| vec![v; WAVEFORM_BUCKETS];
        state
            .db
            .with_conn(|c| {
                c.execute("INSERT INTO libraries VALUES ('l', 'Music', '/music', NULL, 1, 0)", [])?;
                for (id, lufs, gain, wave) in [
                    ("fake", None, 0.0, blob(64)),
                    ("silent", Some(-70.0), 0.0, blob(26)),
                    ("real", Some(-9.0), -5.0, blob(200)),
                ] {
                    c.execute(
                        "INSERT INTO tracks (id, library_id, rel_path, file_size, mtime, format,
                                             duration_ms, title, artist, lufs, replay_gain_db,
                                             waveform_blob, created_at, updated_at)
                         VALUES (?1, 'l', ?1, 1, 1, 'mp3', 1, 'T', 'A', ?2, ?3, ?4, 0, 0)",
                        params![id, lufs, gain, wave],
                    )?;
                }
                Ok(())
            })
            .unwrap();
        assert_eq!(forget_placeholder_results(&state.db).unwrap(), 2);
        assert_eq!(forget_placeholder_results(&state.db).unwrap(), 0);
        let job = next_job(&state.db, 1_800_000_000, &HashSet::new()).unwrap().unwrap();
        assert_eq!(job.track_id, "fake");
    }

    #[test]
    fn silence_is_a_result_and_files_without_audio_are_not() {
        let dir = tempdir().unwrap();
        let silent = dir.path().join("silent.wav");
        std::fs::write(&silent, crate::tests::minimal_wav_bytes()).unwrap();
        let (lufs, peak, gain) = measure_loudness_ffmpeg(&silent).unwrap();
        assert!(lufs <= -70.0 && peak <= -100.0);
        assert_eq!(gain, 0.0);
        assert_eq!(compute_waveform_ffmpeg(&silent).unwrap().len(), WAVEFORM_BUCKETS);

        let text = dir.path().join("text.wav");
        std::fs::write(&text, b"not audio").unwrap();
        assert!(measure_loudness_ffmpeg(&text).is_err());
        assert!(compute_waveform_ffmpeg(&text).is_err());
    }

    #[test]
    fn jobs_are_limited_and_time_out() {
        let running = AtomicUsize::new(0);
        let most = AtomicUsize::new(0);
        std::thread::scope(|s| {
            for _ in 0..8 {
                s.spawn(|| {
                    let _slot = JobSlot::acquire(Duration::from_secs(60)).unwrap();
                    most.fetch_max(running.fetch_add(1, Ordering::SeqCst) + 1, Ordering::SeqCst);
                    std::thread::sleep(Duration::from_millis(20));
                    running.fetch_sub(1, Ordering::SeqCst);
                });
            }
        });
        assert!(most.load(Ordering::SeqCst) <= MAX_PARALLEL_JOBS);

        assert_eq!(timeout_for(3 * 60_000), FFMPEG_TIMEOUT);
        assert_eq!(timeout_for(10 * 3_600_000), Duration::from_secs(3600));
        assert!(matches!(
            compute_waveform_with_timeout(&fixture("tagged.flac"), Duration::ZERO),
            Err(AnalysisError::Timeout(_))
        ));
        assert_eq!(unrelated_to_file(&AnalysisError::Busy), Some(JobOutcome::Busy));
        assert_eq!(unrelated_to_file(&AnalysisError::Failed("x".into())), None);
    }

    #[test]
    fn every_accepted_container_can_be_measured() {
        for entry in std::fs::read_dir(fixture("")).unwrap() {
            let path = entry.unwrap().path();
            assert!(measure_loudness_ffmpeg(&path).is_ok(), "{}", path.display());
            assert!(compute_waveform_ffmpeg(&path).is_ok(), "{}", path.display());
        }
    }

    /// `ffmpeg_input` keeps ffmpeg from opening files that an uploaded one names.
    #[test]
    fn no_call_names_its_input_itself() {
        let mut dirs = vec![Path::new(env!("CARGO_MANIFEST_DIR")).join("src")];
        while let Some(dir) = dirs.pop() {
            for entry in std::fs::read_dir(dir).unwrap() {
                let path = entry.unwrap().path();
                if path.is_dir() {
                    dirs.push(path);
                    continue;
                }
                let source = std::fs::read_to_string(&path).unwrap();
                let code = source.split("#[cfg(test)]").next().unwrap();
                assert!(!code.contains("\"-i\""), "{}", path.display());
            }
        }
    }

    #[test]
    fn parses_ebur128_summary_output() {
        let sample = r#"
[Parsed_ebur128_0 @ 0x1] Summary:

  Integrated loudness:
    I:         -10.4 LUFS
    Threshold: -20.5 LUFS

  Loudness range:
    LRA:         6.2 LU

  True peak:
    Peak:       -0.3 dBFS
"#;
        let parsed = parse_ebur128_summary(sample).unwrap();
        assert!((parsed.0 - (-10.4)).abs() < 1e-6);
        assert!((parsed.1 - (-0.3)).abs() < 1e-6);
    }

    #[test]
    fn computes_120_waveform_buckets_from_pcm() {
        let mut pcm = Vec::with_capacity(2400 * 2);
        for i in 0..2400 {
            let amp: i16 = if i < 1200 { 2000 } else { 20000 };
            pcm.extend_from_slice(&amp.to_le_bytes());
        }
        let peaks = compute_waveform_from_pcm_s16le(&pcm);
        assert_eq!(peaks.len(), WAVEFORM_BUCKETS);
        assert!(peaks[100] > peaks[10]);
    }

    #[test]
    fn streaming_waveform_accumulator_compacts_long_streams_with_odd_chunks() {
        let mut acc = StreamingWaveformAccumulator::new();
        // Feed > 4800 * 64 = 307,200 samples (~38s at 8kHz) in odd-sized byte chunks to trigger compaction
        let quiet = 1500i16.to_le_bytes();
        let loud = 22000i16.to_le_bytes();
        let mut buf = Vec::with_capacity(400_000 * 2);
        for i in 0..400_000 {
            buf.extend_from_slice(if i < 200_000 { &quiet } else { &loud });
        }
        for chunk in buf.chunks(1023) {
            acc.push_bytes(chunk);
        }
        let peaks = acc.finish();
        assert_eq!(peaks.len(), WAVEFORM_BUCKETS);
        assert!(peaks[100] > peaks[15]);
    }
}
