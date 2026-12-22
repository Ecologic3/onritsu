use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use onritsu_core::{TagUpdate, write_track_tags};
use std::path::Path;

pub fn apply_tag_update(
    path: &Path,
    title: Option<String>,
    artist: Option<String>,
    album: Option<String>,
    year: Option<u32>,
    genre: Option<String>,
) -> Result<(), String> {
    let update = TagUpdate {
        title,
        artist,
        album,
        year,
        genre,
        ..Default::default()
    };
    write_track_tags(path, &update).map_err(|e| e.to_string())
}

fn read_opt_jstring(env: &mut JNIEnv<'_>, s: JString<'_>) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(&s).ok().map(Into::into)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_onritsu_android_data_local_CoreTagBridge_nativeWriteTags<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    title: JString<'local>,
    artist: JString<'local>,
    album: JString<'local>,
    year: jint,
    genre: JString<'local>,
) -> jstring {
    let Some(path_str) = read_opt_jstring(&mut env, path) else {
        return env
            .new_string("path must not be null")
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut());
    };

    let title_opt = read_opt_jstring(&mut env, title);
    let artist_opt = read_opt_jstring(&mut env, artist);
    let album_opt = read_opt_jstring(&mut env, album);
    let genre_opt = read_opt_jstring(&mut env, genre);
    let year_opt = if year >= 0 { Some(year as u32) } else { None };

    match apply_tag_update(
        Path::new(&path_str),
        title_opt,
        artist_opt,
        album_opt,
        year_opt,
        genre_opt,
    ) {
        Ok(()) => std::ptr::null_mut(),
        Err(err) => env
            .new_string(err)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use onritsu_core::read_track_metadata;
    use tempfile::tempdir;

    #[test]
    fn writes_and_reads_tags_through_ffi_helper() {
        let dir = tempdir().unwrap();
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

        apply_tag_update(
            &wav_path,
            Some("Android Tag".into()),
            Some("Onritsu Artist".into()),
            Some("Onritsu Album".into()),
            Some(2026),
            Some("Electronic".into()),
        )
        .unwrap();

        let meta = read_track_metadata(&wav_path).unwrap();
        assert_eq!(meta.title, "Android Tag");
        assert_eq!(meta.artist, "Onritsu Artist");
    }
}
