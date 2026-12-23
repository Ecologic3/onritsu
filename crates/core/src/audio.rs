use serde::{Deserialize, Serialize};
use std::path::Path;

/// Supported audio container/codec extensions recognized by Onritsu.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum AudioFormat {
    Opus,
    Flac,
    Mp3,
    M4a,
    Aac,
    Ogg,
    Wav,
    Webm,
}

impl AudioFormat {
    pub fn from_path(path: &Path) -> Option<Self> {
        let ext = path.extension()?.to_str()?.to_ascii_lowercase();
        match ext.as_str() {
            "opus" => Some(Self::Opus),
            "flac" => Some(Self::Flac),
            "mp3" => Some(Self::Mp3),
            "m4a" | "mp4" => Some(Self::M4a),
            "aac" => Some(Self::Aac),
            "ogg" | "oga" => Some(Self::Ogg),
            "wav" => Some(Self::Wav),
            "webm" | "weba" => Some(Self::Webm),
            _ => None,
        }
    }

    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Opus => "opus",
            Self::Flac => "flac",
            Self::Mp3 => "mp3",
            Self::M4a => "m4a",
            Self::Aac => "aac",
            Self::Ogg => "ogg",
            Self::Wav => "wav",
            Self::Webm => "webm",
        }
    }

    pub fn mime_type(&self) -> &'static str {
        match self {
            Self::Opus | Self::Ogg => "audio/ogg",
            Self::Flac => "audio/flac",
            Self::Mp3 => "audio/mpeg",
            Self::M4a => "audio/mp4",
            Self::Aac => "audio/aac",
            Self::Wav => "audio/wav",
            Self::Webm => "audio/webm",
        }
    }
}

/// Measured EBU R128 loudness and resulting safe gain adjustment.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct LoudnessResult {
    pub integrated_lufs: f64,
    pub true_peak_db: f64,
    pub gain_db: f64,
}

/// Target integrated loudness in LUFS for "even volume".
pub const TARGET_LUFS: f64 = -14.0;
/// Maximum true peak headroom after applying gain.
pub const MAX_TRUE_PEAK_DB: f64 = -1.0;
/// Maximum upward gain boost in dB to prevent amplifying quiet noise floors.
pub const MAX_BOOST_DB: f64 = 10.0;

/// Computes the gain (in dB) to normalize a track toward [`TARGET_LUFS`]
/// while clamping upward boosts to [`MAX_BOOST_DB`] and preserving [`MAX_TRUE_PEAK_DB`] headroom.
pub fn compute_even_volume_gain(integrated_lufs: f64, true_peak_db: f64) -> f64 {
    let raw_gain = TARGET_LUFS - integrated_lufs;
    let peak_cap = MAX_TRUE_PEAK_DB - true_peak_db;
    let clamped = raw_gain.min(peak_cap).min(MAX_BOOST_DB);
    // Round to 2 decimal places for compact JSON & stability.
    (clamped * 100.0).round() / 100.0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognizes_supported_extensions() {
        assert_eq!(AudioFormat::from_path(Path::new("song.OPUS")), Some(AudioFormat::Opus));
        assert_eq!(AudioFormat::from_path(Path::new("album/01.flac")), Some(AudioFormat::Flac));
        assert_eq!(AudioFormat::from_path(Path::new("cover.jpg")), None);
        assert_eq!(AudioFormat::from_path(Path::new("raw.aac")).unwrap().mime_type(), "audio/aac");
        assert_eq!(AudioFormat::from_path(Path::new("song.m4a")).unwrap().mime_type(), "audio/mp4");
    }

    #[test]
    fn computes_loudness_gain_with_headroom_and_boost_caps() {
        // Loud mastered track (-8 LUFS, -0.5 dBTP) -> cut by 6 dB
        assert_eq!(compute_even_volume_gain(-8.0, -0.5), -6.0);
        // Quiet track with high peak (-20 LUFS, -3 dBTP) -> peak headroom limits to +2 dB
        assert_eq!(compute_even_volume_gain(-20.0, -3.0), 2.0);
        // Very quiet track (-35 LUFS, -20 dBTP) -> capped at +10 dB boost
        assert_eq!(compute_even_volume_gain(-35.0, -20.0), 10.0);
    }
}
