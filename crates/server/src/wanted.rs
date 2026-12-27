//! Songs that came with the data of another service and are in no library of their user yet. Each
//! keeps its places in playlists, its favorite and its plays here until it turns up.
//!
//! The Android app compares names the same way in `SongMatcher.kt`, and
//! `web/src/lib/wanted.vectors.json` keeps the two alike: change all three.

use crate::auth::hash_token;
use crate::db::Database;
use crate::library::now_unix;
use crate::routes::playlists::{VISIBLE, insert_playlist};
use crate::routes::stats::{clamp_play, is_possible_start};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use unicode_normalization::UnicodeNormalization;
use uuid::Uuid;

/// Longest name of a playlist.
const MAX_PLAYLIST_NAME: usize = 120;

const BETWEEN_ARTISTS: [char; 11] = [',', ';', '/', '&', '+', '×', '、', '(', ')', '[', ']'];
const WORDS_BETWEEN_ARTISTS: [&str; 10] =
    [" feat.", " ft.", " vs.", " feat ", " ft ", " vs ", " featuring ", " with ", " and ", " x "];
const FEATURING: [&str; 5] = ["feat. ", "feat ", "ft. ", "ft ", "featuring "];
/// What a title can say about the same recording.
const VERSIONS: [&str; 14] = [
    "album version",
    "bonus track",
    "explicit",
    "explicit version",
    "lp version",
    "lyric video",
    "lyrics",
    "official audio",
    "official lyric video",
    "official music video",
    "official video",
    "original mix",
    "original version",
    "single version",
];
const BESIDE_REMASTER: [&str; 9] =
    ["album", "digital", "digitally", "edition", "in", "original", "single", "the", "version"];

/// One spelling for text that differs in case, width or accents.
fn fold(text: &str) -> String {
    let lower = text.nfkc().collect::<String>().to_lowercase();
    // The marks of Latin, Greek and Cyrillic letters. Those of Japanese ones make other letters.
    lower.nfd().filter(|c| !('\u{300}'..='\u{36f}').contains(c)).nfc().collect()
}

/// Letters and digits only, or all of a name that has neither.
fn key(folded: &str) -> String {
    let letters: String = folded.chars().filter(|c| c.is_alphanumeric()).collect();
    if letters.is_empty() { folded.trim().to_string() } else { letters }
}

fn name_key(name: &str) -> String {
    key(&fold(name))
}

/// "feat. X", "Remastered 2011" or "Album Version", but not "Live" or "Remix", which are other recordings.
fn is_addition(text: &str) -> bool {
    let text = text.trim();
    if text.starts_with("with ") || FEATURING.iter().any(|word| text.starts_with(word)) {
        return true;
    }
    let words: Vec<&str> = text.split(|c: char| !c.is_alphanumeric()).filter(|word| !word.is_empty()).collect();
    let is_remaster = |word: &&str| word.starts_with("remaster");
    let is_beside = |word: &&str| word.bytes().all(|b| b.is_ascii_digit()) || BESIDE_REMASTER.contains(word);
    VERSIONS.contains(&words.join(" ").as_str())
        || words.iter().any(is_remaster) && words.iter().all(|word| is_remaster(word) || is_beside(word))
}

/// The key of a title without its additions.
fn plain_title_key(title: &str) -> String {
    let title = fold(title);
    let mut text = String::new();
    let mut rest = title.as_str();
    while let Some(open) = rest.find(['(', '[']) {
        let end = if rest[open..].starts_with('(') { ')' } else { ']' };
        let Some(close) = rest[open..].find(end).map(|at| open + at) else { break };
        text.push_str(if is_addition(&rest[open + 1..close]) { &rest[..open] } else { &rest[..=close] });
        rest = &rest[close + 1..];
    }
    text.push_str(rest);
    while let Some((before, after)) = text.rsplit_once(" - ")
        && is_addition(after)
    {
        text.truncate(before.len());
    }
    // "Song feat. X (Live)"
    if let Some(from) = FEATURING.iter().filter_map(|word| text.find(&format!(" {word}"))).min() {
        let to = [" (", " [", " - "].iter().filter_map(|next| text[from..].find(next)).min();
        text.replace_range(from..to.map_or(text.len(), |to| from + to), "");
    }
    if text.trim().is_empty() { key(&title) } else { key(&text) }
}

