use crate::audio::AudioFormat;
use crate::ffprobe::{ProbedMedia, probe_media};
use crate::integrity::{audio_digest, is_ogg};
use crate::mp4::{edit_obstacles, has_video_track};
use crate::scanner::EDIT_COPY_PREFIX;
use lofty::config::WriteOptions;
use lofty::error::ErrorKind;
use lofty::file::{AudioFile, FileType, TaggedFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey, Tag, TagExt, TagType};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::BufReader;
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
    #[error("fragmented MP4 files cannot be edited")]
    FragmentedMp4,
    #[error("the tags of this file are in the QuickTime mdta format, which cannot be edited")]
    MdtaTags,
    #[error("writing the tags would change the audio")]
    AudioChanged,
    #[error("another program changed the file")]
    FileChanged,
    #[error("the year must be between 1000 and 9999")]
    InvalidYear,
}

impl MetadataError {
    /// The format has no place for this type of picture.
    pub fn is_unsupported_picture(&self) -> bool {
        matches!(self, Self::Lofty(err) if matches!(err.kind(), ErrorKind::UnsupportedPicture))
    }

    /// Reading or writing failed, so the reason is not the file itself.
    pub fn is_io(&self) -> bool {
        let io = match self {
            Self::Io(io) => io,
            Self::Lofty(err) => match err.kind() {
                ErrorKind::Io(io) => io,
                _ => return false,
            },
            _ => return false,
        };
        !matches!(io.kind(), std::io::ErrorKind::UnexpectedEof | std::io::ErrorKind::InvalidData)
    }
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

/// Tags hold years with four digits. Others are cut off, or make the file impossible to edit.
pub fn is_valid_year(year: u32) -> bool {
    (1000..=9999).contains(&year)
}

/// Opens a file by its extension, or by its content when the extension does not fit
/// (Opus in `.ogg`, FLAC named `.mp3`).
fn open_tagged_file(path: &Path) -> Result<TaggedFile, MetadataError> {
    match Probe::open(path)?.read() {
        Ok(file) => Ok(file),
        Err(err) => {
            let probe = Probe::open(path)?.guess_file_type()?;
            // The frames of FLAC in Ogg can look like AAC or MP3.
            let ogg_types = [FileType::Opus, FileType::Vorbis, FileType::Speex];
            if !probe.file_type().is_some_and(|t| ogg_types.contains(&t)) && is_ogg(path)? {
                return Err(err.into());
            }
            probe.read().map_err(|_| err.into())
        }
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
    if format == AudioFormat::M4a && has_video_track(path)? {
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
    let mut duration_ms = properties.duration().as_millis() as u64;
    if duration_ms == 0 {
        // The tag library does not know the length of fragmented MP4 files.
        duration_ms = probe_media(path).map_or(0, |probed| probed.duration_ms);
    }
    Ok(describe(&tagged_file, format, duration_ms, title_from_file_name(path)))
}

/// Reads the tags of a WAV file that is already open. Android cannot read them itself, and gives
/// files without a path. The title is empty if there is none.
pub fn read_wav_tags(file: File) -> Result<TrackMetadata, MetadataError> {
    let read = || -> Result<TrackMetadata, MetadataError> {
        let tagged_file = Probe::with_file_type(BufReader::new(file), FileType::Wav).read()?;
        let duration_ms = tagged_file.properties().duration().as_millis() as u64;
        Ok(describe(&tagged_file, AudioFormat::Wav, duration_ms, String::new()))
    };
    catch_unwind(AssertUnwindSafe(read)).unwrap_or(Err(MetadataError::Corrupt))
}

fn describe(tagged_file: &TaggedFile, format: AudioFormat, duration_ms: u64, fallback_title: String) -> TrackMetadata {
    let properties = tagged_file.properties();
    let tag = tagged_file
        .primary_tag()
        .or_else(|| tagged_file.first_tag());

    let title = tag
        .and_then(|t| t.title().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty())
        .unwrap_or(fallback_title);

    let artist = tag
        .map(|t| t.get_strings(&ItemKey::TrackArtist).map(str::trim).filter(|s| !s.is_empty()).collect::<Vec<_>>().join(", "))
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

    TrackMetadata {
        format,
        duration_ms,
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
    }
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

/// Size and modification time, to notice that a file was changed in between.
#[derive(Debug, PartialEq, Eq)]
struct FileStamp(u64, Option<SystemTime>);

impl FileStamp {
    fn of(path: &Path) -> std::io::Result<Self> {
        let meta = fs::metadata(path)?;
        Ok(Self(meta.len(), meta.modified().ok()))
    }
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
            "{EDIT_COPY_PREFIX}{}-{nanos}-{}.{ext}",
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

    /// Replaces the original, unless it is no longer the file that `copied` describes.
    fn replace(mut self, original: &Path, copied: &FileStamp) -> Result<(), MetadataError> {
        // Windows only stores what was opened for writing.
        OpenOptions::new().write(true).open(&self.path)?.sync_all()?;
        keep_owner(original, &self.path)?;
        if FileStamp::of(original)? != *copied {
            return Err(MetadataError::FileChanged);
        }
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
    if update.year.is_some_and(|year| !is_valid_year(year)) && !update.clear.contains(&TagField::Year) {
        return Err(MetadataError::InvalidYear);
    }
    // Edit the file behind a symlink, and respect read-only files.
    let target = fs::canonicalize(path)?;
    OpenOptions::new().append(true).open(&target)?;

    catch_unwind(AssertUnwindSafe(|| {
        if AudioFormat::from_path(path) == Some(AudioFormat::M4a) {
            let obstacles = edit_obstacles(&target)?;
            if obstacles.fragmented {
                return Err(MetadataError::FragmentedMp4);
            }
            if obstacles.mdta_tags {
                return Err(MetadataError::MdtaTags);
            }
        }
        let copied = FileStamp::of(&target)?;
        let copy = EditCopy::of(&target)?;
        let edited = edit_and_check(&target, &copy.path, update);
        // A file that is still being written fails in many ways, and this is the reason for all.
        if FileStamp::of(&target)? != copied {
            return Err(MetadataError::FileChanged);
        }
        edited?;
        copy.replace(&target, &copied)
    }))
    .unwrap_or(Err(MetadataError::Corrupt))
}

/// Writes the tags into `copy` and makes sure that it is readable and holds the same audio.
fn edit_and_check(original: &Path, copy: &Path, update: &TagUpdate) -> Result<(), MetadataError> {
    let before = open_tagged_file(original)?.properties().duration();
    edit_tags(copy, update)?;
    let after = open_tagged_file(copy)?.properties().duration();
    if before.abs_diff(after).as_millis() > 1000 {
        return Err(MetadataError::Corrupt);
    }
    if audio_digest(original)? != audio_digest(copy)? {
        return Err(MetadataError::AudioChanged);
    }
    Ok(())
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
    edit_text(tag, update);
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
        let picture = Picture::new_unchecked(PictureType::CoverFront, Some(mime_type), None, bytes.clone());
        // Without a front cover the first picture was the one that players showed, see extract_cover.
        if tag.pictures().iter().any(|p| p.pic_type() == PictureType::CoverFront) || tag.picture_count() == 0 {
            tag.remove_picture_type(PictureType::CoverFront);
            tag.push_picture(picture);
        } else {
            tag.set_picture(0, picture);
        }
    }
    tag.save_to_path(path, WriteOptions::default())?;

    // Many players read this one in WAV files, and would go on showing the old title.
    if let Some(info) = tagged_file.tag_mut(TagType::RiffInfo) {
        edit_text(info, update);
        info.save_to_path(path, WriteOptions::default())?;
    }
    Ok(())
}

fn edit_text(tag: &mut Tag, update: &TagUpdate) {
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
}

#[cfg(test)]
mod tests {
    use super::*;
    use lofty::config::ParseOptions;
    use lofty::id3::v2::Id3v2Tag;
    use lofty::mpeg::MpegFile;
    use lofty::tag::{ItemValue, TagItem};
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
    fn flac_in_ogg_is_not_taken_for_another_format() {
        let name = "flac_in_false_sync.oga";
        let meta = read_track_metadata(&fixture(name)).unwrap();
        assert_eq!((meta.title.as_str(), meta.duration_ms), ("Ogg Flac", 2000));

        let update = TagUpdate {
            title: Some("X".into()),
            ..Default::default()
        };
        let (dir, path) = working_copy(name);
        assert!(matches!(write_track_tags(&path, &update), Err(MetadataError::Lofty(_))));
        assert_eq!(fs::read(&path).unwrap(), fs::read(fixture(name)).unwrap());
        assert_eq!(file_names(&dir), [name]);

        // Older versions put an ID3 tag in front of such files.
        let tagged = [&b"ID3\x04\0\0\0\0\0\x0a"[..], &[0; 10], &fs::read(&path).unwrap()].concat();
        fs::write(&path, tagged).unwrap();
        assert_eq!(read_track_metadata(&path).unwrap().duration_ms, 2000);
    }

    #[test]
    fn refuses_years_that_do_not_have_four_digits() {
        let (_dir, path) = working_copy("tagged.mp3");
        let before = fs::read(&path).unwrap();
        for year in [0, 999, 10_000, 20_240, u32::MAX] {
            let update = TagUpdate {
                year: Some(year),
                ..Default::default()
            };
            assert!(matches!(write_track_tags(&path, &update), Err(MetadataError::InvalidYear)), "{year}");
        }
        assert_eq!(fs::read(&path).unwrap(), before);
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

        let dir = tempdir().unwrap();
        let renamed = dir.path().join("video.m4a");
        fs::copy(fixture("video.mp4"), &renamed).unwrap();
        for video in [fixture("video.webm"), fixture("video.mp4"), renamed] {
            assert!(matches!(read_track_metadata(&video), Err(MetadataError::ContainsVideo)));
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
    fn several_artist_fields_are_read_as_one_name() {
        let (_dir, path) = working_copy("tagged.flac");
        let mut file = Probe::open(&path).unwrap().read().unwrap();
        let tag = file.primary_tag_mut().unwrap();
        tag.remove_key(&ItemKey::TrackArtist);
        for artist in ["Tyler, The Creator", " ", "Kali Uchis"] {
            tag.push(TagItem::new(ItemKey::TrackArtist, ItemValue::Text(artist.into())));
        }
        file.save_to_path(&path, WriteOptions::default()).unwrap();
        assert_eq!(read_track_metadata(&path).unwrap().artist, "Tyler, The Creator, Kali Uchis");

        write_track_tags(&path, &TagUpdate { artist: Some("One".into()), ..Default::default() }).unwrap();
        assert_eq!(read_track_metadata(&path).unwrap().artist, "One");
    }

    #[test]
    fn both_tags_of_a_wav_file_get_the_new_title() {
        let (_dir, path) = working_copy("riff_info.wav");
        for title in ["First", "Příliš žluťoučký kůň úpěl ďábelské ódy"] {
            write_track_tags(&path, &TagUpdate { title: Some(title.into()), ..Default::default() }).unwrap();
            assert_eq!(read_track_metadata(&path).unwrap().title, title);
            let file = Probe::open(&path).unwrap().read().unwrap();
            for kind in [TagType::Id3v2, TagType::RiffInfo] {
                let tag = file.tag(kind).unwrap();
                assert_eq!((tag.title().as_deref(), tag.artist().as_deref()), (Some(title), Some("Info Artist")), "{kind:?}");
            }
        }
        write_track_tags(&path, &TagUpdate { clear: vec![TagField::Album], ..Default::default() }).unwrap();
        let file = Probe::open(&path).unwrap().read().unwrap();
        assert!(file.tags().iter().all(|tag| tag.album().is_none()));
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
    fn a_new_cover_takes_the_place_of_the_one_that_was_shown() {
        for name in ["tagged.mp3", "tagged.flac", "opus_in.ogg", "audio.mp4", "riff_info.wav"] {
            let (_dir, path) = working_copy(name);
            let set_cover = |cover: Vec<u8>| {
                let update = TagUpdate { cover: Some((cover, "image/png".into())), ..Default::default() };
                write_track_tags(&path, &update).unwrap();
            };
            let pictures = || {
                let file = open_tagged_file(&path).unwrap();
                file.primary_tag().unwrap().pictures().iter().map(|p| p.data().to_vec()).collect::<Vec<_>>()
            };
            // Many programs do not mark the cover as the front cover, and MP4 has no marks at all.
            let mut file = open_tagged_file(&path).unwrap();
            if file.primary_tag().is_none() {
                let kind = file.primary_tag_type();
                file.insert_tag(Tag::new(kind));
            }
            let tag = file.primary_tag_mut().unwrap();
            while tag.picture_count() > 0 {
                tag.remove_picture(0);
            }
            tag.push_picture(Picture::new_unchecked(PictureType::Other, Some(MimeType::Png), None, PNG.to_vec()));
            tag.push_picture(Picture::new_unchecked(PictureType::Artist, Some(MimeType::Png), None, PNG.repeat(2)));
            tag.save_to_path(&path, WriteOptions::default()).unwrap();

            for new in [PNG.repeat(3), PNG.repeat(4)] {
                set_cover(new.clone());
                assert_eq!(read_track_metadata(&path).unwrap().cover.unwrap().data, new, "{name}");
                let found = pictures();
                assert_eq!(found.len(), 2, "{name}");
                assert!(found.contains(&PNG.repeat(2)), "{name}: the picture of the artist is gone");
            }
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

    #[test]
    fn edits_keep_the_audio() {
        for name in ["tagged.mp3", "tagged.flac", "audio.mp4", "opus_in.ogg", "vorbis.ogg", "riff_info.wav", "adts.aac"] {
            let (_dir, path) = working_copy(name);
            let before = audio_digest(&path).unwrap();
            let update = TagUpdate {
                title: Some("A title that needs more room ".repeat(400)),
                cover: Some((PNG.repeat(5000), "image/png".into())),
                ..Default::default()
            };
            write_track_tags(&path, &update).unwrap();
            assert!(read_track_metadata(&path).unwrap().cover.is_some(), "{name}");
            assert_eq!(audio_digest(&path).unwrap(), before, "{name}");
        }
    }

    #[test]
    fn refuses_mp4_files_that_an_edit_would_damage() {
        let update = TagUpdate {
            title: Some("X".into()),
            ..Default::default()
        };
        for name in ["fragmented.m4a", "mdta_tags.m4a"] {
            let (dir, path) = working_copy(name);
            let err = write_track_tags(&path, &update).unwrap_err();
            match name {
                "fragmented.m4a" => assert!(matches!(err, MetadataError::FragmentedMp4), "{err}"),
                _ => assert!(matches!(err, MetadataError::MdtaTags), "{err}"),
            }
            assert_eq!(fs::read(&path).unwrap(), fs::read(fixture(name)).unwrap());
            assert_eq!(file_names(&dir), [name]);
        }
    }

    #[test]
    fn a_length_the_tag_library_does_not_know_comes_from_ffprobe() {
        let meta = read_track_metadata(&fixture("fragmented.m4a")).unwrap();
        assert!((300..600).contains(&meta.duration_ms), "{}", meta.duration_ms);
    }

    #[test]
    fn a_file_that_changed_since_it_was_copied_is_not_replaced() {
        let (dir, path) = working_copy("tagged.mp3");
        let copied = FileStamp::of(&path).unwrap();
        let copy = EditCopy::of(&path).unwrap();
        let mut longer = fs::read(&path).unwrap();
        longer.extend_from_slice(&[0; 500]);
        fs::write(&path, &longer).unwrap();
        assert!(matches!(copy.replace(&path, &copied), Err(MetadataError::FileChanged)));
        assert_eq!(fs::read(&path).unwrap(), longer);
        assert_eq!(file_names(&dir), ["tagged.mp3"]);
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
