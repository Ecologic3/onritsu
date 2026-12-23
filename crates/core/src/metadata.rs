use crate::audio::AudioFormat;
use crate::ffprobe::{ProbedMedia, probe_media};
use crate::mp4::has_video_track;
use crate::scanner::is_mp4;
use lofty::config::WriteOptions;
use lofty::file::{AudioFile, FileType, TaggedFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey, Tag, TagExt};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum MetadataError {
    #[error("unsupported audio format for path: {0}")]
    UnsupportedFormat(String),
    #[error("failed to read audio metadata: {0}")]
    Lofty(#[from] lofty::error::LoftyError),
    #[error("i/o error: {0}")]
    Io(#[from] std::io::Error),
    #[error("ffprobe could not read the file: {0}")]
    Ffprobe(String),
    #[error("the file contains video")]
    ContainsVideo,
    #[error("the file is corrupt")]
    Corrupt,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CoverArt {
    pub mime_type: String,
    pub hash: String,
    #[serde(skip)]
    pub data: Vec<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrackMetadata {
    pub format: AudioFormat,
    pub duration_ms: u64,
    pub bitrate_kbps: Option<u32>,
    pub sample_rate: Option<u32>,
    pub channels: Option<u8>,
    pub title: String,
    pub artist: String,
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub track_number: Option<u32>,
    pub disc_number: Option<u32>,
    pub year: Option<u32>,
    pub genre: Option<String>,
    pub cover: Option<CoverArt>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct TagUpdate {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub track_number: Option<u32>,
    pub disc_number: Option<u32>,
    pub year: Option<u32>,
    pub genre: Option<String>,
    #[serde(skip)]
    pub cover: Option<(Vec<u8>, String)>,
    pub clear_cover: bool,
    /// Fields to remove. Wins over a value given for the same field.
    #[serde(default)]
    pub clear: Vec<TagField>,
}

/// Optional tag fields that can be removed from a file.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TagField {
    Album,
    AlbumArtist,
    Genre,
    Year,
    TrackNumber,
    DiscNumber,
}

impl TagField {
    pub fn from_name(name: &str) -> Option<Self> {
        match name {
            "album" => Some(Self::Album),
            "album_artist" => Some(Self::AlbumArtist),
            "genre" => Some(Self::Genre),
            "year" => Some(Self::Year),
            "track_number" => Some(Self::TrackNumber),
            "disc_number" => Some(Self::DiscNumber),
            _ => None,
        }
    }
}

/// Opens a file by its extension, or by its content when the extension does not fit
/// (Opus in `.ogg`, FLAC named `.mp3`).
fn open_tagged_file(path: &Path) -> Result<TaggedFile, MetadataError> {
    match Probe::open(path)?.read() {
        Ok(file) => Ok(file),
        Err(err) => Probe::open(path)?
            .guess_file_type()?
            .read()
            .map_err(|_| err.into()),
    }
}

fn title_from_file_name(path: &Path) -> String {
    path.file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Unknown Title")
        .to_string()
}

fn metadata_from_ffprobe(
    path: &Path,
    format: AudioFormat,
    probed: ProbedMedia,
) -> Result<TrackMetadata, MetadataError> {
    if probed.has_video {
        return Err(MetadataError::ContainsVideo);
    }
    if !probed.has_audio {
        return Err(MetadataError::Ffprobe("no audio stream".into()));
    }
    let number = |keys: &[&str]| {
        probed
            .tag(keys)
            .and_then(|v| v.split('/').next().and_then(|n| n.trim().parse().ok()))
            .filter(|n: &u32| *n > 0)
    };
    Ok(TrackMetadata {
        format,
        duration_ms: probed.duration_ms,
        bitrate_kbps: probed.bitrate_kbps,
        sample_rate: probed.sample_rate,
        channels: probed.channels,
        title: probed.tag(&["title"]).unwrap_or_else(|| title_from_file_name(path)),
        artist: probed.tag(&["artist"]).unwrap_or_else(|| UNKNOWN_ARTIST.to_string()),
        album_artist: probed.tag(&["album_artist", "albumartist"]),
        album: probed.tag(&["album"]),
        track_number: number(&["track", "tracknumber"]),
        disc_number: number(&["disc", "discnumber"]),
        year: probed
            .tag(&["date", "year", "date_released"])
            .and_then(|v| v.get(..4).and_then(|y| y.parse().ok())),
        genre: probed.tag(&["genre"]),
        cover: None,
    })
}

/// Artist stored for files without an artist tag.
pub const UNKNOWN_ARTIST: &str = "Unknown Artist";

/// Reads audio properties, tags, and embedded front cover art from an audio file.
pub fn read_track_metadata(path: &Path) -> Result<TrackMetadata, MetadataError> {
    // A malformed file must not take the scanning thread down with it.
    catch_unwind(AssertUnwindSafe(|| read_metadata(path))).unwrap_or(Err(MetadataError::Corrupt))
}

fn read_metadata(path: &Path) -> Result<TrackMetadata, MetadataError> {
    let format = AudioFormat::from_path(path)
        .ok_or_else(|| MetadataError::UnsupportedFormat(path.display().to_string()))?;

    if format == AudioFormat::Webm {
        return metadata_from_ffprobe(path, format, probe_media(path)?);
    }
    if is_mp4(path) && has_video_track(path)? {
        return Err(MetadataError::ContainsVideo);
    }

    let tagged_file = match open_tagged_file(path) {
        Ok(file) => file,
        // FLAC in Ogg is valid but unknown to the tag library.
        Err(err) if format == AudioFormat::Ogg => {
            let probed = probe_media(path).map_err(|_| err)?;
            return metadata_from_ffprobe(path, format, probed);
        }
        Err(err) => return Err(err),
    };
    let format = match (format, tagged_file.file_type()) {
        (AudioFormat::Ogg, FileType::Opus) => AudioFormat::Opus,
        (AudioFormat::Opus, FileType::Vorbis) => AudioFormat::Ogg,
        _ => format,
    };
    let properties = tagged_file.properties();
    let tag = tagged_file
        .primary_tag()
        .or_else(|| tagged_file.first_tag());

    let fallback_title = title_from_file_name(path);

    let title = tag
        .and_then(|t| t.title().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty())
        .unwrap_or(fallback_title);

    let artist = tag
        .and_then(|t| t.artist().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| UNKNOWN_ARTIST.to_string());

    let album_artist = tag
        .and_then(|t| t.get_string(&ItemKey::AlbumArtist).map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty());

    let album = tag
        .and_then(|t| t.album().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty());

    let genre = tag
        .and_then(|t| t.genre().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty());

    let cover = tag.and_then(extract_cover);

    Ok(TrackMetadata {
        format,
        duration_ms: properties.duration().as_millis() as u64,
        bitrate_kbps: properties.audio_bitrate(),
        sample_rate: properties.sample_rate(),
        channels: properties.channels(),
        title,
        artist,
        album_artist,
        album,
        track_number: tag.and_then(|t| t.track()).filter(|n| *n > 0),
        disc_number: tag.and_then(|t| t.disk()).filter(|n| *n > 0),
        year: tag.and_then(|t| t.year()).filter(|y| *y > 0),
        genre,
        cover,
    })
}

fn extract_cover(tag: &Tag) -> Option<CoverArt> {
    let pic = tag
        .pictures()
        .iter()
        .find(|p| p.pic_type() == PictureType::CoverFront)
        .or_else(|| tag.pictures().first())?;

    let data = pic.data().to_vec();
    if data.is_empty() {
        return None;
    }
    let mut hasher = Sha256::new();
    hasher.update(&data);
    let hash = hex::encode(hasher.finalize());
    let mime_type = pic
        .mime_type()
        .map(|m| m.as_str().to_string())
        .unwrap_or_else(|| "image/jpeg".to_string());

    Some(CoverArt {
        mime_type,
        hash,
        data,
    })
}

/// Copy of a file next to the original, removed again unless it replaces it.
struct EditCopy {
    path: PathBuf,
    done: bool,
}

impl EditCopy {
    fn of(original: &Path) -> std::io::Result<Self> {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let ext = original.extension().unwrap_or_default().to_string_lossy();
        let name = format!(
            ".onritsu-{}-{nanos}-{}.{ext}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        );
        let copy = Self {
            path: original.with_file_name(name),
            done: false,
        };
        fs::copy(original, &copy.path)?;
        Ok(copy)
    }

    fn replace(mut self, original: &Path) -> std::io::Result<()> {
        File::open(&self.path)?.sync_all()?;
        keep_owner(original, &self.path)?;
        fs::rename(&self.path, original)?;
        self.done = true;
        if let Some(dir) = original.parent().and_then(|p| File::open(p).ok()) {
            let _ = dir.sync_all();
        }
        Ok(())
    }
}

impl Drop for EditCopy {
    fn drop(&mut self) {
        if !self.done {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// `fs::copy` keeps permission bits but not the owner. Only root may give files away, so an
/// unprivileged server keeps at least the group.
#[cfg(unix)]
fn keep_owner(original: &Path, copy: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::{MetadataExt, chown};
    let from = fs::metadata(original)?;
    let to = fs::metadata(copy)?;
    if (from.uid(), from.gid()) != (to.uid(), to.gid())
        && (chown(copy, Some(from.uid()), Some(from.gid())).is_ok()
            || chown(copy, None, Some(from.gid())).is_ok())
    {
        // Changing the owner may clear permission bits.
        fs::set_permissions(copy, from.permissions())?;
    }
    Ok(())
}

#[cfg(not(unix))]
fn keep_owner(_original: &Path, _copy: &Path) -> std::io::Result<()> {
    Ok(())
}

/// Writes updated tag fields and optional embedded cover art back to the audio file.
/// Works on a copy that replaces the original only once it is complete and readable.
pub fn write_track_tags(path: &Path, update: &TagUpdate) -> Result<(), MetadataError> {
    if AudioFormat::from_path(path) == Some(AudioFormat::Webm) {
        return Err(MetadataError::UnsupportedFormat(path.display().to_string()));
    }
    // Edit the file behind a symlink, and respect read-only files.
    let target = fs::canonicalize(path)?;
    OpenOptions::new().append(true).open(&target)?;

    catch_unwind(AssertUnwindSafe(|| {
        let before = open_tagged_file(&target)?.properties().duration();
        let copy = EditCopy::of(&target)?;
        edit_tags(&copy.path, update)?;
        let after = open_tagged_file(&copy.path)?.properties().duration();
        if before.abs_diff(after).as_millis() > 1000 {
            return Err(MetadataError::Corrupt);
        }
        copy.replace(&target)?;
        Ok(())
    }))
    .unwrap_or(Err(MetadataError::Corrupt))
}

fn edit_tags(path: &Path, update: &TagUpdate) -> Result<(), MetadataError> {
    let mut tagged_file = open_tagged_file(path)?;
    let tag_type = tagged_file.primary_tag_type();

    if tagged_file.primary_tag().is_none() {
        // Carry over what other tag types hold (ID3v1, RIFF INFO), the new tag hides them.
        let mut tag = tagged_file
            .first_tag()
            .cloned()
            .unwrap_or_else(|| Tag::new(tag_type));
        tag.re_map(tag_type);
        tagged_file.insert_tag(tag);
    }
    let Some(tag) = tagged_file.primary_tag_mut() else {
        return Err(MetadataError::UnsupportedFormat(path.display().to_string()));
    };

    if let Some(ref title) = update.title {
        if title.trim().is_empty() {
            tag.remove_title();
        } else {
            tag.set_title(title.clone());
        }
    }
    if let Some(ref artist) = update.artist {
        if artist.trim().is_empty() {
            tag.remove_artist();
        } else {
            tag.set_artist(artist.clone());
        }
    }
    if let Some(ref album_artist) = update.album_artist {
        if album_artist.trim().is_empty() {
            tag.remove_key(&ItemKey::AlbumArtist);
        } else {
            tag.insert_text(ItemKey::AlbumArtist, album_artist.clone());
        }
    }
    if let Some(ref album) = update.album {
        if album.trim().is_empty() {
            tag.remove_album();
        } else {
            tag.set_album(album.clone());
        }
    }
    if let Some(track) = update.track_number {
        tag.set_track(track);
    }
    if let Some(disc) = update.disc_number {
        tag.set_disk(disc);
    }
    if let Some(year) = update.year {
        tag.set_year(year);
    }
    if let Some(ref genre) = update.genre {
        if genre.trim().is_empty() {
            tag.remove_genre();
        } else {
            tag.set_genre(genre.clone());
        }
    }
    for field in &update.clear {
        match field {
            TagField::Album => tag.remove_album(),
            TagField::AlbumArtist => tag.remove_key(&ItemKey::AlbumArtist),
            TagField::Genre => tag.remove_genre(),
            TagField::Year => tag.remove_year(),
            TagField::TrackNumber => {
                tag.remove_track();
                tag.remove_track_total();
            }
            TagField::DiscNumber => {
                tag.remove_disk();
                tag.remove_disk_total();
            }
        }
    }
    if update.clear_cover {
        while tag.picture_count() > 0 {
            tag.remove_picture(0);
        }
    } else if let Some((ref bytes, ref mime)) = update.cover {
        let mime_type = match mime.as_str() {
            "image/png" => MimeType::Png,
            "image/webp" => MimeType::Unknown("image/webp".to_string()),
            _ => MimeType::Jpeg,
        };
        tag.remove_picture_type(PictureType::CoverFront);
        tag.push_picture(Picture::new_unchecked(
            PictureType::CoverFront,
            Some(mime_type),
            None,
            bytes.clone(),
        ));
    }

    tag.save_to_path(path, WriteOptions::default())?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use lofty::config::ParseOptions;
    use lofty::id3::v2::Id3v2Tag;
    use lofty::mpeg::MpegFile;
    use tempfile::{TempDir, tempdir};

    const PNG: &[u8] = b"\x89PNG\r\n\x1a\nfake";

    fn fixture(name: &str) -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
    }

    fn working_copy(name: &str) -> (TempDir, PathBuf) {
        let dir = tempdir().unwrap();
        let path = dir.path().join(name);
        fs::copy(fixture(name), &path).unwrap();
        (dir, path)
    }

    fn file_names(dir: &TempDir) -> Vec<String> {
        fs::read_dir(dir.path())
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect()
    }

    #[test]
    fn reads_opus_and_flac_inside_ogg() {
        let opus = read_track_metadata(&fixture("opus_in.ogg")).unwrap();
        assert_eq!((opus.format, opus.title.as_str()), (AudioFormat::Opus, "Opus In Ogg"));
        assert!(opus.duration_ms > 250);
        let vorbis = read_track_metadata(&fixture("vorbis.ogg")).unwrap();
        assert_eq!((vorbis.format, vorbis.title.as_str()), (AudioFormat::Ogg, "Vorbis"));
        let flac = read_track_metadata(&fixture("flac_in.oga")).unwrap();
        assert_eq!((flac.format, flac.title.as_str()), (AudioFormat::Ogg, "Ogg Flac"));
        assert!(flac.duration_ms > 250);
    }

    #[test]
    fn reads_webm_audio_and_rejects_video() {
        let meta = read_track_metadata(&fixture("audio.webm")).unwrap();
        assert_eq!(meta.format, AudioFormat::Webm);
        assert_eq!((meta.title.as_str(), meta.artist.as_str()), ("Web Audio", "Tester"));
        assert_eq!(meta.album.as_deref(), Some("Album"));
        assert_eq!(meta.genre.as_deref(), Some("Pop"));
        assert_eq!((meta.year, meta.track_number), (Some(2024), Some(3)));
        assert_eq!((meta.sample_rate, meta.channels), (Some(48000), Some(1)));
        assert!(meta.duration_ms > 250);

        for video in ["video.webm", "video.mp4"] {
            assert!(matches!(
                read_track_metadata(&fixture(video)),
                Err(MetadataError::ContainsVideo)
            ));
        }
        assert_eq!(read_track_metadata(&fixture("audio.mp4")).unwrap().title, "Audio Only");
        assert!(read_track_metadata(&fixture("adts.aac")).unwrap().duration_ms > 250);
    }

    #[test]
    fn rejects_files_that_are_not_audio() {
        let dir = tempdir().unwrap();
        let text = "This is a plain text file, not music. ".repeat(200);
        for ext in ["mp3", "flac", "m4a", "mp4", "aac", "ogg", "opus", "wav", "webm"] {
            let path = dir.path().join(format!("fake.{ext}"));
            fs::write(&path, &text).unwrap();
            assert!(read_track_metadata(&path).is_err(), "{ext} was accepted");
        }
    }

    #[test]
    fn clears_every_optional_field_in_every_writable_format() {
        for name in ["tagged.mp3", "tagged.flac", "audio.mp4", "opus_in.ogg", "vorbis.ogg", "riff_info.wav", "adts.aac"] {
            let (dir, path) = working_copy(name);
            write_track_tags(
                &path,
                &TagUpdate {
                    title: Some("T".into()),
                    artist: Some("A".into()),
                    album: Some("Al".into()),
                    album_artist: Some("AA".into()),
                    genre: Some("G".into()),
                    year: Some(1999),
                    track_number: Some(4),
                    disc_number: Some(2),
                    ..Default::default()
                },
            )
            .unwrap();
            let set = read_track_metadata(&path).unwrap();
            assert_eq!(
                (set.year, set.track_number, set.disc_number),
                (Some(1999), Some(4), Some(2)),
                "{name}"
            );
            assert_eq!(set.album_artist.as_deref(), Some("AA"), "{name}");

            write_track_tags(
                &path,
                &TagUpdate {
                    year: Some(2001),
                    clear: vec![
                        TagField::Album,
                        TagField::AlbumArtist,
                        TagField::Genre,
                        TagField::Year,
                        TagField::TrackNumber,
                        TagField::DiscNumber,
                    ],
                    ..Default::default()
                },
            )
            .unwrap();
            let cleared = read_track_metadata(&path).unwrap();
            assert_eq!((cleared.title.as_str(), cleared.artist.as_str()), ("T", "A"), "{name}");
            assert_eq!(
                (cleared.album, cleared.album_artist, cleared.genre),
                (None, None, None),
                "{name}"
            );
            assert_eq!(
                (cleared.year, cleared.track_number, cleared.disc_number),
                (None, None, None),
                "{name}"
            );
            assert_eq!(file_names(&dir), [name], "temporary file left behind");
        }
    }

    #[test]
    fn keeps_unknown_tags_and_permissions() {
        let (_dir, path) = working_copy("tagged.mp3");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&path, fs::Permissions::from_mode(0o640)).unwrap();
        }
        write_track_tags(
            &path,
            &TagUpdate {
                title: Some("New".into()),
                ..Default::default()
            },
        )
        .unwrap();
        let mut file = File::open(&path).unwrap();
        let mpeg = MpegFile::read_from(&mut file, ParseOptions::new()).unwrap();
        let tag: &Id3v2Tag = mpeg.id3v2().unwrap();
        assert_eq!(tag.get_user_text("MYCUSTOM"), Some("keepme"));
        assert_eq!(tag.title().as_deref(), Some("New"));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o640);
        }

        let (_dir, path) = working_copy("tagged.flac");
        write_track_tags(
            &path,
            &TagUpdate {
                title: Some("New".into()),
                ..Default::default()
            },
        )
        .unwrap();
        let file = Probe::open(&path).unwrap().read().unwrap();
        let custom = ItemKey::Unknown("MYCUSTOM".into());
        assert_eq!(file.primary_tag().unwrap().get_string(&custom), Some("keepme"));
    }

    #[test]
    fn editing_one_field_keeps_tags_from_other_tag_types() {
        let (_dir, path) = working_copy("riff_info.wav");
        assert_eq!(read_track_metadata(&path).unwrap().artist, "Info Artist");
        write_track_tags(
            &path,
            &TagUpdate {
                title: Some("Edited".into()),
                ..Default::default()
            },
        )
        .unwrap();
        let meta = read_track_metadata(&path).unwrap();
        assert_eq!((meta.title.as_str(), meta.artist.as_str()), ("Edited", "Info Artist"));
        assert_eq!(meta.album.as_deref(), Some("Info Album"));
    }

    #[test]
    fn clearing_the_cover_removes_every_picture_type() {
        for name in ["tagged.mp3", "tagged.flac", "opus_in.ogg", "audio.mp4"] {
            let (_dir, path) = working_copy(name);
            let mut file = open_tagged_file(&path).unwrap();
            let tag = file.primary_tag_mut().unwrap();
            for kind in [PictureType::CoverBack, PictureType::Other, PictureType::Artist] {
                tag.push_picture(Picture::new_unchecked(kind, Some(MimeType::Png), None, PNG.to_vec()));
            }
            tag.save_to_path(&path, WriteOptions::default()).unwrap();
            assert!(read_track_metadata(&path).unwrap().cover.is_some(), "{name}");

            write_track_tags(
                &path,
                &TagUpdate {
                    clear_cover: true,
                    ..Default::default()
                },
            )
            .unwrap();
            assert!(read_track_metadata(&path).unwrap().cover.is_none(), "{name}");
        }
    }

    #[test]
    fn failed_write_leaves_the_original_untouched() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("broken.mp3");
        fs::write(&path, b"garbage").unwrap();
        let update = TagUpdate {
            title: Some("X".into()),
            ..Default::default()
        };
        assert!(write_track_tags(&path, &update).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"garbage");
        assert_eq!(file_names(&dir), ["broken.mp3"]);

        let (dir, path) = working_copy("audio.webm");
        let before = fs::read(&path).unwrap();
        assert!(matches!(
            write_track_tags(&path, &update),
            Err(MetadataError::UnsupportedFormat(_))
        ));
        assert_eq!(fs::read(&path).unwrap(), before);
        assert_eq!(file_names(&dir), ["audio.webm"]);
    }

    #[cfg(unix)]
    #[test]
    fn edits_the_file_behind_a_symlink_and_respects_read_only_files() {
        use std::os::unix::fs::{PermissionsExt, symlink};
        let (dir, path) = working_copy("tagged.mp3");
        let link = dir.path().join("link.mp3");
        symlink(&path, &link).unwrap();
        let update = |title: &str| TagUpdate {
            title: Some(title.into()),
            ..Default::default()
        };
        write_track_tags(&link, &update("Through link")).unwrap();
        assert!(fs::symlink_metadata(&link).unwrap().is_symlink());
        assert_eq!(read_track_metadata(&path).unwrap().title, "Through link");

        fs::set_permissions(&path, fs::Permissions::from_mode(0o444)).unwrap();
        if OpenOptions::new().append(true).open(&path).is_err() {
            assert!(write_track_tags(&path, &update("No")).is_err());
            assert_eq!(read_track_metadata(&path).unwrap().title, "Through link");
        }
    }
}