/// The names in "A, B & C feat. D", each without a "The" in front.
fn artist_keys(name: &str) -> Vec<String> {
    let folded = fold(name);
    let mut text = format!(" {} ", folded.replace(BETWEEN_ARTISTS, " \n "));
    for word in WORDS_BETWEEN_ARTISTS {
        text = text.replace(word, " \n ");
    }
    let names: Vec<String> = text
        .split('\n')
        .map(|name| name.trim().strip_prefix("the ").unwrap_or(name.trim()))
        .filter(|name| name.contains(char::is_alphanumeric))
        .map(key)
        .collect();
    if names.is_empty() && !folded.trim().is_empty() { vec![key(&folded)] } else { names }
}

/// `part` stands in `names`, however the two are divided.
fn holds(names: &[String], part: &[String]) -> bool {
    let part = part.concat();
    !part.is_empty() && (0..names.len()).any(|from| (from..names.len()).any(|to| names[from..=to].concat() == part))
}

/// A song as another service names it.
#[derive(Clone, Debug, Deserialize)]
pub struct SongName(pub String, pub String, #[serde(default)] pub Option<String>);

impl SongName {
    /// Tells it from the other songs of its user.
    fn key(&self) -> String {
        format!("{}\n{}", name_key(&self.1), name_key(&self.0))
    }
}

struct Candidate {
    id: String,
    duration_ms: i64,
    artists: Vec<Vec<String>>,
    album: String,
}

/// Finds songs by their names.
#[derive(Default)]
struct Matcher {
    tracks: Vec<Candidate>,
    /// Places in `tracks` by the key of the title.
    by_title: HashMap<String, Vec<usize>>,
    /// The same without what may differ between two names of one recording.
    by_plain_title: HashMap<String, Vec<usize>>,
}

impl Matcher {
    fn add(&mut self, id: String, duration_ms: i64, name: &SongName, album_artist: Option<&str>) {
        let SongName(title, artist, album) = name;
        let artists = [Some(artist.as_str()), album_artist].into_iter().flatten().filter(|a| *a != "Unknown Artist");
        let at = self.tracks.len();
        self.by_title.entry(name_key(title)).or_default().push(at);
        self.by_plain_title.entry(plain_title_key(title)).or_default().push(at);
        self.tracks.push(Candidate {
            id,
            duration_ms,
            artists: artists.map(artist_keys).collect(),
            album: name_key(album.as_deref().unwrap_or_default()),
        });
    }

    /// The songs this user can play, all of them or those of one library or with one id.
    fn load(c: &Connection, user_id: &str, only: Option<&str>) -> rusqlite::Result<Self> {
        let mut found = Self::default();
        let mut stmt = c.prepare(&format!(
            "SELECT t.id, t.duration_ms, t.title, t.artist, t.album, t.album_artist
             FROM tracks t JOIN libraries l ON l.id = t.library_id
             WHERE {VISIBLE} AND (?2 IS NULL OR ?2 IN (t.library_id, t.id))
             ORDER BY t.created_at, t.id"
        ))?;
        let mut rows = stmt.query(params![user_id, only])?;
        while let Some(r) = rows.next()? {
            let album_artist: Option<String> = r.get(5)?;
            found.add(r.get(0)?, r.get(1)?, &SongName(r.get(2)?, r.get(3)?, r.get(4)?), album_artist.as_deref());
        }
        Ok(found)
    }

    /// The same title counts more than one that only names the same recording, and then the album.
    fn find(&self, SongName(title, artist, album): &SongName) -> Option<&Candidate> {
        let artist = artist_keys(artist);
        let album = name_key(album.as_deref().unwrap_or_default());
        let of_artist = |places: &Vec<usize>| {
            let same: Vec<&Candidate> = places
                .iter()
                .map(|at| &self.tracks[*at])
                .filter(|t| t.artists.iter().any(|names| holds(names, &artist) || holds(&artist, names)))
                .collect();
            same.iter().find(|t| !album.is_empty() && t.album == album).or(same.first()).copied()
        };
        self.by_title
            .get(&name_key(title))
            .and_then(of_artist)
            .or_else(|| self.by_plain_title.get(&plain_title_key(title)).and_then(of_artist))
    }
}

#[derive(Deserialize)]
pub struct ImportedPlaylist {
    pub name: String,
    pub songs: Vec<usize>,
}

/// What an app read from the files of another service. Playlists, favorites and plays name a song by
/// its place in `songs`.
#[derive(Deserialize)]
pub struct Imported {
    pub songs: Vec<SongName>,
    #[serde(default)]
    pub playlists: Vec<ImportedPlaylist>,
    /// The newest first.
    #[serde(default)]
    pub favorites: Vec<usize>,
    /// The song, when it ended in Unix seconds, for how many milliseconds it was heard and how it
    /// ended: 0 for unknown, 1 for played to the end, 2 for skipped.
    #[serde(default)]
    pub plays: Vec<(usize, i64, i64, u8)>,
}

/// How many of the imported ones are of songs in the library.
#[derive(Debug, Default, PartialEq, Serialize)]
pub struct Matched {
    pub matched: usize,
    pub total: usize,
}

impl Matched {
    fn count(&mut self, is_matched: bool) {
        self.total += 1;
        self.matched += usize::from(is_matched);
    }
}

#[derive(Debug, Default, PartialEq, Serialize)]
pub struct ImportReport {
    pub playlists: usize,
    /// Those in playlists and favorites.
    pub songs: Matched,
    pub plays: Matched,
}

enum Place {
    Track { id: String, duration_ms: i64 },
    Wanted(String),
}

struct Target {
    title_key: String,
    place: Place,
}

impl Target {
    fn is_matched(&self) -> bool {
        matches!(self.place, Place::Track { .. })
    }
}

/// Where each imported song is.
struct Targets<'a> {
    c: &'a Connection,
    user_id: &'a str,
    songs: &'a [SongName],
    matcher: Matcher,
    found: HashMap<usize, Option<Target>>,
}

