//! Songs, albums and artists as the Subsonic API knows them, with an id for everything. The database
//! only has songs, so this is put together from them and kept until something changes.

use crate::artists::{Artists, artist_key};
use crate::db::Database;
use crate::routes::tracks::in_clause;
use rusqlite::params_from_iter;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex, PoisonError};
use unicode_normalization::UnicodeNormalization;
use unicode_normalization::char::is_combining_mark;

/// Users with other libraries, and requests for one library, each need their own.
const MAX_KEPT: usize = 8;
/// Songs without an album, like in the apps.
const SINGLES: &str = "Singles";

pub struct Song {
    pub id: String,
    pub title: String,
    /// The name as it is on the song.
    pub artist: String,
    /// Places in [`Catalog::artists`].
    pub artists: Vec<usize>,
    /// Place in [`Catalog::albums`].
    pub album: usize,
    pub year: Option<i64>,
    pub genre: Option<String>,
    pub cover_hash: Option<String>,
    pub duration_ms: i64,
    created_at: i64,
    text: String,
}

pub struct Album {
    pub id: String,
    pub name: String,
    pub artist: String,
    pub artists: Vec<usize>,
    /// Places in [`Catalog::songs`], in the order of the album.
    pub songs: Vec<usize>,
    pub year: Option<i64>,
    /// The most common one first.
    pub genres: Vec<String>,
    pub cover_hash: Option<String>,
    pub duration_ms: i64,
    /// When the last song was added.
    pub created_at: i64,
    text: String,
}

pub struct Artist {
    pub id: String,
    pub name: String,
    pub albums: Vec<usize>,
    pub songs: Vec<usize>,
    pub cover_hash: Option<String>,
    text: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Item {
    Song(usize),
    Album(usize),
    Artist(usize),
}

#[derive(Default)]
pub struct Catalog {
    pub songs: Vec<Song>,
    /// By name.
    pub albums: Vec<Album>,
    /// By name.
    pub artists: Vec<Artist>,
    by_id: HashMap<String, Item>,
    covers: HashSet<String>,
}

fn id_of(kind: &str, parts: &[&str]) -> String {
    let mut hasher = Sha256::new();
    for part in parts {
        hasher.update(part.as_bytes());
        hasher.update([0]);
    }
    format!("{kind}-{}", &hex::encode(hasher.finalize())[..20])
}

/// The number of a library, because the API has no other ids for them.
pub fn folder_number(library_id: &str) -> u32 {
    let hash = Sha256::digest(library_id.as_bytes());
    u32::from_be_bytes([hash[0], hash[1], hash[2], hash[3]]) >> 1
}

/// Like the search of the apps: no case, no accents.
pub fn fold(text: &str) -> String {
    text.nfd().filter(|c| !is_combining_mark(*c)).flat_map(char::to_lowercase).collect()
}

/// Whether every word is somewhere in a folded text. No words are in every text.
pub struct Search(Vec<String>);

impl Search {
    pub fn new(query: &str) -> Self {
        // Some apps send "" for everything, and * behind each word.
        let words = fold(query).split_whitespace().map(|word| word.trim_matches(['"', '*']).to_string()).collect();
        Self(words)
    }

