use crate::mp4::{audio_offset_tables, media_data};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufReader, Read, Seek, SeekFrom};
use std::path::Path;

const COMMENT_PACKET: usize = 1;

/// Hash of the encoded audio in a file, without its tags. Two files with the same digest play the
/// same. Fails when the container holds no audio data or is cut off inside its structure.
pub fn audio_digest(path: &Path) -> io::Result<[u8; 32]> {
    let file = File::open(path)?;
    let len = file.metadata()?.len();
    let mut reader = BufReader::with_capacity(64 * 1024, file);
    let mut hasher = Sha256::new();

    let start = skip_id3v2(&mut reader, len)?;
    reader.seek(SeekFrom::Start(start))?;
    let mut magic = [0u8; 12];
    let read = read_up_to(&mut reader, &mut magic)?;
    let magic = &magic[..read];
    if magic.starts_with(b"fLaC") {
        hash_flac(&mut reader, start + 4, len, &mut hasher)?;
    } else if magic.starts_with(b"OggS") {
        hash_ogg(&mut reader, start, len, &mut hasher)?;
    } else if magic.starts_with(b"RIFF") && magic.get(8..12) == Some(b"WAVE") {
        hash_wav(&mut reader, start + 12, len, &mut hasher)?;
    } else if magic.get(4..8) == Some(b"ftyp") {
        hash_mp4(&mut reader, len, &mut hasher)?;
    } else {
        // MP3 and raw AAC: tags are written in front of the frames only.
        if start >= len {
            return Err(no_audio());
        }
        hash_range(&mut reader, start, len, &mut hasher)?;
    }
    Ok(hasher.finalize().into())
}

/// Whether the file is Ogg, also when an ID3v2 tag was put in front of it.
pub fn is_ogg(path: &Path) -> io::Result<bool> {
    let mut file = File::open(path)?;
    let len = file.metadata()?.len();
    let start = skip_id3v2(&mut file, len)?;
    file.seek(SeekFrom::Start(start))?;
    let mut magic = [0u8; 4];
    Ok(read_up_to(&mut file, &mut magic)? == magic.len() && &magic == b"OggS")
}

fn no_audio() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "no audio data found")
}

fn read_up_to<R: Read>(reader: &mut R, buf: &mut [u8]) -> io::Result<usize> {
    let mut filled = 0;
    while filled < buf.len() {
        match reader.read(&mut buf[filled..])? {
            0 => break,
            n => filled += n,
        }
    }
    Ok(filled)
}

fn hash_range<R: Read + Seek>(reader: &mut R, start: u64, end: u64, hasher: &mut Sha256) -> io::Result<()> {
    reader.seek(SeekFrom::Start(start))?;
    let mut left = end.saturating_sub(start);
    let mut buf = vec![0u8; 64 * 1024];
    while left > 0 {
        let want = usize::try_from(left).unwrap_or(usize::MAX).min(buf.len());
        reader.read_exact(&mut buf[..want])?;
        hasher.update(&buf[..want]);
        left -= want as u64;
    }
    Ok(())
}

/// Position after the ID3v2 tags at the start of the file.
fn skip_id3v2<R: Read + Seek>(reader: &mut R, len: u64) -> io::Result<u64> {
    let mut pos = 0;
    loop {
        reader.seek(SeekFrom::Start(pos))?;
        let mut header = [0u8; 10];
        if read_up_to(reader, &mut header)? < header.len() || &header[..3] != b"ID3" {
            return Ok(pos);
        }
        let size = header[6..10].iter().fold(0u64, |size, b| size << 7 | u64::from(b & 0x7f));
        let footer = if header[5] & 0x10 != 0 { 10 } else { 0 };
        pos = (pos + 10 + size + footer).min(len);
    }
}

fn hash_flac<R: Read + Seek>(reader: &mut R, start: u64, len: u64, hasher: &mut Sha256) -> io::Result<()> {
    let mut pos = start;
    loop {
        reader.seek(SeekFrom::Start(pos))?;
        let mut header = [0u8; 4];
        reader.read_exact(&mut header)?;
        let end = pos + 4 + u64::from(u32::from_be_bytes([0, header[1], header[2], header[3]]));
        if header[0] & 0x7f == 0 {
            hash_range(reader, pos + 4, end, hasher)?;
        }
        pos = end;
        if header[0] & 0x80 != 0 {
            break;
        }
    }
    if pos >= len {
        return Err(no_audio());
    }
    hash_range(reader, pos, len, hasher)
}