impl Targets<'_> {
    /// `None` for a song without a name.
    fn of(&mut self, song: usize) -> rusqlite::Result<Option<&Target>> {
        if !self.found.contains_key(&song) {
            let target = match self.songs.get(song) {
                Some(name) if !name.0.trim().is_empty() && !name.1.trim().is_empty() => Some(self.look_up(name)?),
                _ => None,
            };
            self.found.insert(song, target);
        }
        Ok(self.found[&song].as_ref())
    }

    fn look_up(&self, name: &SongName) -> rusqlite::Result<Target> {
        let title_key = name_key(&name.0);
        if let Some(track) = self.matcher.find(name) {
            return Ok(Target { title_key, place: Place::Track { id: track.id.clone(), duration_ms: track.duration_ms } });
        }
        let SongName(title, artist, album) = name;
        self.c.execute(
            "INSERT OR IGNORE INTO wanted_songs (id, user_id, song_key, title, artist, album) VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            params![Uuid::now_v7().to_string(), self.user_id, name.key(), title.trim(), artist.trim(), album],
        )?;
        let id = self.c.query_row(
            "SELECT id FROM wanted_songs WHERE user_id = ?1 AND song_key = ?2",
            params![self.user_id, name.key()],
            |r| r.get(0),
        )?;
        Ok(Target { title_key, place: Place::Wanted(id) })
    }
}

/// The place behind the last entry of a playlist, also behind the songs that are missing in it.
pub(crate) fn next_position(c: &Connection, playlist_id: &str) -> rusqlite::Result<i64> {
    c.query_row(
        "SELECT COALESCE(MAX(position), -1) + 1 FROM (
             SELECT position FROM playlist_tracks WHERE playlist_id = ?1
             UNION ALL SELECT position FROM wanted_entries WHERE playlist_id = ?1)",
        params![playlist_id],
        |r| r.get(0),
    )
}

