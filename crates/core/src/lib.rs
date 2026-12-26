pub mod audio;
mod ffprobe;
mod integrity;
pub mod metadata;
mod mp4;
pub mod scanner;

pub use audio::{AudioFormat, LoudnessResult, compute_even_volume_gain};
pub use ffprobe::ffmpeg_input;
pub use metadata::{
    CoverArt, MetadataError, TagField, TagUpdate, TrackMetadata, UNKNOWN_ARTIST,
    is_valid_year, read_track_metadata, read_wav_tags, write_track_tags,
};
pub use scanner::{
    ScanResult, ScannedFile, is_ignored_path, real_path, relative_path, root_is_empty, scan_audio_files,
};