/// Pages are numbered and split anew when a tag grows, so the packets count and not the pages.
fn hash_ogg<R: Read + Seek>(reader: &mut R, start: u64, len: u64, hasher: &mut Sha256) -> io::Result<()> {
    reader.seek(SeekFrom::Start(start))?;
    let mut packets: HashMap<[u8; 4], usize> = HashMap::new();
    let mut pos = start;
    let mut has_audio = false;
    while pos < len {
        let mut header = [0u8; 27];
        if read_up_to(reader, &mut header)? < header.len() || &header[..4] != b"OggS" {
            // Trailing bytes that are no page belong to the file as they are.
            return hash_range(reader, pos, len, hasher);
        }
        let mut sizes = [0u8; 255];
        let sizes = &mut sizes[..usize::from(header[26])];
        reader.read_exact(sizes)?;
        let serial = [header[14], header[15], header[16], header[17]];
        let packet = packets.entry(serial).or_default();
        if header[5] & 0x02 != 0 {
            *packet = 0;
        }
        let granule = &header[6..14];
        if granule != [0; 8] && granule != [0xff; 8] {
            hasher.update(granule);
        }
        let mut payload = [0u8; 255];
        for size in sizes.iter() {
            let payload = &mut payload[..usize::from(*size)];
            reader.read_exact(payload)?;
            if *packet != COMMENT_PACKET {
                hasher.update([*size]);
                hasher.update(&*payload);
                has_audio |= *packet > COMMENT_PACKET;
            }
            if *size < 255 {
                *packet += 1;
            }
        }
        pos += 27 + sizes.iter().map(|s| 1 + u64::from(*s)).sum::<u64>();
    }
    if has_audio { Ok(()) } else { Err(no_audio()) }
}

fn hash_wav<R: Read + Seek>(reader: &mut R, start: u64, len: u64, hasher: &mut Sha256) -> io::Result<()> {
    let mut pos = start;
    let mut has_audio = false;
    while pos + 8 <= len {
        reader.seek(SeekFrom::Start(pos))?;
        let mut header = [0u8; 8];
        reader.read_exact(&mut header)?;
        let size = u64::from(u32::from_le_bytes([header[4], header[5], header[6], header[7]]));
        let end = (pos + 8 + size).min(len);
        if matches!(&header[..4], b"fmt " | b"data") {
            hasher.update(header);
            hash_range(reader, pos + 8, end, hasher)?;
            has_audio |= &header[..4] == b"data";
        }
        pos = end + (size & 1);
    }
    if has_audio { Ok(()) } else { Err(no_audio()) }
}

/// The media data, and where in it the chunks of every track start.
fn hash_mp4<R: Read + Seek>(reader: &mut R, len: u64, hasher: &mut Sha256) -> io::Result<()> {
    let media = media_data(reader, len)?;
    if media.is_empty() {
        return Err(no_audio());
    }
    for (start, end) in &media {
        hash_range(reader, *start, *end, hasher)?;
    }
    for table in audio_offset_tables(reader, len)? {
        for offset in table {
            let (index, from) = media
                .iter()
                .enumerate()
                .find(|(_, (start, end))| (*start..*end).contains(&offset))
                .map_or((u64::MAX, offset), |(i, (start, _))| (i as u64, offset - start));
            hasher.update(index.to_be_bytes());
            hasher.update(from.to_be_bytes());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(name: &str) -> std::path::PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
    }

    #[test]
    fn digest_changes_with_the_audio_of_every_format() {
        let dir = tempfile::tempdir().unwrap();
        for name in ["tagged.mp3", "tagged.flac", "audio.mp4", "opus_in.ogg", "vorbis.ogg", "flac_in.oga", "riff_info.wav", "adts.aac"] {
            let bytes = std::fs::read(fixture(name)).unwrap();
            let digest = audio_digest(&fixture(name)).unwrap();
            let path = dir.path().join(name);

            let mut damaged = bytes.clone();
            let at = match name {
                "audio.mp4" => bytes.windows(4).position(|w| w == b"mdat").unwrap() + 40,
                "riff_info.wav" => bytes.windows(4).position(|w| w == b"data").unwrap() + 20,
                _ => bytes.len() - 20,
            };
            damaged[at] ^= 0xff;
            std::fs::write(&path, &damaged).unwrap();
            assert_ne!(audio_digest(&path).unwrap(), digest, "{name}");
        }
    }

    #[test]
    fn files_without_audio_have_no_digest() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("x");
        for bytes in [&b""[..], b"fLaC\x80\0\0\0", b"RIFF\x04\0\0\0WAVE", b"\0\0\0\x08ftyp\0\0\0\x08free"] {
            std::fs::write(&path, bytes).unwrap();
            assert!(audio_digest(&path).is_err(), "{bytes:?}");
        }
    }
}
