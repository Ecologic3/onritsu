use std::fs::File;
use std::io::{self, BufReader, Read, Seek, SeekFrom};
use std::path::Path;

/// Reports whether an MP4 container has a video track, by walking `moov/trak/mdia/hdlr`.
pub fn has_video_track(path: &Path) -> io::Result<bool> {
    let file = File::open(path)?;
    let len = file.metadata()?.len();
    find_video(&mut BufReader::new(file), 0, len, 0)
}

fn find_video<R: Read + Seek>(reader: &mut R, start: u64, end: u64, depth: u8) -> io::Result<bool> {
    let mut pos = start;
    while pos + 8 <= end {
        reader.seek(SeekFrom::Start(pos))?;
        let mut header = [0u8; 8];
        reader.read_exact(&mut header)?;
        let mut size = u64::from(u32::from_be_bytes([header[0], header[1], header[2], header[3]]));
        let mut header_len = 8;
        if size == 1 {
            let mut large = [0u8; 8];
            if pos + 16 > end {
                break;
            }
            reader.read_exact(&mut large)?;
            size = u64::from_be_bytes(large);
            header_len = 16;
        } else if size == 0 {
            size = end - pos;
        }
        let Some(next) = pos.checked_add(size).filter(|n| size >= header_len && *n <= end) else {
            break;
        };
        let body = pos + header_len;
        match &header[4..8] {
            b"moov" if depth == 0 && find_video(reader, body, next, 1)? => return Ok(true),
            b"trak" if depth == 1 && find_video(reader, body, next, 2)? => return Ok(true),
            b"mdia" if depth == 2 && find_video(reader, body, next, 3)? => return Ok(true),
            b"hdlr" if depth == 3 && body + 12 <= next => {
                let mut handler = [0u8; 4];
                reader.seek(SeekFrom::Start(body + 8))?;
                reader.read_exact(&mut handler)?;
                return Ok(&handler == b"vide");
            }
            _ => {}
        }
        pos = next;
    }
    Ok(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(name: &str) -> std::path::PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
    }

    #[test]
    fn tells_video_from_audio_only_containers() {
        assert!(has_video_track(&fixture("video.mp4")).unwrap());
        assert!(!has_video_track(&fixture("audio.mp4")).unwrap());
    }

    #[test]
    fn survives_garbage_and_truncated_boxes() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("x.mp4");
        for bytes in [
            Vec::new(),
            b"not an mp4 at all".to_vec(),
            [&u32::MAX.to_be_bytes()[..], b"moov"].concat(),
            [&1u32.to_be_bytes()[..], b"moov", &u64::MAX.to_be_bytes()[..]].concat(),
            [&0u32.to_be_bytes()[..], b"moov", &[0u8; 64][..]].concat(),
        ] {
            std::fs::write(&path, bytes).unwrap();
            assert!(!has_video_track(&path).unwrap());
        }
    }
}