/// Takes in everything or nothing. The same data again only adds what is new in it.
pub fn import(db: &Database, user_id: &str, data: &Imported) -> rusqlite::Result<ImportReport> {
    let now = now_unix();
    db.with_tx(|tx| {
        let matcher = Matcher::load(tx, user_id, None)?;
        let mut targets = Targets { c: tx, user_id, songs: &data.songs, matcher, found: HashMap::new() };
        let mut report = ImportReport::default();
        let mut songs = Matched::default();
        let mut listed = vec![false; data.songs.len()];
        let mut count = |song: usize, target: &Target| {
            if !std::mem::replace(&mut listed[song], true) {
                songs.count(target.is_matched());
            }
        };

        let mut names: HashMap<String, usize> = HashMap::new();
        for playlist in &data.playlists {
            let name: String = playlist.name.trim().chars().take(MAX_PLAYLIST_NAME).collect();
            if name.is_empty() || playlist.songs.is_empty() {
                continue;
            }
            let nth = names.entry(name.clone()).or_default();
            *nth += 1;
            // Always the same, also after it was renamed here.
            let id = hash_token(&format!("imported-playlist\0{user_id}\0{name}\0{nth}"))[..32].to_string();
            let is_known: Option<i64> =
                tx.query_row("SELECT 1 FROM playlists WHERE id = ?1", params![id], |r| r.get(0)).optional()?;
            if is_known.is_none() {
                insert_playlist(tx, &id, user_id, &name, now)?;
            }
            let mut position = next_position(tx, &id)?;
            for song in &playlist.songs {
                let Some(target) = targets.of(*song)? else { continue };
                count(*song, target);
                position += match &target.place {
                    Place::Track { id: track, .. } => tx.execute(
                        "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at) VALUES (?1, ?2, ?3, ?4)",
                        params![id, track, position, now],
                    )?,
                    Place::Wanted(wanted) => tx.execute(
                        "INSERT OR IGNORE INTO wanted_entries (playlist_id, wanted_id, position) VALUES (?1, ?2, ?3)",
                        params![id, wanted, position],
                    )?,
                } as i64;
            }
            tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
            report.playlists += 1;
        }

        for (i, song) in data.favorites.iter().enumerate() {
            let Some(target) = targets.of(*song)? else { continue };
            count(*song, target);
            let since = now - i as i64;
            match &target.place {
                Place::Track { id, .. } => tx.execute(
                    "INSERT OR IGNORE INTO favorites (user_id, track_id, created_at) VALUES (?1, ?2, ?3)",
                    params![user_id, id, since],
                )?,
                Place::Wanted(id) => tx.execute(
                    "UPDATE wanted_songs SET favorited_at = COALESCE(favorited_at, ?1) WHERE id = ?2",
                    params![since, id],
                )?,
            };
        }

        report.songs = songs;

        let mut to_history = tx.prepare(ADD_PLAY)?;
        let mut to_wanted = tx.prepare(
            "INSERT INTO wanted_plays (id, wanted_id, started_at, listened_ms, how_it_ended) VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT (id) DO UPDATE SET how_it_ended = excluded.how_it_ended WHERE excluded.how_it_ended <> 0",
        )?;
        let mut seen = HashSet::new();
        for (song, ended_at, listened_ms, how_it_ended) in &data.plays {
            let started_at = ended_at.saturating_sub(listened_ms / 1000);
            if *listened_ms <= 0 || !is_possible_start(started_at, now) {
                continue;
            }
            let Some(target) = targets.of(*song)? else { continue };
            // One service can have two lists of the same plays, one of them without seconds and with
            // other names of artists.
            let what = format!("imported-play\0{user_id}\0{}\0{}", target.title_key, ended_at / 60);
            let id = hash_token(&what)[..32].to_string();
            match &target.place {
                Place::Track { id: track, duration_ms } => {
                    let (started_at, listened_ms, _) = clamp_play(now, started_at, *listened_ms, *duration_ms, *duration_ms);
                    to_history.execute(params![id, user_id, track, started_at, listened_ms, duration_ms, how_it_ended])?
                }
                Place::Wanted(wanted) => to_wanted.execute(params![id, wanted, started_at, listened_ms, how_it_ended])?,
            };
            if seen.insert(id) {
                report.plays.count(target.is_matched());
            }
        }
        Ok(report)
    })
}

