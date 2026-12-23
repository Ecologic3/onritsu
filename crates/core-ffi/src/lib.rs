use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use lofty::config::WriteOptions;
use lofty::file::TaggedFileExt;
use lofty::probe::Probe;
use lofty::tag::{Accessor, TagExt};
use onritsu_core::{TagUpdate, write_track_tags};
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
}

pub fn apply_tag_update(path: &Path, fields: TagFields) -> Result<(), String> {
    let clear_year = fields.year == Some(0);
    let clear_track = fields.track_number == Some(0);
    let clear_disc = fields.disc_number == Some(0);
    let update = TagUpdate {
        title: fields.title.filter(|s| !s.trim().is_empty()),
        artist: fields.artist.filter(|s| !s.trim().is_empty()),
        album: fields.album,
        album_artist: fields.album_artist,
        genre: fields.genre,
        year: fields.year.filter(|v| *v > 0),
        track_number: fields.track_number.filter(|v| *v > 0),
        disc_number: fields.disc_number.filter(|v| *v > 0),
        ..Default::default()
    };
    write_track_tags(path, &update).map_err(|e| e.to_string())?;
    if clear_year || clear_track || clear_disc {
        clear_number_fields(path, clear_year, clear_track, clear_disc)
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

fn clear_number_fields(
    path: &Path,
    year: bool,
    track: bool,
    disc: bool,
) -> Result<(), lofty::error::LoftyError> {
    let mut tagged_file = Probe::open(path)?.read()?;
    let Some(tag) = tagged_file.primary_tag_mut() else {
        return Ok(());
    };
    if year {
        tag.remove_year();
    }
    if track {
        tag.remove_track();
        tag.remove_track_total();
    }
    if disc {
        tag.remove_disk();
        tag.remove_disk_total();
    }
    tag.save_to_path(path, WriteOptions::default())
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
        }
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
    }
}
