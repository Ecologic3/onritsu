pub mod audio;
mod ffprobe;
pub mod metadata;
mod mp4;
pub mod scanner;

pub use audio::{AudioFormat, LoudnessResult, compute_even_volume_gain};
pub use metadata::{
    CoverArt, MetadataError, TagField, TagUpdate, TrackMetadata, UNKNOWN_ARTIST,
    read_track_metadata, write_track_tags,
};
pub use scanner::{ScanResult, ScannedFile, is_ignored_path, root_is_empty, scan_audio_files};
