use crate::db::Database;
use onritsu_core::compute_even_volume_gain;
use rusqlite::params;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

pub const WAVEFORM_BUCKETS: usize = 120;

/// Measures EBU R128 integrated loudness (LUFS) and true peak (dBFS) using external `ffmpeg`.
pub fn measure_loudness_ffmpeg(path: &Path) -> anyhow::Result<(f64, f64, f64)> {
    let output = Command::new("ffmpeg")
        .args([
            "-hide_banner",
            "-nostats",
            "-i",
        ])
        .arg(path)
        .args([
            "-map",
            "0:a",
            "-af",
            "ebur128=peak=true",
            "-f",
            "null",
            "-",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .output()?;

    let stderr = String::from_utf8_lossy(&output.stderr);
    let (lufs, true_peak) = parse_ebur128_summary(&stderr)
        .ok_or_else(|| anyhow::anyhow!("could not parse ffmpeg ebur128 output"))?;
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

/// Computes 120 stretched RMS waveform peaks (0..255) via external `ffmpeg` mono PCM decode.
pub fn compute_waveform_ffmpeg(path: &Path) -> anyhow::Result<Vec<u8>> {
    let output = Command::new("ffmpeg")
        .args(["-v", "error", "-i"])
        .arg(path)
        .args(["-map", "0:a", "-ac", "1", "-ar", "8000", "-f", "s16le", "-"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .output()?;

    if !output.status.success() {
        anyhow::bail!("ffmpeg waveform decode failed");
    }

    Ok(compute_waveform_from_pcm_s16le(&output.stdout))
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
        let end = ((b + 1) * total_samples / WAVEFORM_BUCKETS).max(start + 1).min(total_samples);
        let mut sum_sq = 0.0f64;
        let count = (end - start).max(1) as f64;
        for s in start..end {
            let idx = s * 2;
            let sample = i16::from_le_bytes([pcm[idx], pcm[idx + 1]]) as f64 / 32768.0;
            sum_sq += sample * sample;
        }
        raw.push((sum_sq / count).sqrt());
    }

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

pub fn blob_to_peaks(blob: &[u8]) -> Vec<f32> {
    blob.iter().map(|&b| (b as f32) / 255.0).collect()
}

/// Spawns a background worker that gradually measures EBU R128 loudness and waveforms
/// for newly indexed tracks without blocking HTTP requests.
pub fn spawn_analysis_worker(db: Database) {
    std::thread::Builder::new()
        .name("onritsu-analysis".into())
        .spawn(move || {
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
                            let _ = db.with_conn(|c| {
                                c.execute(
                                    "UPDATE tracks SET lufs = ?1, true_peak_db = ?2, replay_gain_db = ?3 WHERE id = ?4",
                                    params![lufs, peak, gain, track_id],
                                )
                            });
                        }
                        Err(err) => {
                            tracing::debug!("Loudness analysis skipped for {track_id}: {err}");
                            // Mark 0.0 so we don't infinite-loop on an unreadable file.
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
                            let _ = db.with_conn(|c| {
                                c.execute(
                                    "UPDATE tracks SET waveform_blob = ?1 WHERE id = ?2",
                                    params![blob, track_id],
                                )
                            });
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
}
