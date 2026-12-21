use crate::audio::AudioFormat;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;
use walkdir::WalkDir;

#[derive(Debug, Clone)]
pub struct ScannedFile {
    pub abs_path: PathBuf,
    pub rel_path: String,
    pub format: AudioFormat,
    pub file_size: u64,
    pub mtime: i64,
}

/// Recursively walks `root` and collects all supported audio files with normalized relative paths.
pub fn scan_audio_files(root: &Path) -> Vec<ScannedFile> {
    let mut results = Vec::new();
    for entry in WalkDir::new(root).follow_links(true).into_iter().flatten() {
        if !entry.file_type().is_file() {
            continue;
        }
        let path = entry.path();
        // Skip hidden dotfiles / temp artifacts
        if path
            .file_name()
            .and_then(|n| n.to_str())
            .is_some_and(|n| n.starts_with('.'))
        {
            continue;
        }
        let Some(format) = AudioFormat::from_path(path) else {
            continue;
        };
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        let Ok(rel) = path.strip_prefix(root) else {
            continue;
        };
        let rel_path = rel.to_string_lossy().replace('\\', "/");
        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);

        results.push(ScannedFile {
            abs_path: path.to_path_buf(),
            rel_path,
            format,
            file_size: meta.len(),
            mtime,
        });
    }
    results.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    results
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use tempfile::tempdir;

    #[test]
    fn scans_audio_files_and_skips_hidden_or_non_audio() {
        let dir = tempdir().unwrap();
        fs::create_dir_all(dir.path().join("Artist/Album")).unwrap();
        fs::write(dir.path().join("Artist/Album/01.opus"), b"fake").unwrap();
        fs::write(dir.path().join("Artist/Album/cover.png"), b"img").unwrap();
        fs::write(dir.path().join("Artist/Album/.hidden.opus"), b"skip").unwrap();

        let files = scan_audio_files(dir.path());
        assert_eq!(files.len(), 1);
        assert_eq!(files[0].rel_path, "Artist/Album/01.opus");
        assert_eq!(files[0].format, AudioFormat::Opus);
    }
}