/// Where nobody knows how a play ended, nearly all of the song is a completed one and less than half a
/// minute a skipped one. A list that knows it corrects one that does not.
const ADD_PLAY: &str = "INSERT INTO play_events
         (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)
     SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7 = 1 OR (?7 = 0 AND is_whole), ?7 = 2 OR (?7 = 0 AND NOT is_whole AND ?5 < 30000), 'import'
     FROM (SELECT ?6 > 0 AND ?5 >= ?6 * 9 / 10 AS is_whole) WHERE true
     ON CONFLICT (id) DO UPDATE SET completed = excluded.completed, skipped = excluded.skipped WHERE ?7 <> 0";

/// A wanted song as the apps show it.
#[derive(Debug, Serialize)]
pub struct WantedSong {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: Option<String>,
    pub is_favorite: bool,
    /// Without the skipped ones.
    pub plays: i64,
}

/// Those of one playlist in its order, or all that are favorites or in a playlist, the most played first.
pub fn list(c: &Connection, user_id: &str, playlist_id: Option<&str>) -> rusqlite::Result<Vec<WantedSong>> {
    c.prepare(
        "SELECT w.id, w.title, w.artist, w.album, w.favorited_at IS NOT NULL,
                (SELECT COUNT(*) FROM wanted_plays wp WHERE wp.wanted_id = w.id
                   AND NOT (wp.how_it_ended = 2 OR (wp.how_it_ended = 0 AND wp.listened_ms < 30000))) AS plays
         FROM wanted_songs w
         LEFT JOIN wanted_entries e ON e.wanted_id = w.id AND e.playlist_id = ?2
         WHERE w.user_id = ?1 AND CASE WHEN ?2 IS NULL
             THEN w.favorited_at IS NOT NULL OR EXISTS (SELECT 1 FROM wanted_entries a WHERE a.wanted_id = w.id)
             ELSE e.playlist_id IS NOT NULL END
         ORDER BY e.position, plays DESC, w.artist COLLATE NOCASE, w.title COLLATE NOCASE, w.id",
    )?
    .query_map(params![user_id, playlist_id], |r| {
        Ok(WantedSong {
            id: r.get(0)?,
            title: r.get(1)?,
            artist: r.get(2)?,
            album: r.get(3)?,
            is_favorite: r.get(4)?,
            plays: r.get(5)?,
        })
    })?
    .collect()
}

/// Gives the track everything that waited for it under this name.
fn replace(c: &Connection, user_id: &str, wanted_id: &str, track_id: &str, duration_ms: i64, now: i64) -> rusqlite::Result<()> {
    c.execute(
        "UPDATE playlists SET updated_at = ?1 WHERE id IN (SELECT playlist_id FROM wanted_entries WHERE wanted_id = ?2)",
        params![now, wanted_id],
    )?;
    c.execute(
        "INSERT OR IGNORE INTO playlist_tracks (playlist_id, track_id, position, added_at)
         SELECT playlist_id, ?1, position, ?2 FROM wanted_entries WHERE wanted_id = ?3",
        params![track_id, now, wanted_id],
    )?;
    c.execute(
        "INSERT OR IGNORE INTO favorites (user_id, track_id, created_at)
         SELECT user_id, ?1, favorited_at FROM wanted_songs WHERE id = ?2 AND favorited_at IS NOT NULL",
        params![track_id, wanted_id],
    )?;
    let mut add = c.prepare(ADD_PLAY)?;
    let mut stmt = c.prepare("SELECT id, started_at, listened_ms, how_it_ended FROM wanted_plays WHERE wanted_id = ?1")?;
    let mut plays = stmt.query(params![wanted_id])?;
    while let Some(r) = plays.next()? {
        let (started_at, listened_ms, _) = clamp_play(now, r.get(1)?, r.get(2)?, duration_ms, duration_ms);
        let (id, how_it_ended): (String, u8) = (r.get(0)?, r.get(3)?);
        add.execute(params![id, user_id, track_id, started_at, listened_ms, duration_ms, how_it_ended])?;
    }
    c.execute("DELETE FROM wanted_songs WHERE id = ?1", params![wanted_id])?;
    Ok(())
}

/// Looks for wanted songs among the tracks of a library, or in one track. Runs after everything that
/// adds tracks or changes their names.
pub fn fill(db: &Database, library_or_track_id: &str) {
    if let Err(err) = try_fill(db, library_or_track_id) {
        tracing::error!("Could not look for wanted songs: {err}");
    }
}