    fn finds(&self, text: &str) -> bool {
        self.0.iter().all(|word| text.contains(word.as_str()))
    }
}

struct Row {
    song: Song,
    album: Option<String>,
    album_artist: Option<String>,
}

impl Catalog {
    fn read(c: &rusqlite::Connection, library_ids: &[String]) -> rusqlite::Result<(Artists, Vec<Row>)> {
        let names = Artists::of_libraries(c, library_ids)?;
        let rows = c
            .prepare(&format!(
                "SELECT id, title, artist, album_artist, album, year, genre, cover_hash, duration_ms, created_at
                 FROM tracks
                 WHERE missing_since IS NULL AND library_id IN ({})
                 ORDER BY COALESCE(disc_number, 0), COALESCE(track_number, 0), title COLLATE NOCASE, id",
                in_clause(library_ids.len())
            ))?
            .query_map(params_from_iter(library_ids), |r| {
                let filled = |text: Option<String>| text.filter(|t| !t.trim().is_empty());
                let (title, artist): (String, String) = (r.get(1)?, r.get(2)?);
                Ok(Row {
                    album: filled(r.get(4)?).map(|name| name.trim().to_string()),
                    album_artist: filled(r.get(3)?),
                    song: Song {
                        id: r.get(0)?,
                        title,
                        artist,
                        artists: Vec::new(),
                        album: 0,
                        year: r.get(5)?,
                        genre: filled(r.get(6)?).map(|name| name.trim().to_string()),
                        cover_hash: r.get(7)?,
                        duration_ms: r.get(8)?,
                        created_at: r.get(9)?,
                        text: String::new(),
                    },
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok((names, rows))
    }

    fn new(names: &Artists, rows: Vec<Row>) -> Self {
        let mut catalog = Self::default();
        let mut artist_places: HashMap<String, usize> = HashMap::new();
        let mut album_places: HashMap<(bool, String, String), usize> = HashMap::new();

        for Row { mut song, album, album_artist } in rows {
            let place = catalog.songs.len();
            song.artists = catalog.artists_of(&song.artist, names, &mut artist_places);

            let artist = album_artist.unwrap_or_else(|| song.artist.clone());
            let name = album.clone().unwrap_or_else(|| SINGLES.to_string());
            let key = (album.is_none(), artist_key(&name), artist_key(&artist));
            song.album = *album_places.entry(key).or_insert_with_key(|(is_singles, name_key, artist_key)| {
                catalog.albums.push(Album {
                    id: id_of(if *is_singles { "si" } else { "al" }, &[name_key, artist_key]),
                    text: fold(&format!("{name}\n{artist}")),
                    artists: Vec::new(),
                    name,
                    artist,
                    songs: Vec::new(),
                    year: None,
                    genres: Vec::new(),
                    cover_hash: None,
                    duration_ms: 0,
                    created_at: 0,
                });
                catalog.albums.len() - 1
            });

            let album = &mut catalog.albums[song.album];
            album.songs.push(place);
            album.year = album.year.max(song.year);
            album.duration_ms += song.duration_ms;
            album.created_at = album.created_at.max(song.created_at);
            if album.cover_hash.is_none() {
                album.cover_hash.clone_from(&song.cover_hash);
            }
            catalog.covers.extend(song.cover_hash.clone());
            song.text = fold(&format!("{}\n{}\n{}", song.title, song.artist, album.name));
            catalog.songs.push(song);
        }

        for place in 0..catalog.albums.len() {
            let artist = catalog.albums[place].artist.clone();
            catalog.albums[place].artists = catalog.artists_of(&artist, names, &mut artist_places);
        }
        catalog.sort_by_name();
        catalog.connect();
        catalog
    }

    fn artists_of(&mut self, name: &str, names: &Artists, places: &mut HashMap<String, usize>) -> Vec<usize> {
        let known = names.keys_of(name);
        let whole = [artist_key(name)];
        // The artist of an album can be one that no song names, like "Various Artists".
        let is_known = !known.is_empty();
        let keys = if is_known { known } else { &whole };
        keys.iter()
            .map(|key| {
                *places.entry(key.clone()).or_insert_with(|| {
                    let name = if is_known { names.name_of(key) } else { name.trim() };
                    self.artists.push(Artist {
                        id: id_of("ar", &[key]),
                        name: name.to_string(),
                        albums: Vec::new(),
                        songs: Vec::new(),
                        cover_hash: None,
                        text: fold(name),
                    });
                    self.artists.len() - 1
                })
            })
            .collect()
    }

    fn sort_by_name(&mut self) {
        fn sorted<T>(items: &mut Vec<T>, key: impl Fn(&T) -> (String, String)) -> Vec<usize> {
            let mut order: Vec<(usize, T)> = std::mem::take(items).into_iter().enumerate().collect();
            order.sort_by_cached_key(|(_, item)| key(item));
            let mut places = vec![0; order.len()];
            for (new, (old, _)) in order.iter().enumerate() {
                places[*old] = new;
            }
            items.extend(order.into_iter().map(|(_, item)| item));
            places
        }
        let artists = sorted(&mut self.artists, |artist| (fold(&artist.name), artist.id.clone()));
        let albums = sorted(&mut self.albums, |album| (album.text.clone(), album.id.clone()));
        for song in &mut self.songs {
            song.album = albums[song.album];
            song.artists.iter_mut().for_each(|place| *place = artists[*place]);
        }
        for album in &mut self.albums {
            album.artists.iter_mut().for_each(|place| *place = artists[*place]);
        }
    }

    /// Fills in what the artists and albums know about each other, and the ids.
    fn connect(&mut self) {
        for (place, album) in self.albums.iter_mut().enumerate() {
            let mut genres: HashMap<&str, usize> = HashMap::new();
            for genre in album.songs.iter().filter_map(|song| self.songs[*song].genre.as_deref()) {
                *genres.entry(genre).or_default() += 1;
            }
            let mut genres: Vec<_> = genres.into_iter().collect();
            genres.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(b.0)));
            album.genres = genres.into_iter().map(|(name, _)| name.to_string()).collect();

            let on_songs = album.songs.iter().flat_map(|song| &self.songs[*song].artists);
            let artists: HashSet<usize> = on_songs.chain(&album.artists).copied().collect();
            for artist in artists {
                self.artists[artist].albums.push(place);
            }
            self.by_id.insert(album.id.clone(), Item::Album(place));
        }
        // The songs of an artist are in the order of the albums.
        for album in &self.albums {
            for place in &album.songs {
                let song = &self.songs[*place];
                for artist in &song.artists {
                    self.artists[*artist].songs.push(*place);
                }
            }
        }
        for (place, artist) in self.artists.iter_mut().enumerate() {
            artist.albums.sort_by_key(|album| (self.albums[*album].year, *album));
            let cover = |only: bool| {
                let mut songs = artist.songs.iter().map(|song| &self.songs[*song]);
                songs.find_map(|song| song.cover_hash.clone().filter(|_| !only || song.artists.len() == 1))
            };
            artist.cover_hash = cover(true)
                .or_else(|| cover(false))
                .or_else(|| artist.albums.iter().find_map(|album| self.albums[*album].cover_hash.clone()));
            self.by_id.insert(artist.id.clone(), Item::Artist(place));
        }
        for (place, song) in self.songs.iter().enumerate() {
            self.by_id.insert(song.id.clone(), Item::Song(place));
        }
    }

    pub fn find(&self, id: &str) -> Option<Item> {
        self.by_id.get(id).copied()
    }

    /// The songs of an artist, whose name can also be a whole one as it is on the songs.
    pub fn songs_by(&self, artist: &str) -> Vec<usize> {
        let key = artist_key(artist);
        match self.find(&id_of("ar", &[&key])) {
            Some(Item::Artist(place)) => self.artists[place].songs.clone(),
            _ => (0..self.songs.len()).filter(|song| artist_key(&self.songs[*song].artist) == key).collect(),
        }
    }

    pub fn has_cover(&self, cover_hash: &str) -> bool {
        self.covers.contains(cover_hash)
    }

    pub fn find_songs<'a>(&'a self, search: &'a Search) -> impl Iterator<Item = usize> + 'a {
        (0..self.songs.len()).filter(|place| search.finds(&self.songs[*place].text))
    }

    pub fn find_albums<'a>(&'a self, search: &'a Search) -> impl Iterator<Item = usize> + 'a {
        (0..self.albums.len()).filter(|place| search.finds(&self.albums[*place].text))
    }

    pub fn find_artists<'a>(&'a self, search: &'a Search) -> impl Iterator<Item = usize> + 'a {
        (0..self.artists.len()).filter(|place| search.finds(&self.artists[*place].text))
    }
}

/// The catalogs of the last requests. An app that reads a whole library asks for each album.
#[derive(Clone, Default)]
pub struct Catalogs(Arc<Mutex<Vec<Kept>>>);

struct Kept {
    /// What the database counted when this was read.
    changes: u64,
    library_ids: Vec<String>,
    catalog: Arc<Catalog>,
}

impl Catalogs {
    pub fn get(&self, db: &Database, library_ids: &[String]) -> rusqlite::Result<Arc<Catalog>> {
        if library_ids.is_empty() {
            return Ok(Arc::default());
        }
        let kept = || self.0.lock().unwrap_or_else(PoisonError::into_inner);
        let (changes, found) = db.with_conn(|c| {
            // Every write goes through this connection, see `Database`.
            let changes = c.total_changes();
            let mut kept = kept();
            kept.retain(|old| old.changes == changes);
            Ok(match kept.iter().find(|old| old.library_ids == library_ids) {
                Some(found) => (changes, Ok(found.catalog.clone())),
                None => (changes, Err(Catalog::read(c, library_ids)?)),
            })
        })?;
        let (names, rows) = match found {
            Ok(catalog) => return Ok(catalog),
            Err(read) => read,
        };
        let catalog = Arc::new(Catalog::new(&names, rows));
        let mut kept = kept();
        if kept.len() >= MAX_KEPT {
            kept.remove(0);
        }
        kept.push(Kept { changes, library_ids: library_ids.to_vec(), catalog: catalog.clone() });
        Ok(catalog)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn catalog(songs: &[(&str, &str, Option<&str>, Option<&str>)]) -> Catalog {
        let rows: Vec<Row> = songs
            .iter()
            .enumerate()
            .map(|(i, (title, artist, album, album_artist))| Row {
                album: album.map(str::to_string),
                album_artist: album_artist.map(str::to_string),
                song: Song {
                    id: format!("t{i}"),
                    title: title.to_string(),
                    artist: artist.to_string(),
                    artists: Vec::new(),
                    album: 0,
                    year: Some(2000 + i as i64),
                    genre: None,
                    cover_hash: Some(format!("c{i}")),
                    duration_ms: 1000,
                    created_at: i as i64,
                    text: String::new(),
                },
            })
            .collect();
        let mut names: HashMap<String, usize> = HashMap::new();
        for (_, artist, ..) in songs {
            *names.entry(artist.to_string()).or_default() += 1;
        }
        Catalog::new(&Artists::new(names), rows)
    }

    #[test]
    fn songs_albums_and_artists_know_each_other() {
        let c = catalog(&[
            ("One", "Zoe feat. Ado", Some("Duets"), Some("Zoe")),
            ("Two", "Ado", Some("Kyogen"), None),
            ("Three", "ADO", Some("KYOGEN"), None),
            ("Four", "Ado", None, None),
            ("Five", "Zoe", Some("Hits"), Some("Various Artists")),
        ]);
        let artists: Vec<_> = c.artists.iter().map(|a| (a.name.as_str(), a.songs.len(), a.albums.len())).collect();
        assert_eq!(artists, [("Ado", 4, 3), ("Various Artists", 0, 1), ("Zoe", 2, 2)]);
        let albums: Vec<_> = c.albums.iter().map(|a| (a.name.as_str(), a.artist.as_str(), a.songs.len())).collect();
        assert_eq!(albums, [("Duets", "Zoe", 1), ("Hits", "Various Artists", 1), ("Kyogen", "Ado", 2), ("Singles", "Ado", 1)]);

        // A cover of a song the artist made alone.
        assert_eq!(c.artists[0].cover_hash.as_deref(), Some("c1"));
        assert_eq!(c.artists[1].cover_hash.as_deref(), Some("c4"));
        for (place, artist) in c.artists.iter().enumerate() {
            assert_eq!(c.find(&artist.id), Some(Item::Artist(place)));
        }
        for (place, album) in c.albums.iter().enumerate() {
            assert_eq!(c.find(&album.id), Some(Item::Album(place)));
            assert!(album.songs.iter().all(|song| c.songs[*song].album == place));
        }
        assert_eq!(c.find("t3"), Some(Item::Song(3)));
        assert_eq!(c.find("nothing"), None);
    }

    #[test]
    fn ids_stay_when_other_songs_come_and_go() {
        let ids = |c: &Catalog| (c.find("t0"), c.albums[0].id.clone(), c.artists[0].id.clone());
        let small = catalog(&[("One", "Ado", Some("Kyogen"), None)]);
        let large = catalog(&[("One", "Ado", Some("Kyogen"), None), ("Two", "Zoe", Some("Z"), None)]);
        assert_eq!(ids(&small), ids(&large));
        // An album that is called like the songs without one.
        let singles = catalog(&[("One", "Ado", Some("Singles"), None), ("Two", "Ado", None, None)]);
        assert_eq!(singles.albums.len(), 2);
        assert_ne!(singles.albums[0].id, singles.albums[1].id);
    }

    #[test]
    fn search_ignores_case_accents_and_what_apps_add() {
        let c = catalog(&[("Žlutý Kůň", "Čechomor", Some("Proměny"), None), ("Usseewa", "Ado", None, None)]);
        let songs = |query: &str| c.find_songs(&Search::new(query)).count();
        for (query, found) in [("zluty", 1), ("KŮŇ cecho", 1), ("promeny kun*", 1), ("", 2), ("\"\"", 2), ("x", 0)] {
            assert_eq!(songs(query), found, "{query}");
        }
        assert_eq!(c.find_albums(&Search::new("cechomor")).count(), 1);
        assert_eq!(c.find_artists(&Search::new("ado")).count(), 1);
    }
}
