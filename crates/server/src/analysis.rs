use crate::db::Database;
use onritsu_core::compute_even_volume_gain;
use rusqlite::params;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

pub const WAVEFORM_BUCKETS: usize = 120;
const FFMPEG_TIMEOUT: Duration = Duration::from_secs(90);
const MAX_STDERR_BYTES: usize = 256 * 1024;
const MAX_MICRO_WINDOWS: usize = 4800;

#[derive(Debug)]
pub enum AnalysisError {
    FfmpegNotFound,
    Timeout,
    Failed(String),
}

impl std::fmt::Display for AnalysisError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AnalysisError::FfmpegNotFound => write!(f, "ffmpeg executable not found in PATH"),
            AnalysisError::Timeout => write!(f, "ffmpeg timed out after {}s", FFMPEG_TIMEOUT.as_secs()),
            AnalysisError::Failed(msg) => write!(f, "{msg}"),
        }
    }
}

impl std::error::Error for AnalysisError {}

fn wait_with_timeout(child: &mut Child, timeout: Duration) -> Result<std::process::ExitStatus, AnalysisError> {
    let start = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return Ok(status),
            Ok(None) => {
                if start.elapsed() >= timeout {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(AnalysisError::Timeout);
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
    let mut child = Command::new("ffmpeg")
        .args(["-hide_banner", "-nostats", "-i"])
        .arg(path)
        .args(["-map", "0:a", "-af", "ebur128=peak=true", "-f", "null", "-"])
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

    let wait_res = wait_with_timeout(&mut child, FFMPEG_TIMEOUT);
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
    let gain = compute_even_volume_gain(lufs, true_peak);
    Ok((lufs, true_peak, gain))
}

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
    let mut child = Command::new("ffmpeg")
        .args(["-v", "error", "-i"])
        .arg(path)
        .args(["-map", "0:a", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"])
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
        acc.finish()
    });

    let stderr_handle = std::thread::spawn(move || {
        stderr_pipe
            .map(|pipe| read_tail_limited(pipe, 16 * 1024))
            .unwrap_or_default()
    });

    let wait_res = wait_with_timeout(&mut child, FFMPEG_TIMEOUT);
    let peaks = stdout_handle
        .join()
        .unwrap_or_else(|_| vec![32u8; WAVEFORM_BUCKETS]);
    let _ = stderr_handle.join();
    let status = wait_res?;

    if !status.success() {
        return Err(AnalysisError::Failed(format!(
            "ffmpeg waveform decode exited with status {status}"
        )));
    }

    Ok(peaks)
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

/// Spawns a background worker that gradually measures EBU R128 loudness and waveforms
/// for newly indexed tracks without blocking HTTP requests.
pub fn spawn_analysis_worker(db: Database) {
    std::thread::Builder::new()
        .name("onritsu-analysis".into())
        .spawn(move || {
            let mut warned_missing_ffmpeg = false;
            loop {
                let next: Option<(String, String, String, bool, bool)> = db
                    .with_conn(|c| {
                        let mut stmt = c.prepare(
                            "SELECT t.id, l.root_path, t.rel_path,
                                    t.replay_gain_db IS NULL,
                                    t.waveform_blob IS NULL
                             FROM tracks t
                             JOIN libraries l ON l.id = t.library_id
                             WHERE t.replay_gain_db IS NULL OR t.waveform_blob IS NULL
                             ORDER BY t.created_at DESC
                             LIMIT 1",
                        )?;
                        let mut rows = stmt.query([])?;
                        if let Some(r) = rows.next()? {
                            Ok(Some((
                                r.get(0)?,
                                r.get(1)?,
                                r.get(2)?,
                                r.get(3)?,
                                r.get(4)?,
                            )))
                        } else {
                            Ok(None)
                        }
                    })
                    .unwrap_or(None);

                let Some((track_id, root, rel, need_loudness, need_wave)) = next else {
                    std::thread::sleep(Duration::from_secs(6));
                    continue;
                };

                let abs_path = PathBuf::from(root).join(rel);
                if !abs_path.is_file() {
                    // Mark fallbacks so one missing file does not block analysis of every other track.
                    let fallback = vec![64u8; WAVEFORM_BUCKETS];
                    let _ = db.with_conn(|c| {
                        c.execute(
                            "UPDATE tracks SET replay_gain_db = COALESCE(replay_gain_db, 0.0), waveform_blob = COALESCE(waveform_blob, ?1) WHERE id = ?2",
                            params![fallback, track_id],
                        )
                    });
                    continue;
                }

                if need_loudness {
                    match measure_loudness_ffmpeg(&abs_path) {
                        Ok((lufs, peak, gain)) => {
                            warned_missing_ffmpeg = false;
                            let _ = db.with_conn(|c| {
                                c.execute(
                                    "UPDATE tracks SET lufs = ?1, true_peak_db = ?2, replay_gain_db = ?3 WHERE id = ?4",
                                    params![lufs, peak, gain, track_id],
                                )
                            });
                        }
                        Err(AnalysisError::FfmpegNotFound) => {
                            if !warned_missing_ffmpeg {
                                tracing::warn!(
                                    "ffmpeg not found in PATH; deferring loudness/waveform analysis"
                                );
                                warned_missing_ffmpeg = true;
                            }
                            std::thread::sleep(Duration::from_secs(60));
                            continue;
                        }
                        Err(err) => {
                            tracing::debug!("Loudness analysis skipped for {track_id}: {err}");
                            // Mark 0.0 so we don't infinite-loop on an unreadable or corrupt file.
                            let _ = db.with_conn(|c| {
                                c.execute(
                                    "UPDATE tracks SET replay_gain_db = 0.0 WHERE id = ?1 AND replay_gain_db IS NULL",
                                    params![track_id],
                                )
                            });
                        }
                    }
                }

                if need_wave {
                    match compute_waveform_ffmpeg(&abs_path) {
                        Ok(blob) => {
                            warned_missing_ffmpeg = false;
                            let _ = db.with_conn(|c| {
                                c.execute(
                                    "UPDATE tracks SET waveform_blob = ?1 WHERE id = ?2",
                                    params![blob, track_id],
                                )
                            });
                        }
                        Err(AnalysisError::FfmpegNotFound) => {
                            if !warned_missing_ffmpeg {
                                tracing::warn!(
                                    "ffmpeg not found in PATH; deferring loudness/waveform analysis"
                                );
                                warned_missing_ffmpeg = true;
                            }
                            std::thread::sleep(Duration::from_secs(60));
                            continue;
                        }
                        Err(err) => {
                            tracing::debug!("Waveform analysis skipped for {track_id}: {err}");
                            let fallback = vec![64u8; WAVEFORM_BUCKETS];
                            let _ = db.with_conn(|c| {
                                c.execute(
                                    "UPDATE tracks SET waveform_blob = ?1 WHERE id = ?2 AND waveform_blob IS NULL",
                                    params![fallback, track_id],
                                )
                            });
                        }
                    }
                }
            }
        })
        .ok();
}

#[cfg(test)]
mod tests {
    use super::*;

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