fn try_fill(db: &Database, id: &str) -> rusqlite::Result<()> {
    let users: Vec<String> = db.with_conn(|c| {
        c.prepare("SELECT DISTINCT user_id FROM wanted_songs")?.query_map([], |r| r.get(0))?.collect()
    })?;
    let now = now_unix();
    for user_id in users {
        db.with_tx(|tx| {
            let matcher = Matcher::load(tx, &user_id, Some(id))?;
            let wanted: Vec<(String, SongName)> = tx
                .prepare("SELECT id, title, artist, album FROM wanted_songs WHERE user_id = ?1")?
                .query_map(params![user_id], |r| Ok((r.get(0)?, SongName(r.get(1)?, r.get(2)?, r.get(3)?))))?
                .collect::<rusqlite::Result<_>>()?;
            for (wanted_id, name) in wanted {
                if let Some(track) = matcher.find(&name) {
                    replace(tx, &user_id, &wanted_id, &track.id, track.duration_ms, now)?;
                }
            }
            Ok(())
        })?;
    }
    Ok(())
}

/// Takes `track_id` for the wanted song, whatever its name is. False when there is no such song.
pub fn take(c: &Connection, user_id: &str, wanted_id: &str, track_id: &str) -> rusqlite::Result<bool> {
    let is_known: Option<i64> = c
        .query_row("SELECT 1 FROM wanted_songs WHERE id = ?1 AND user_id = ?2", params![wanted_id, user_id], |r| r.get(0))
        .optional()?;
    if is_known.is_none() {
        return Ok(false);
    }
    let duration_ms = c.query_row("SELECT duration_ms FROM tracks WHERE id = ?1", params![track_id], |r| r.get(0))?;
    replace(c, user_id, wanted_id, track_id, duration_ms, now_unix())?;
    Ok(true)
}

/// Takes the song out of the favorites and every playlist. Its plays still wait for it.
pub fn remove(c: &Connection, user_id: &str, wanted_id: &str) -> rusqlite::Result<bool> {
    let changed =
        c.execute("UPDATE wanted_songs SET favorited_at = NULL WHERE id = ?1 AND user_id = ?2", params![wanted_id, user_id])?;
    if changed > 0 {
        c.execute("DELETE FROM wanted_entries WHERE wanted_id = ?1", params![wanted_id])?;
        forget_unused(c)?;
    }
    Ok(changed > 0)
}

/// Drops songs that nothing is left of. Runs after everything that removes entries of playlists.
pub(crate) fn forget_unused(c: &Connection) -> rusqlite::Result<()> {
    c.execute(
        "DELETE FROM wanted_songs WHERE favorited_at IS NULL
           AND NOT EXISTS (SELECT 1 FROM wanted_entries WHERE wanted_id = wanted_songs.id)
           AND NOT EXISTS (SELECT 1 FROM wanted_plays WHERE wanted_id = wanted_songs.id)",
        [],
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Deserialize)]
    struct Vectors {
        titles: Vec<(String, String)>,
        artists: Vec<(String, Vec<String>)>,
        /// Title, artist, album and album artist.
        library: Vec<(String, String, Option<String>, Option<String>)>,
        /// Title, artist and album, and the place in the library.
        songs: Vec<(String, String, Option<String>, Option<usize>)>,
    }

    #[test]
    fn finds_songs_like_the_android_app() {
        let vectors: Vectors = serde_json::from_str(include_str!("../../../web/src/lib/wanted.vectors.json")).unwrap();
        for (title, expected) in &vectors.titles {
            assert_eq!(&plain_title_key(title), expected, "{title}");
        }
        for (name, expected) in &vectors.artists {
            assert_eq!(&artist_keys(name), expected, "{name}");
        }
        let mut matcher = Matcher::default();
        for (i, (title, artist, album, album_artist)) in vectors.library.into_iter().enumerate() {
            matcher.add(i.to_string(), 0, &SongName(title, artist, album), album_artist.as_deref());
        }
        for (title, artist, album, expected) in vectors.songs {
            let name = SongName(title, artist, album);
            let found = matcher.find(&name).map(|t| t.id.parse::<usize>().unwrap());
            assert_eq!(found, expected, "{name:?}");
        }
    }
}
