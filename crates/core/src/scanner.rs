use crate::audio::AudioFormat;
use crate::mp4::has_video_track;
use std::fs;
use std::io;
use std::path::{MAIN_SEPARATOR, Path, PathBuf};
use std::time::UNIX_EPOCH;
use walkdir::WalkDir;

/// Bookkeeping folders of NAS systems and filesystems that have no leading dot.
const IGNORED_NAMES: &[&str] = &[
    "@eaDir",
    "#recycle",
    "$RECYCLE.BIN",
    "System Volume Information",
    "lost+found",
];

#[derive(Debug, Clone)]
pub struct ScannedFile {
    pub abs_path: PathBuf,
    pub rel_path: String,
    pub format: AudioFormat,
    pub file_size: u64,
    pub mtime: i64,
}

#[derive(Debug, Default)]
pub struct ScanResult {
    pub files: Vec<ScannedFile>,
    /// Relative paths that could not be read. Nothing is known about files at or below them;
    /// an empty string stands for the whole root.
    pub unreadable: Vec<String>,
    /// Copies that a tag edit works on. They stay behind when the program is killed.
    pub edit_copies: Vec<PathBuf>,
}

/// Start of the name of the copy that a tag edit works on.
pub(crate) const EDIT_COPY_PREFIX: &str = ".onritsu-";

/// Whether `name` is `.onritsu-<process>-<time>-<number>.<extension>`.
fn is_edit_copy(name: &str) -> bool {
    let Some((numbers, _)) = name.strip_prefix(EDIT_COPY_PREFIX).and_then(|rest| rest.split_once('.')) else {
        return false;
    };
    let is_number = |part: &str| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit());
    numbers.split('-').count() == 3 && numbers.split('-').all(is_number)
}

/// Hidden files, sync tool versions (`.stversions`) and trash folders (`.Trash-1000`, `@eaDir`).
/// Names such as `...And Justice for All` are ordinary albums.
fn is_ignored_name(name: &str) -> bool {
    (name.starts_with('.') && !name.starts_with(".."))
        || IGNORED_NAMES.iter().any(|n| name.eq_ignore_ascii_case(n))
}

/// Whether any component of a path relative to the library root is ignored by the scanner.
pub fn is_ignored_path(rel_path: &Path) -> bool {
    rel_path
        .components()
        .any(|c| is_ignored_name(&c.as_os_str().to_string_lossy()))
}

/// Whether `root` holds nothing but ignored entries. Fails when it cannot be listed.
pub fn root_is_empty(root: &Path) -> io::Result<bool> {
    for entry in fs::read_dir(root)? {
        if !is_ignored_name(&entry?.file_name().to_string_lossy()) {
            return Ok(false);
        }
    }
    Ok(true)
}

/// The path of a file inside a library, with `/` on every system.
pub fn relative_path(root: &Path, path: &Path) -> String {
    let rel = path.strip_prefix(root).unwrap_or(path).to_string_lossy();
    if MAIN_SEPARATOR == '/' {
        rel.into_owned()
    } else {
        rel.replace(MAIN_SEPARATOR, "/")
    }
}

