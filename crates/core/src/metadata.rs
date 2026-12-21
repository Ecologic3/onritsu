use crate::audio::AudioFormat;
use lofty::config::WriteOptions;
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey, Tag, TagExt};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::Path;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum MetadataError {
    #[error("unsupported audio format for path: {0}")]
    UnsupportedFormat(String),
    #[error("failed to read audio metadata: {0}")]
    Lofty(#[from] lofty::error::LoftyError),
    #[error("i/o error: {0}")]
    Io(#[from] std::io::Error),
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
}

/// Reads audio properties, tags, and embedded front cover art from an audio file.
pub fn read_track_metadata(path: &Path) -> Result<TrackMetadata, MetadataError> {
    let format = AudioFormat::from_path(path)
        .ok_or_else(|| MetadataError::UnsupportedFormat(path.display().to_string()))?;

    let tagged_file = Probe::open(path)?.read()?;
    let properties = tagged_file.properties();
    let tag = tagged_file
        .primary_tag()
        .or_else(|| tagged_file.first_tag());

    let fallback_title = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Unknown Title")
        .to_string();

    let title = tag
        .and_then(|t| t.title().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty())
        .unwrap_or(fallback_title);

    let artist = tag
        .and_then(|t| t.artist().map(|s| s.trim().to_string()))
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "Unknown Artist".to_string());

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
        track_number: tag.and_then(|t| t.track()),
        disc_number: tag.and_then(|t| t.disk()),
        year: tag.and_then(|t| t.year()),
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

/// Writes updated tag fields and optional embedded cover art back directly to the audio file.
pub fn write_track_tags(path: &Path, update: &TagUpdate) -> Result<(), MetadataError> {
    let mut tagged_file = Probe::open(path)?.read()?;
    let tag_type = tagged_file.primary_tag_type();

    let tag = match tagged_file.primary_tag_mut() {
        Some(t) => t,
        None => {
            tagged_file.insert_tag(Tag::new(tag_type));
            tagged_file
                .primary_tag_mut()
                .expect("primary tag just inserted")
        }
    };

    if let Some(ref title) = update.title {
        tag.set_title(title.clone());
    }
    if let Some(ref artist) = update.artist {
        tag.set_artist(artist.clone());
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
    if update.clear_cover {
        tag.remove_picture_type(PictureType::CoverFront);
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
