use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jint, jobjectArray, jstring};
use onritsu_core::{MetadataError, TagField, TagUpdate, UNKNOWN_ARTIST, read_wav_tags, write_track_tags};
use std::fs::File;
use std::os::fd::FromRawFd;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;

/// Tag fields as the app sends them: `None` leaves a field unchanged, an empty string or `0` clears it.
#[derive(Debug, Clone, Default)]
pub struct TagFields {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_artist: Option<String>,
    pub genre: Option<String>,
    pub year: Option<u32>,
    pub track_number: Option<u32>,
    pub disc_number: Option<u32>,
    /// Path of a JPEG, PNG or WebP. `None` leaves the cover unchanged, an empty path removes it.
    pub cover: Option<String>,
}

fn read_cover(path: &str) -> Result<(Vec<u8>, String), String> {
    let data = std::fs::read(path).map_err(|err| err.to_string())?;
    let mime = if data.starts_with(b"\x89PNG") {
        "image/png"
    } else if data.starts_with(b"RIFF") && data.get(8..12) == Some(b"WEBP") {
        "image/webp"
    } else {
        "image/jpeg"
    };
    Ok((data, mime.to_string()))
}

pub fn apply_tag_update(path: &Path, fields: TagFields) -> Result<(), String> {
    let numbers = [
        (TagField::Year, fields.year),
        (TagField::TrackNumber, fields.track_number),
        (TagField::DiscNumber, fields.disc_number),
    ];
    let clear_cover = fields.cover.as_deref() == Some("");
    let cover = fields.cover.as_deref().filter(|path| !path.is_empty()).map(read_cover).transpose()?;
    let update = TagUpdate {
        title: fields.title.filter(|s| !s.trim().is_empty()),
        artist: fields.artist.filter(|s| !s.trim().is_empty()),
        album: fields.album,
        album_artist: fields.album_artist,
        genre: fields.genre,
        year: fields.year,
        track_number: fields.track_number,
        disc_number: fields.disc_number,
        clear: numbers
            .into_iter()
            .filter(|(_, value)| *value == Some(0))
            .map(|(field, _)| field)
            .collect(),
        cover,
        clear_cover,
    };
    write_track_tags(path, &update).map_err(|err| match err {
        // The full text names the path of the app's private copy.
        MetadataError::UnsupportedFormat(_) => "This format cannot hold tags".to_string(),
        other => other.to_string(),
    })
}

fn read_opt_jstring(env: &mut JNIEnv<'_>, s: JString<'_>) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(&s).ok().map(Into::into)
}

fn read_opt_number(value: jint) -> Option<u32> {
    u32::try_from(value).ok()
}

fn error_string(env: &JNIEnv<'_>, message: &str) -> jstring {
    env.new_string(message)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Returns `null` on success and the error text otherwise.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_onritsu_android_data_local_CoreTagBridge_nativeWriteTags<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    title: JString<'local>,
    artist: JString<'local>,
    album: JString<'local>,
    album_artist: JString<'local>,
    genre: JString<'local>,
    year: jint,
    track_number: jint,
    disc_number: jint,
    cover: JString<'local>,
) -> jstring {
    let Some(path_str) = read_opt_jstring(&mut env, path) else {
        return error_string(&env, "path must not be null");
    };

    let fields = TagFields {
        title: read_opt_jstring(&mut env, title),
        artist: read_opt_jstring(&mut env, artist),
        album: read_opt_jstring(&mut env, album),
        album_artist: read_opt_jstring(&mut env, album_artist),
        genre: read_opt_jstring(&mut env, genre),
        year: read_opt_number(year),
        track_number: read_opt_number(track_number),
        disc_number: read_opt_number(disc_number),
        cover: read_opt_jstring(&mut env, cover),
    };

    // A panic must not unwind into the JVM, it would take the whole app down.
    match catch_unwind(AssertUnwindSafe(|| {
        apply_tag_update(Path::new(&path_str), fields)
    })) {
        Ok(Ok(())) => std::ptr::null_mut(),
        Ok(Err(err)) => error_string(&env, &err),
        Err(_) => error_string(&env, "tag writer crashed on this file"),
    }
}