/// The path without links. Windows gives it as `\\?\C:\Music`, which nobody would recognise.
pub fn real_path(path: &Path) -> std::io::Result<PathBuf> {
    let real = std::fs::canonicalize(path)?;
    let short = real.to_str().and_then(|p| p.strip_prefix(r"\\?\")).filter(|p| p.as_bytes().get(1) == Some(&b':'));
    Ok(short.map(PathBuf::from).unwrap_or(real))
}

/// Recursively walks `root` and collects all supported audio files with normalized relative paths.
/// Fails only when the root itself cannot be read; problems below it end up in `unreadable`.
pub fn scan_audio_files(root: &Path) -> io::Result<ScanResult> {
    fs::read_dir(root)?;
    let mut result = ScanResult::default();
    let mut edit_copies = Vec::new();
    let walker = WalkDir::new(root).follow_links(true).into_iter().filter_entry(|e| {
        let name = e.file_name().to_string_lossy();
        if e.depth() > 0 && e.file_type().is_file() && is_edit_copy(&name) {
            edit_copies.push(e.path().to_path_buf());
        }
        e.depth() == 0 || !is_ignored_name(&name)
    });

    for entry in walker {
        let entry = match entry {
            Ok(e) => e,
            Err(err) => {
                if err.loop_ancestor().is_none() {
                    let rel = err.path().map(|p| relative_path(root, p));
                    result.unreadable.push(rel.unwrap_or_default());
                }
                continue;
            }
        };
        if !entry.file_type().is_file() {
            continue;
        }
        let path = entry.path();
        let Some(format) = AudioFormat::from_path(path) else {
            continue;
        };
        let rel_path = relative_path(root, path);
        // The database stores paths as text, so a file with an invalid name could never be opened.
        let (Some(_), Ok(meta)) = (path.to_str(), entry.metadata()) else {
            result.unreadable.push(rel_path);
            continue;
        };
        // Videos are common under this name. Others are refused when their tags are read.
        if is_mp4(path) && has_video_track(path).unwrap_or(false) {
            continue;
        }
        let mtime = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);

        result.files.push(ScannedFile {
            abs_path: path.to_path_buf(),
            rel_path,
            format,
            file_size: meta.len(),
            mtime,
        });
    }
    result.edit_copies = edit_copies;
    result.files.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    Ok(result)
}

fn is_mp4(path: &Path) -> bool {
    path.extension().is_some_and(|e| e.eq_ignore_ascii_case("mp4"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn rel_paths(result: &ScanResult) -> Vec<&str> {
        result.files.iter().map(|f| f.rel_path.as_str()).collect()
    }

    #[test]
    fn scans_audio_files_and_skips_hidden_or_non_audio() {
        let dir = tempdir().unwrap();
        fs::create_dir_all(dir.path().join("Artist/Album")).unwrap();
        fs::write(dir.path().join("Artist/Album/01.opus"), b"fake").unwrap();
        fs::write(dir.path().join("Artist/Album/cover.png"), b"img").unwrap();
        fs::write(dir.path().join("Artist/Album/.hidden.opus"), b"skip").unwrap();

        let scan = scan_audio_files(dir.path()).unwrap();
        assert_eq!(rel_paths(&scan), ["Artist/Album/01.opus"]);
        assert_eq!(scan.files[0].format, AudioFormat::Opus);
        assert!(scan.unreadable.is_empty());
    }

    #[test]
    fn skips_trash_and_version_folders_but_keeps_albums_starting_with_dots() {
        let dir = tempdir().unwrap();
        for folder in [
            ".stversions",
            ".Trash-1000/files",
            "Album/@eaDir",
            "#recycle",
            "$RECYCLE.BIN",
            "...And Justice for All",
        ] {
            fs::create_dir_all(dir.path().join(folder)).unwrap();
            fs::write(dir.path().join(folder).join("song.mp3"), b"x").unwrap();
        }
        fs::write(dir.path().join("...Ready.mp3"), b"x").unwrap();

        let scan = scan_audio_files(dir.path()).unwrap();
        assert_eq!(rel_paths(&scan), ["...And Justice for All/song.mp3", "...Ready.mp3"]);
        assert!(is_ignored_path(Path::new("Album/.stversions/song.mp3")));
        assert!(!is_ignored_path(Path::new("...And Justice for All/song.mp3")));
    }

    #[test]
    fn reports_copies_left_by_tag_edits() {
        let dir = tempdir().unwrap();
        fs::create_dir_all(dir.path().join("Album")).unwrap();
        for name in [".onritsu-12-3456-0.mp3", ".onritsu-notes.mp3", ".onritsu-1-2.mp3", "song.mp3"] {
            fs::write(dir.path().join("Album").join(name), b"x").unwrap();
        }
        let scan = scan_audio_files(dir.path()).unwrap();
        assert_eq!(rel_paths(&scan), ["Album/song.mp3"]);
        assert_eq!(scan.edit_copies, [dir.path().join("Album/.onritsu-12-3456-0.mp3")]);
    }

    #[test]
    fn skips_mp4_files_with_video() {
        let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures");
        let names: Vec<_> = scan_audio_files(&fixtures)
            .unwrap()
            .files
            .into_iter()
            .map(|f| f.rel_path)
            .collect();
        assert!(names.contains(&"audio.mp4".to_string()));
        assert!(!names.contains(&"video.mp4".to_string()));
    }

    #[test]
    fn missing_root_is_an_error_and_empty_root_is_reported() {
        let dir = tempdir().unwrap();
        assert!(scan_audio_files(&dir.path().join("gone")).is_err());
        assert!(root_is_empty(&dir.path().join("gone")).is_err());
        assert!(root_is_empty(dir.path()).unwrap());
        fs::create_dir(dir.path().join("lost+found")).unwrap();
        assert!(root_is_empty(dir.path()).unwrap());
        fs::write(dir.path().join("notes.txt"), b"x").unwrap();
        assert!(!root_is_empty(dir.path()).unwrap());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn reports_names_that_are_not_valid_text() {
        use std::os::unix::ffi::OsStrExt;
        let dir = tempdir().unwrap();
        for name in [&b"caf\xe9.mp3"[..], &b"caf\xe8.mp3"[..]] {
            fs::write(dir.path().join(std::ffi::OsStr::from_bytes(name)), b"x").unwrap();
        }
        let scan = scan_audio_files(dir.path()).unwrap();
        assert!(scan.files.is_empty());
        assert_eq!(scan.unreadable.len(), 2);
    }

    #[cfg(unix)]
    #[test]
    fn reports_unreadable_folders_and_dangling_links_with_their_path() {
        use std::os::unix::fs::{PermissionsExt, symlink};
        let dir = tempdir().unwrap();
        let locked = dir.path().join("Artist/Locked");
        fs::create_dir_all(&locked).unwrap();
        fs::write(locked.join("a.mp3"), b"x").unwrap();
        fs::write(dir.path().join("Artist/b.mp3"), b"x").unwrap();
        symlink("/nonexistent/album", dir.path().join("Linked")).unwrap();
        symlink(dir.path(), dir.path().join("Artist/loop")).unwrap();
        fs::set_permissions(&locked, fs::Permissions::from_mode(0o000)).unwrap();
        let readable_anyway = fs::read_dir(&locked).is_ok();

        let mut scan = scan_audio_files(dir.path()).unwrap();
        fs::set_permissions(&locked, fs::Permissions::from_mode(0o755)).unwrap();
        if readable_anyway {
            return; // root ignores permission bits
        }
        scan.unreadable.sort();
        assert_eq!(rel_paths(&scan), ["Artist/b.mp3"]);
        assert_eq!(scan.unreadable, ["Artist/Locked", "Linked"]);
    }
}
