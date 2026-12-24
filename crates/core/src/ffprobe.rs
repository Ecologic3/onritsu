use crate::metadata::MetadataError;
use serde::Deserialize;
use std::collections::HashMap;
use std::ffi::OsStr;
use std::io::Read;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

const FFPROBE_TIMEOUT: Duration = Duration::from_secs(20);
const MAX_OUTPUT_BYTES: u64 = 1024 * 1024;
/// Demuxers of everything a scan accepts. The tag library goes by content when the extension is
/// wrong, so an AIFF named `.wav` counts too.
const INPUT_FORMATS: &str = "matroska,webm,ogg,mp3,flac,wav,aac,mov,aiff,ape,mpc,mpc8,wv";

/// The arguments that open `path` in `ffmpeg` and `ffprobe`. Every call must use them: both go by
/// content, and a DASH manifest or a playlist named `.webm` would open any other file it lists.
pub fn ffmpeg_input(path: &Path) -> [&OsStr; 6] {
    [
        OsStr::new("-format_whitelist"),
        OsStr::new(INPUT_FORMATS),
        OsStr::new("-protocol_whitelist"),
        OsStr::new("file"),
        OsStr::new("-i"),
        path.as_os_str(),
    ]
}

/// What `ffprobe` reports about containers the tag library cannot read (WebM, FLAC in Ogg).
#[derive(Debug)]
pub struct ProbedMedia {
    pub has_audio: bool,
    pub has_video: bool,
    pub duration_ms: u64,
    pub bitrate_kbps: Option<u32>,
    pub sample_rate: Option<u32>,
    pub channels: Option<u8>,
    tags: HashMap<String, String>,
}

impl ProbedMedia {
    pub fn tag(&self, keys: &[&str]) -> Option<String> {
        keys.iter()
            .find_map(|k| self.tags.get(*k))
            .map(|v| v.trim().to_string())
            .filter(|v| !v.is_empty())
    }
}

#[derive(Deserialize)]
struct ProbeOutput {
    #[serde(default)]
    streams: Vec<ProbeStream>,
    #[serde(default)]
    format: ProbeFormat,
}

#[derive(Deserialize)]
struct ProbeStream {
    codec_type: Option<String>,
    sample_rate: Option<String>,
    channels: Option<u8>,
    #[serde(default)]
    disposition: HashMap<String, i64>,
    #[serde(default)]
    tags: HashMap<String, String>,
}

#[derive(Default, Deserialize)]
struct ProbeFormat {
    duration: Option<String>,
    bit_rate: Option<String>,
    #[serde(default)]
    tags: HashMap<String, String>,
}

fn run_ffprobe(path: &Path) -> std::io::Result<Vec<u8>> {
    let mut child = Command::new("ffprobe")
        .args(["-v", "error", "-of", "json", "-show_entries"])
        .arg("format=duration,bit_rate:format_tags:stream=codec_type,sample_rate,channels:stream_tags:stream_disposition=attached_pic")
        .args(ffmpeg_input(path))
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;

    let stdout_pipe = child.stdout.take();
    let reader = std::thread::spawn(move || {
        let mut out = Vec::new();
        if let Some(pipe) = stdout_pipe {
            let _ = pipe.take(MAX_OUTPUT_BYTES).read_to_end(&mut out);
        }
        out
    });

    let start = Instant::now();
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break Ok(status),
            Ok(None) if start.elapsed() < FFPROBE_TIMEOUT => {
                std::thread::sleep(Duration::from_millis(10));
            }
            other => {
                let _ = child.kill();
                let _ = child.wait();
                break Err(match other {
                    Err(err) => err,
                    Ok(_) => std::io::ErrorKind::TimedOut.into(),
                });
            }
        }
    };
    let out = reader.join().unwrap_or_default();
    if status?.success() {
        Ok(out)
    } else {
        Err(std::io::ErrorKind::InvalidData.into())
    }
}

/// Reads stream properties and tags through the external `ffprobe` executable.
pub fn probe_media(path: &Path) -> Result<ProbedMedia, MetadataError> {
    let raw = run_ffprobe(path).map_err(|e| MetadataError::Ffprobe(e.to_string()))?;
    let parsed: ProbeOutput =
        serde_json::from_slice(&raw).map_err(|e| MetadataError::Ffprobe(e.to_string()))?;

    let audio = parsed
        .streams
        .iter()
        .find(|s| s.codec_type.as_deref() == Some("audio"));
    let has_video = parsed.streams.iter().any(|s| {
        s.codec_type.as_deref() == Some("video") && s.disposition.get("attached_pic") != Some(&1)
    });

    // Container tags win over stream tags; writers disagree on the case of the keys.
    let mut tags = HashMap::new();
    for source in audio.map(|s| &s.tags).into_iter().chain([&parsed.format.tags]) {
        for (key, value) in source {
            tags.insert(key.to_ascii_lowercase(), value.clone());
        }
    }

    Ok(ProbedMedia {
        has_audio: audio.is_some(),
        has_video,
        duration_ms: parsed
            .format
            .duration
            .and_then(|d| d.parse::<f64>().ok())
            .map(|secs| (secs * 1000.0).round() as u64)
            .unwrap_or(0),
        bitrate_kbps: parsed
            .format
            .bit_rate
            .and_then(|b| b.parse::<u32>().ok())
            .map(|b| b / 1000),
        sample_rate: audio
            .and_then(|s| s.sample_rate.as_ref())
            .and_then(|r| r.parse().ok()),
        channels: audio.and_then(|s| s.channels),
        tags,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn fixtures() -> std::path::PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures")
    }

    #[test]
    fn every_accepted_container_can_be_opened() {
        for entry in fs::read_dir(fixtures()).unwrap() {
            let path = entry.unwrap().path();
            let probed = probe_media(&path);
            assert!(probed.is_ok_and(|p| p.has_audio), "{}", path.display());
        }
    }

    #[test]
    fn lists_of_other_files_are_not_opened() {
        let dir = tempfile::tempdir().unwrap();
        let song = fixtures().join("fragmented.m4a");
        let song = song.display();
        let dash = format!(
            r#"<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011"
     type="static" mediaPresentationDuration="PT1S" minBufferTime="PT1S"><Period>
<AdaptationSet mimeType="audio/mp4" contentType="audio"><Representation id="1" bandwidth="64000"
     codecs="mp4a.40.2"><BaseURL>{song}</BaseURL></Representation></AdaptationSet></Period></MPD>"#
        );
        let hls = format!(
            "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:1,\n{song}\n#EXT-X-ENDLIST\n"
        );
        let concat = format!("ffconcat version 1.0\nfile '{song}'\n");
        for content in [dash, hls, concat] {
            for name in ["list.webm", "list.ogg", "list.wav", "list.mp4"] {
                let path = dir.path().join(name);
                fs::write(&path, &content).unwrap();
                assert!(probe_media(&path).is_err(), "{name}: {content}");
                assert!(crate::read_track_metadata(&path).is_err(), "{name}: {content}");
            }
        }
    }
}