/// Title, artist, album, album artist, genre, year, track and disc. `None` where the file has none.
/// Its cover is written to `cover`.
pub fn wav_tags(file: File, cover: &Path) -> Option<[Option<String>; 8]> {
    let tags = read_wav_tags(file).ok()?;
    if let Some(art) = &tags.cover {
        std::fs::write(cover, &art.data).ok()?;
    }
    let number = |n: Option<u32>| n.map(|n| n.to_string());
    Some([
        Some(tags.title).filter(|title| !title.is_empty()),
        Some(tags.artist).filter(|artist| artist != UNKNOWN_ARTIST),
        tags.album,
        tags.album_artist,
        tags.genre,
        number(tags.year),
        number(tags.track_number),
        number(tags.disc_number),
    ])
}

fn string_array(env: &mut JNIEnv<'_>, values: &[Option<String>]) -> jni::errors::Result<jobjectArray> {
    let array = env.new_object_array(values.len() as jint, "java/lang/String", JObject::null())?;
    for (i, value) in values.iter().enumerate() {
        if let Some(value) = value {
            let value = env.new_string(value)?;
            env.set_object_array_element(&array, i as jint, value)?;
        }
    }
    Ok(array.into_raw())
}

/// Returns the values of [`wav_tags`], or `null` if the file cannot be read. Closes `fd`.
///
/// # Safety
/// `fd` must be an open file that belongs to nobody else.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_onritsu_android_data_local_CoreTagBridge_nativeReadWavTags<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    fd: jint,
    cover: JString<'local>,
) -> jobjectArray {
    let file = unsafe { File::from_raw_fd(fd) };
    read_opt_jstring(&mut env, cover)
        .and_then(|cover| wav_tags(file, Path::new(&cover)))
        .and_then(|tags| string_array(&mut env, &tags).ok())
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;
    use onritsu_core::read_track_metadata;
    use std::path::PathBuf;
    use tempfile::{TempDir, tempdir};

    fn sample_wav(dir: &TempDir) -> PathBuf {
        let wav_path = dir.path().join("sample.wav");
        let mut wav = Vec::with_capacity(44 + 320);
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&(36u32 + 320).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&8000u32.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());
        wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&320u32.to_le_bytes());
        wav.resize(44 + 320, 0);
        std::fs::write(&wav_path, &wav).unwrap();
        wav_path
    }

    fn full_fields() -> TagFields {
        TagFields {
            title: Some("Android Tag".into()),
            artist: Some("Onritsu Artist".into()),
            album: Some("Onritsu Album".into()),
            album_artist: Some("Various".into()),
            genre: Some("Electronic".into()),
            year: Some(2026),
            track_number: Some(7),
            disc_number: Some(2),
            cover: None,
        }
    }

    #[test]
    fn a_cover_goes_into_the_file_and_stays_when_the_tags_change() {
        let dir = tempdir().unwrap();
        let wav_path = sample_wav(&dir);
        // 1 x 1 pixel.
        let png = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR\0\0\0\x01\0\0\0\x01\x08\x06\0\0\0\x1f\x15\xc4\x89\0\0\0\rIDATx\x9cc\xf8\xcf\xc0\xf0\x1f\0\x05\0\x01\xff\x89\x99=\x1d\0\0\0\0IEND\xaeB`\x82";
        let cover = dir.path().join("cover");
        std::fs::write(&cover, png).unwrap();
        let fields = TagFields { cover: Some(cover.display().to_string()), ..full_fields() };
        apply_tag_update(&wav_path, fields).unwrap();
        apply_tag_update(&wav_path, full_fields()).unwrap();
        let stored = read_track_metadata(&wav_path).unwrap().cover.unwrap();
        assert_eq!((stored.mime_type.as_str(), stored.data.as_slice()), ("image/png", png.as_slice()));

        let missing = TagFields { cover: Some("/nowhere".into()), ..full_fields() };
        assert!(apply_tag_update(&wav_path, missing).is_err());

        let webp = b"RIFF\x04\0\0\0WEBP";
        std::fs::write(&cover, webp).unwrap();
        let fields = TagFields { cover: Some(cover.display().to_string()), ..full_fields() };
        apply_tag_update(&wav_path, fields).unwrap();
        let stored = read_track_metadata(&wav_path).unwrap().cover.unwrap();
        assert_eq!((stored.mime_type.as_str(), stored.data.as_slice()), ("image/webp", webp.as_slice()));

        apply_tag_update(&wav_path, TagFields { cover: Some(String::new()), ..full_fields() }).unwrap();
        let tags = read_track_metadata(&wav_path).unwrap();
        assert!(tags.cover.is_none());
        assert_eq!(tags.title, "Android Tag");
    }

    #[test]
    fn reads_what_android_does_not_find_in_wav_files() {
        let dir = tempdir().unwrap();
        let (wav_path, cover) = (sample_wav(&dir), dir.path().join("cover"));
        let read = || wav_tags(File::open(&wav_path).unwrap(), &cover);
        assert_eq!(read().unwrap(), [const { None }; 8]);
        assert!(!cover.exists());

        let picture = dir.path().join("picture");
        std::fs::write(&picture, b"\xff\xd8\xff a picture").unwrap();
        apply_tag_update(&wav_path, TagFields { cover: Some(picture.display().to_string()), ..full_fields() }).unwrap();
        let tags = ["Android Tag", "Onritsu Artist", "Onritsu Album", "Various", "Electronic", "2026", "7", "2"];
        assert_eq!(read().unwrap(), tags.map(|tag| Some(tag.to_string())));
        assert_eq!(std::fs::read(&cover).unwrap(), std::fs::read(&picture).unwrap());

        std::fs::write(&wav_path, "not audio").unwrap();
        assert_eq!(read(), None);
    }

    #[test]
    fn refuses_impossible_years_but_zero_clears() {
        let dir = tempdir().unwrap();
        let wav_path = sample_wav(&dir);
        apply_tag_update(&wav_path, full_fields()).unwrap();
        let year = |year| TagFields {
            year: Some(year),
            ..Default::default()
        };
        assert!(apply_tag_update(&wav_path, year(20_240)).unwrap_err().contains("1000"));
        assert_eq!(read_track_metadata(&wav_path).unwrap().year, Some(2026));
        apply_tag_update(&wav_path, year(0)).unwrap();
        assert_eq!(read_track_metadata(&wav_path).unwrap().year, None);
    }

    #[test]
    fn writes_and_reads_tags_through_ffi_helper() {
        let dir = tempdir().unwrap();
        let wav_path = sample_wav(&dir);

        apply_tag_update(&wav_path, full_fields()).unwrap();

        let meta = read_track_metadata(&wav_path).unwrap();
        assert_eq!(meta.title, "Android Tag");
        assert_eq!(meta.artist, "Onritsu Artist");
        assert_eq!(meta.album.as_deref(), Some("Onritsu Album"));
        assert_eq!(meta.album_artist.as_deref(), Some("Various"));
        assert_eq!(meta.genre.as_deref(), Some("Electronic"));
        assert_eq!(meta.year, Some(2026));
        assert_eq!(meta.track_number, Some(7));
        assert_eq!(meta.disc_number, Some(2));
    }

    #[test]
    fn empty_values_clear_fields_and_missing_values_keep_them() {
        let dir = tempdir().unwrap();
        let wav_path = sample_wav(&dir);
        apply_tag_update(&wav_path, full_fields()).unwrap();

        apply_tag_update(
            &wav_path,
            TagFields {
                album: Some(String::new()),
                album_artist: Some(String::new()),
                genre: Some(String::new()),
                year: Some(0),
                track_number: Some(0),
                disc_number: Some(0),
                ..Default::default()
            },
        )
        .unwrap();

        let meta = read_track_metadata(&wav_path).unwrap();
        assert_eq!(meta.title, "Android Tag");
        assert_eq!(meta.artist, "Onritsu Artist");
        assert_eq!(meta.album, None);
        assert_eq!(meta.album_artist, None);
        assert_eq!(meta.genre, None);
        assert_eq!(meta.year, None);
        assert_eq!(meta.track_number, None);
        assert_eq!(meta.disc_number, None);
    }

    #[test]
    fn clearing_one_number_keeps_the_others() {
        let dir = tempdir().unwrap();
        let wav_path = sample_wav(&dir);
        apply_tag_update(&wav_path, full_fields()).unwrap();

        apply_tag_update(
            &wav_path,
            TagFields {
                year: Some(0),
                track_number: Some(3),
                ..Default::default()
            },
        )
        .unwrap();

        let meta = read_track_metadata(&wav_path).unwrap();
        assert_eq!(meta.year, None);
        assert_eq!(meta.track_number, Some(3));
        assert_eq!(meta.disc_number, Some(2));
        assert_eq!(meta.album.as_deref(), Some("Onritsu Album"));
    }

    #[test]
    fn unreadable_file_reports_an_error() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("broken.flac");
        std::fs::write(&path, b"not audio").unwrap();
        assert!(apply_tag_update(&path, full_fields()).is_err());
        let webm = dir.path().join("song.webm");
        std::fs::write(&webm, b"not audio").unwrap();
        assert_eq!(
            apply_tag_update(&webm, full_fields()).unwrap_err(),
            "This format cannot hold tags"
        );
    }
}
