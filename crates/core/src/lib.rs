pub mod audio;
pub mod metadata;
pub mod scanner;

pub use audio::{AudioFormat, LoudnessResult, compute_even_volume_gain};
pub use metadata::{CoverArt, TagUpdate, TrackMetadata, read_track_metadata, write_track_tags};
pub use scanner::{ScannedFile, scan_audio_files};
