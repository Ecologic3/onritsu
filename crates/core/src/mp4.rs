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

/// Properties of an MP4 file that keep the tag library from editing it.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Mp4Obstacles {
    /// The audio is spread over `moof` fragments, whose offsets the tag library does not move.
    pub fragmented: bool,
    /// Tags in the `mdta` style of QuickTime. The tag library would replace them all.
    pub mdta_tags: bool,
}

/// Position of a box: its type, and the start and end of its content.
type Mp4Box = ([u8; 4], u64, u64);

/// The boxes between `start` and `end`, up to the first one that is damaged.
fn read_boxes<R: Read + Seek>(reader: &mut R, start: u64, end: u64) -> io::Result<Vec<Mp4Box>> {
    let mut boxes = Vec::new();
    let mut pos = start;
    while pos + 8 <= end {
        reader.seek(SeekFrom::Start(pos))?;
        let mut header = [0u8; 8];
        reader.read_exact(&mut header)?;
        let mut size = u64::from(u32::from_be_bytes([header[0], header[1], header[2], header[3]]));
        let mut header_len = 8;
        if size == 1 && pos + 16 <= end {
            let mut large = [0u8; 8];
            reader.read_exact(&mut large)?;
            size = u64::from_be_bytes(large);
            header_len = 16;
        } else if size == 0 {
            size = end - pos;
        }
        let Some(next) = pos.checked_add(size).filter(|n| size >= header_len && *n <= end) else {
            break;
        };
        boxes.push(([header[4], header[5], header[6], header[7]], pos + header_len, next));
        pos = next;
    }
    Ok(boxes)
}

/// All boxes at `path`, such as `moov/udta/meta`.
fn find_boxes<R: Read + Seek>(reader: &mut R, len: u64, path: &[&[u8; 4]]) -> io::Result<Vec<(u64, u64)>> {
    let mut found = vec![(0, len)];
    for kind in path {
        let mut inner = Vec::new();
        for (start, end) in found {
            let boxes = read_boxes(reader, start, end)?;
            inner.extend(boxes.into_iter().filter(|(k, ..)| k == *kind).map(|(_, s, e)| (s, e)));
        }
        found = inner;
    }
    Ok(found)
}

pub fn edit_obstacles(path: &Path) -> io::Result<Mp4Obstacles> {
    let file = File::open(path)?;
    let len = file.metadata()?.len();
    let reader = &mut BufReader::new(file);
    let fragmented = !find_boxes(reader, len, &[b"moof"])?.is_empty()
        || !find_boxes(reader, len, &[b"moov", b"mvex"])?.is_empty();

    let mut mdta_tags = false;
    let mut metas = find_boxes(reader, len, &[b"moov", b"meta"])?;
    metas.extend(find_boxes(reader, len, &[b"moov", b"udta", b"meta"])?);
    for (start, end) in metas {
        // MP4 puts a version in front of the content, QuickTime does not.
        for start in [start, start + 4] {
            for (_, body, _) in read_boxes(reader, start, end)?.iter().filter(|b| &b.0 == b"hdlr" && b.2 - b.1 >= 12) {
                let mut handler = [0u8; 4];
                reader.seek(SeekFrom::Start(body + 8))?;
                reader.read_exact(&mut handler)?;
                mdta_tags |= &handler == b"mdta";
            }
        }
    }
    Ok(Mp4Obstacles { fragmented, mdta_tags })
}

/// Start and end of the media data.
pub fn media_data<R: Read + Seek>(reader: &mut R, len: u64) -> io::Result<Vec<(u64, u64)>> {
    Ok(find_boxes(reader, len, &[b"mdat"])?.into_iter().filter(|(start, end)| end > start).collect())
}

/// The chunk offsets of every track, as positions in the file.
pub fn audio_offset_tables<R: Read + Seek>(reader: &mut R, len: u64) -> io::Result<Vec<Vec<u64>>> {
    let mut tables = Vec::new();
    for (kind, width) in [(b"stco", 4), (b"co64", 8)] {
        for (start, end) in find_boxes(reader, len, &[b"moov", b"trak", b"mdia", b"minf", b"stbl", kind])? {
            // Version and flags, then the number of entries.
            let mut entries = vec![0u8; usize::try_from(end.saturating_sub(start + 8)).unwrap_or(0)];
            reader.seek(SeekFrom::Start(start + 8))?;
            reader.read_exact(&mut entries)?;
            let offset = |bytes: &[u8]| bytes.iter().fold(0u64, |n, b| n << 8 | u64::from(*b));
            tables.push(entries.chunks_exact(width).map(offset).collect());
        }
    }
    Ok(tables)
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
    fn finds_what_keeps_a_file_from_being_edited() {
        let obstacles = |name| edit_obstacles(&fixture(name)).unwrap();
        assert_eq!(obstacles("audio.mp4"), Mp4Obstacles::default());
        assert!(obstacles("fragmented.m4a").fragmented);
        assert_eq!(obstacles("mdta_tags.m4a"), Mp4Obstacles { fragmented: false, mdta_tags: true });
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
            assert!(!edit_obstacles(&path).unwrap().mdta_tags);
        }
    }
}
