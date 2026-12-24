//! The Subsonic API with the additions of OpenSubsonic (<https://opensubsonic.netlify.app>), so that
//! other music apps can use this server. It knows nothing the API of Onritsu does not have.

mod answer;
mod catalog;

pub use catalog::Catalogs;

use crate::AppState;
use crate::auth::{AuthUser, SubsonicProof, accessible_library_ids, hash_token, subsonic_user, user_can_write_library};
use crate::library::{is_scanning, now_unix, scan_library};
use crate::routes::lyrics::{LyricsResponse, stored_lyrics};
use crate::routes::playlists::{
    TRACK_COLUMNS, VISIBLE, insert_favorite, insert_playlist, owns_playlist, set_playlist_tracks, smart_playlist_source,
};
use crate::routes::stats::{NowPlayingInput, PlayEventInput, insert_play, now_playing, store_now_playing};
use crate::routes::stream::{download_track_file, serve_cover, stream_subsonic};
use crate::routes::tracks::{TrackDto, in_clause, row_to_track_with_user};
use answer::{Failure, Format, iso_time, respond, without_nulls};
use axum::Router;
use axum::body::Bytes;
use axum::extract::{Path, State};
use axum::http::{HeaderMap, Method, Uri, header};
use axum::response::Response;
use axum::routing::get;
use catalog::{Album, Artist, Catalog, Item, Search, folder_number};
use rand::seq::SliceRandom;
use rusqlite::{OptionalExtension, params, params_from_iter};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::Arc;
use tower_http::cors::{Any, CorsLayer};
use uuid::Uuid;

/// The most entries an app can ask for at once.
const MAX_COUNT: usize = 500;
/// Songs read from the database with one query.
const SONGS_PER_QUERY: usize = 1000;

type Answer = Result<Value, Failure>;

pub fn router() -> Router<AppState> {
    // Apps in a browser come from other addresses. That is safe, because no cookie counts here.
    let cors = CorsLayer::new().allow_origin(Any).allow_methods([Method::GET, Method::POST]).allow_headers(Any);
    Router::new().route("/rest/{name}", get(rest).post(rest)).layer(cors)
}

struct Params(Vec<(String, String)>);

impl Params {
    /// From the address and, for a form, from the body. Some apps use both.
    fn read(uri: &Uri, headers: &HeaderMap, body: &[u8]) -> Self {
        let mut params: Vec<(String, String)> =
            form_urlencoded::parse(uri.query().unwrap_or_default().as_bytes()).into_owned().collect();
        let kind = headers.get(header::CONTENT_TYPE).and_then(|v| v.to_str().ok()).unwrap_or_default();
        if kind.trim_start().to_ascii_lowercase().starts_with("application/x-www-form-urlencoded") {
            params.extend(form_urlencoded::parse(body).into_owned());
        }
        Self(params)
    }

    fn get(&self, name: &str) -> Option<&str> {
        self.0.iter().find(|(key, value)| key == name && !value.is_empty()).map(|(_, value)| value.as_str())
    }

    fn required(&self, name: &str) -> Result<&str, Failure> {
        self.get(name).ok_or_else(|| Failure::missing(name))
    }

    fn all(&self, name: &str) -> Vec<String> {
        self.0.iter().filter(|(key, value)| key == name && !value.is_empty()).map(|(_, value)| value.clone()).collect()
    }

    fn number<T: std::str::FromStr>(&self, name: &str) -> Option<T> {
        self.get(name).and_then(|value| value.parse().ok())
    }

    fn count(&self, name: &str, default: usize) -> usize {
        self.number(name).unwrap_or(default).min(MAX_COUNT)
    }
}

fn sign_in(state: &AppState, params: &Params) -> Result<AuthUser, Failure> {
    let decoded;
    let (proof, failure) = match params.get("apiKey") {
        Some(_) if ["u", "p", "t", "s"].iter().any(|name| params.get(name).is_some()) => {
            return Err(Failure::new(43, "Multiple conflicting authentication mechanisms provided"));
        }
        Some(key) => (SubsonicProof::Key(key), Failure::new(44, "Invalid API key")),
        None => {
            let username = params.required("u")?;
            let proof = if let Some(token) = params.get("t") {
                SubsonicProof::Token { username, token, salt: params.required("s")? }
            } else {
                let password = params.required("p")?;
                decoded = password
                    .strip_prefix("enc:")
                    .and_then(|code| hex::decode(code).ok())
                    .and_then(|bytes| String::from_utf8(bytes).ok());
                SubsonicProof::Password { username, password: decoded.as_deref().unwrap_or(password) }
            };
            (proof, Failure::new(40, "Wrong username, or the password is not a Subsonic key"))
        }
    };
    subsonic_user(&state.db, &proof)?.ok_or(failure)
}

async fn rest(
    State(state): State<AppState>,
    Path(name): Path<String>,
    uri: Uri,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let params = Params::read(&uri, &headers, &body);
    let format = if params.get("f") == Some("json") { Format::Json } else { Format::Xml };
    let name = name.strip_suffix(".view").unwrap_or(&name).to_string();
    // Apps ask for it before they sign in.
    if name == "getOpenSubsonicExtensions" {
        return respond(format, Ok(extensions()));
    }
    let user = match sign_in(&state, &params) {
        Ok(user) => user,
        Err(err) => return respond(format, Err(err)),
    };
    let call = Call { state, user, params };
    let result = match name.as_str() {
        "stream" => call.stream(&headers).await,
        "download" => call.download(headers).await,
        "getCoverArt" => call.cover(&headers).await,
        "getLyrics" => call.lyrics_by_name().await.map(|answer| respond(format, Ok(answer))),
        "getLyricsBySongId" => call.lyrics_by_id().await.map(|answer| respond(format, Ok(answer))),
        // Reading a large library takes a moment.
        _ => match tokio::task::spawn_blocking(move || call.answer(&name)).await {
            Ok(answer) => answer.map(|answer| respond(format, Ok(answer))),
            Err(err) => {
                tracing::error!("subsonic: {err}");
                Err(Failure::other("Internal error"))
            }
        },
    };
    result.unwrap_or_else(|err| respond(format, Err(err)))
}

fn extensions() -> Value {
    let names = ["apiKeyAuthentication", "formPost", "songLyrics", "topSongsByArtistId"];
    json!({ "openSubsonicExtensions": names.map(|name| json!({ "name": name, "versions": [1] })) })
}

struct Call {
    state: AppState,
    user: AuthUser,
    params: Params,
}

/// How often and when last this user played a song, by its id.
type Plays = HashMap<String, (i64, i64)>;

impl Call {
    fn answer(&self, name: &str) -> Answer {
        match name {
            "ping" => Ok(json!({})),
            "getLicense" => Ok(json!({ "license": { "valid": true } })),
            "tokenInfo" => Ok(json!({ "tokenInfo": { "username": self.user.username } })),
            "getUser" => self.user(),
            "getMusicFolders" => self.music_folders(),
            "getScanStatus" => self.scan_status(false),
            "startScan" => self.start_scan(),

            "getArtists" => Ok(json!({ "artists": self.index(artist_json)? })),
            "getIndexes" => self.indexes(),
            "getMusicDirectory" => self.music_directory(),
            "getArtist" => self.artist(),
            "getAlbum" => self.album(),
            "getSong" => self.song(),
            "getGenres" => self.genres(),

            "getAlbumList" => {
                let (catalog, albums) = self.album_list()?;
                let plays = self.plays()?;
                let list: Vec<_> = albums.iter().map(|i| album_folder_json(&catalog, *i, &plays)).collect();
                Ok(json!({ "albumList": { "album": list } }))
            }
            "getAlbumList2" => {
                let (catalog, albums) = self.album_list()?;
                let plays = self.plays()?;
                let list: Vec<_> = albums.iter().map(|i| album_json(&catalog, *i, &plays)).collect();
                Ok(json!({ "albumList2": { "album": list } }))
            }
            "getRandomSongs" => self.random_songs(),
            "getSongsByGenre" => self.songs_by_genre(),
            "getTopSongs" => self.top_songs(),
            "getSimilarSongs" => Ok(json!({ "similarSongs": { "song": self.similar_songs()? } })),
            "getSimilarSongs2" => Ok(json!({ "similarSongs2": { "song": self.similar_songs()? } })),
            "search2" => self.search("searchResult2", folder_artist_json, album_folder_json),
            "search3" => self.search("searchResult3", artist_json, album_json),

            "getStarred" => Ok(json!({ "starred": { "artist": [], "album": [], "song": self.favorites()? } })),
            "getStarred2" => Ok(json!({ "starred2": { "artist": [], "album": [], "song": self.favorites()? } })),
            "star" => self.star(true),
            "unstar" => self.star(false),
            "scrobble" => self.scrobble(),
            "getNowPlaying" => self.now_playing(),

            "getPlaylists" => self.playlists(),
            "getPlaylist" => self.playlist(self.params.required("id")?),
            "createPlaylist" => self.create_playlist(),
            "updatePlaylist" => self.update_playlist(),
            "deletePlaylist" => self.delete_playlist(),
            "getPlayQueue" => self.play_queue(),
            "savePlayQueue" => self.save_play_queue(),

            // Not in Onritsu. Apps ask for these on their own and complain about errors.
            "getArtistInfo" => Ok(json!({ "artistInfo": {} })),
            "getArtistInfo2" => Ok(json!({ "artistInfo2": {} })),
            "getAlbumInfo" | "getAlbumInfo2" => Ok(json!({ "albumInfo": {} })),
            "getBookmarks" => Ok(json!({ "bookmarks": { "bookmark": [] } })),
            "getShares" => Ok(json!({ "shares": { "share": [] } })),
            "getPodcasts" => Ok(json!({ "podcasts": { "channel": [] } })),
            "getNewestPodcasts" => Ok(json!({ "newestPodcasts": { "episode": [] } })),
            "getInternetRadioStations" => {
                Ok(json!({ "internetRadioStations": { "internetRadioStation": [] } }))
            }
            "getVideos" => Ok(json!({ "videos": { "video": [] } })),
            _ => Err(Failure::other(format!("Onritsu has no '{name}'"))),
        }
    }

    fn library_ids(&self) -> Result<Vec<String>, Failure> {
        Ok(accessible_library_ids(&self.state.db, &self.user)?)
    }

    /// Everything the user can hear.
    fn catalog(&self) -> Result<Arc<Catalog>, Failure> {
        Ok(self.state.subsonic_catalogs.get(&self.state.db, &self.library_ids()?)?)
    }

    /// The library the app asks for, or everything.
    fn folder_catalog(&self) -> Result<Arc<Catalog>, Failure> {
        let mut library_ids = self.library_ids()?;
        if let Some(number) = self.params.get("musicFolderId") {
            library_ids.retain(|id| folder_number(id).to_string() == number);
            if library_ids.is_empty() {
                return Err(Failure::not_found("Music folder"));
            }
        }
        Ok(self.state.subsonic_catalogs.get(&self.state.db, &library_ids)?)
    }

    fn plays(&self) -> Result<Plays, Failure> {
        Ok(self.state.db.with_conn(|c| {
            c.prepare(
                "SELECT track_id, COUNT(*), MAX(started_at) FROM play_events
                 WHERE user_id = ?1 AND skipped = 0 GROUP BY track_id",
            )?
            .query_map(params![self.user.id], |r| Ok((r.get(0)?, (r.get(1)?, r.get(2)?))))?
            .collect()
        })?)
    }

    /// Songs with everything the database knows, in the given order.
    fn songs(&self, catalog: &Catalog, places: &[usize]) -> Result<Vec<Value>, Failure> {
        let mut found: HashMap<String, Value> = HashMap::new();
        self.state.db.with_conn(|c| {
            for part in places.chunks(SONGS_PER_QUERY) {
                let mut stmt = c.prepare(&format!(
                    "SELECT {TRACK_COLUMNS},
                            (SELECT f.created_at FROM favorites f WHERE f.user_id = ?1 AND f.track_id = t.id),
                            (SELECT MAX(pe.started_at) FROM play_events pe
                             WHERE pe.user_id = ?1 AND pe.track_id = t.id AND pe.skipped = 0),
                            t.lufs, t.true_peak_db
                     FROM tracks t WHERE t.id IN ({})",
                    in_clause(part.len())
                ))?;
                let ids = part.iter().map(|place| &catalog.songs[*place].id);
                let mut rows = stmt.query(params_from_iter(std::iter::once(&self.user.id).chain(ids)))?;
                while let Some(r) = rows.next()? {
                    let track = row_to_track_with_user(r)?;
                    let extra = SongExtra {
                        starred: r.get(23)?,
                        played: r.get(24)?,
                        lufs: r.get(25)?,
                        true_peak_db: r.get(26)?,
                    };
                    if let Some(Item::Song(place)) = catalog.find(&track.id) {
                        let song = song_json(catalog, place, &track, &extra);
                        found.insert(track.id, song);
                    }
                }
            }
            Ok(())
        })?;
        Ok(places.iter().filter_map(|place| found.get(&catalog.songs[*place].id).cloned()).collect())
    }

    fn user(&self) -> Answer {
        if self.params.get("username").is_some_and(|name| !name.eq_ignore_ascii_case(&self.user.username)) {
            return Err(Failure::forbidden());
        }
        let folders: Vec<u32> = self.library_ids()?.iter().map(|id| folder_number(id)).collect();
        // What the key allows, not what the account does.
        Ok(json!({ "user": {
            "username": self.user.username,
            "scrobblingEnabled": true,
            "adminRole": false,
            "settingsRole": false,
            "downloadRole": true,
            "uploadRole": false,
            "playlistRole": true,
            "coverArtRole": false,
            "commentRole": false,
            "podcastRole": false,
            "streamRole": true,
            "jukeboxRole": false,
            "shareRole": false,
            "videoConversionRole": false,
            "folder": folders,
        }}))
    }

    fn folder_names(&self) -> Result<Vec<(String, String)>, Failure> {
        let ids = self.library_ids()?;
        let names: HashMap<String, String> = self.state.db.with_conn(|c| {
            c.prepare("SELECT id, name FROM libraries")?
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                .collect()
        })?;
        Ok(ids.into_iter().map(|id| (id.clone(), names.get(&id).cloned().unwrap_or_default())).collect())
    }

    fn music_folders(&self) -> Answer {
        let folders: Vec<Value> = self
            .folder_names()?
            .iter()
            .map(|(id, name)| json!({ "id": folder_number(id), "name": name }))
            .collect();
        Ok(json!({ "musicFolders": { "musicFolder": folders } }))
    }

    fn scan_status(&self, started: bool) -> Answer {
        let count = self.catalog()?.songs.len();
        Ok(json!({ "scanStatus": { "scanning": started || is_scanning(), "count": count } }))
    }

    fn start_scan(&self) -> Answer {
        let mut library_ids = Vec::new();
        for id in self.library_ids()? {
            if user_can_write_library(&self.state.db, &self.user, &id)? {
                library_ids.push(id);
            }
        }
        if library_ids.is_empty() {
            return Err(Failure::forbidden());
        }
        let (db, cache_dir) = (self.state.db.clone(), self.state.config.cache_dir());
        tokio::task::spawn_blocking(move || {
            for id in library_ids {
                if let Err(err) = scan_library(&db, &cache_dir, &id) {
                    tracing::warn!("Library scan failed: {err:#}");
                }
            }
        });
        self.scan_status(true)
    }

    /// Artists by the first letter of their name.
    fn index(&self, entry: impl Fn(&Catalog, usize) -> Value) -> Answer {
        let catalog = self.folder_catalog()?;
        let mut letters: BTreeMap<String, Vec<Value>> = BTreeMap::new();
        for (place, artist) in catalog.artists.iter().enumerate() {
            let first = catalog::fold(&artist.name).chars().next().unwrap_or('#');
            let upper: String = first.to_uppercase().collect();
            // Scripts without capitals would give almost every artist a letter of their own.
            let has_letter = first.is_alphabetic() && upper != first.to_string();
            let letter = if has_letter { upper } else { "#".to_string() };
            letters.entry(letter).or_default().push(entry(&catalog, place));
        }
        let index: Vec<Value> = letters.into_iter().map(|(name, list)| json!({ "name": name, "artist": list })).collect();
        Ok(json!({ "ignoredArticles": "", "index": index }))
    }

    fn indexes(&self) -> Answer {
        let mut indexes = self.index(folder_artist_json)?;
        indexes["lastModified"] = (now_unix() * 1000).into();
        indexes["child"] = json!([]);
        Ok(json!({ "indexes": indexes }))
    }

    fn music_directory(&self) -> Answer {
        let id = self.params.required("id")?;
        let folder = self.folder_names()?.into_iter().find(|(library, _)| folder_number(library).to_string() == id);
        if let Some((library_id, name)) = folder {
            let catalog = self.state.subsonic_catalogs.get(&self.state.db, &[library_id])?;
            let children: Vec<Value> = (0..catalog.artists.len())
                .map(|place| {
                    let artist = &catalog.artists[place];
                    without_nulls(json!({
                        "id": artist.id, "parent": id, "isDir": true, "title": artist.name,
                        "artist": artist.name, "coverArt": artist.cover_hash,
                    }))
                })
                .collect();
            return Ok(json!({ "directory": { "id": id, "name": name, "child": children } }));
        }
        let catalog = self.catalog()?;
        match catalog.find(id) {
            Some(Item::Artist(place)) => {
                let (artist, plays) = (&catalog.artists[place], self.plays()?);
                let children: Vec<Value> =
                    artist.albums.iter().map(|album| album_folder_json(&catalog, *album, &plays)).collect();
                Ok(json!({ "directory": { "id": id, "name": artist.name, "child": children } }))
            }
            Some(Item::Album(place)) => {
                let album = &catalog.albums[place];
                Ok(json!({ "directory": {
                    "id": id,
                    "parent": catalog.artists[album.artists[0]].id,
                    "name": album.name,
                    "child": self.songs(&catalog, &album.songs)?,
                }}))
            }
            _ => Err(Failure::not_found("Directory")),
        }
    }

    fn artist(&self) -> Answer {
        let catalog = self.catalog()?;
        let Some(Item::Artist(place)) = catalog.find(self.params.required("id")?) else {
            return Err(Failure::not_found("Artist"));
        };
        let plays = self.plays()?;
        let mut artist = artist_json(&catalog, place);
        artist["album"] =
            catalog.artists[place].albums.iter().map(|album| album_json(&catalog, *album, &plays)).collect();
        Ok(json!({ "artist": artist }))
    }

    fn album(&self) -> Answer {
        let catalog = self.catalog()?;
        let Some(Item::Album(place)) = catalog.find(self.params.required("id")?) else {
            return Err(Failure::not_found("Album"));
        };
        let mut album = album_json(&catalog, place, &self.plays()?);
        album["song"] = self.songs(&catalog, &catalog.albums[place].songs)?.into();
        Ok(json!({ "album": album }))
    }

    fn song(&self) -> Answer {
        let catalog = self.catalog()?;
        let Some(Item::Song(place)) = catalog.find(self.params.required("id")?) else {
            return Err(Failure::not_found("Song"));
        };
        Ok(json!({ "song": self.songs(&catalog, &[place])?.pop() }))
    }

    fn genres(&self) -> Answer {
        let catalog = self.catalog()?;
        let mut genres: BTreeMap<String, (&str, usize, HashSet<usize>)> = BTreeMap::new();
        for song in &catalog.songs {
            if let Some(genre) = &song.genre {
                let (_, songs, albums) =
                    genres.entry(catalog::fold(genre)).or_insert_with(|| (genre, 0, HashSet::new()));
                *songs += 1;
                albums.insert(song.album);
            }
        }
        let list: Vec<Value> = genres
            .into_values()
            .map(|(name, songs, albums)| json!({ "value": name, "songCount": songs, "albumCount": albums.len() }))
            .collect();
        Ok(json!({ "genres": { "genre": list } }))
    }

    fn album_list(&self) -> Result<(Arc<Catalog>, Vec<usize>), Failure> {
        let catalog = self.folder_catalog()?;
        let albums = &catalog.albums;
        let mut list: Vec<usize> = (0..albums.len()).collect();
        match self.params.required("type")? {
            "alphabeticalByName" => {}
            "alphabeticalByArtist" => list.sort_by_cached_key(|place| catalog::fold(&albums[*place].artist)),
            "random" => list.shuffle(&mut rand::thread_rng()),
            "newest" => list.sort_by_key(|place| std::cmp::Reverse(albums[*place].created_at)),
            kind @ ("frequent" | "recent") => {
                let plays = self.plays()?;
                let mut played: Vec<(i64, usize)> = list
                    .into_iter()
                    .filter_map(|place| {
                        let (count, last) = album_plays(&catalog, place, &plays)?;
                        Some((if kind == "recent" { last } else { count }, place))
                    })
                    .collect();
                played.sort_by_key(|(rank, _)| std::cmp::Reverse(*rank));
                list = played.into_iter().map(|(_, place)| place).collect();
            }
            "byYear" => {
                let year = |name| self.params.number::<i64>(name).ok_or_else(|| Failure::missing(name));
                let (from, to) = (year("fromYear")?, year("toYear")?);
                let range = from.min(to)..=from.max(to);
                list.retain(|place| albums[*place].year.is_some_and(|year| range.contains(&year)));
                list.sort_by_key(|place| albums[*place].year.map(|year| if from > to { -year } else { year }));
            }
            "byGenre" => {
                let genre = catalog::fold(self.params.required("genre")?);
                list.retain(|place| albums[*place].genres.iter().any(|name| catalog::fold(name) == genre));
            }
            // Only songs are favorites, and nothing has stars to count.
            "starred" | "highest" => list.clear(),
            other => return Err(Failure::other(format!("There is no album list '{other}'"))),
        }
        let offset = self.params.number("offset").unwrap_or(0);
        let page = list.into_iter().skip(offset).take(self.params.count("size", 10)).collect();
        Ok((catalog, page))
    }

    fn random_songs(&self) -> Answer {
        let catalog = self.folder_catalog()?;
        let genre = self.params.get("genre").map(catalog::fold);
        let from = self.params.number::<i64>("fromYear").unwrap_or(i64::MIN);
        let to = self.params.number::<i64>("toYear").unwrap_or(i64::MAX);
        let any_year = from == i64::MIN && to == i64::MAX;
        let mut list: Vec<usize> = (0..catalog.songs.len())
            .filter(|place| {
                let song = &catalog.songs[*place];
                (any_year || song.year.is_some_and(|year| (from..=to).contains(&year)))
                    && genre.as_ref().is_none_or(|genre| song.genre.as_deref().map(catalog::fold).as_ref() == Some(genre))
            })
            .collect();
        list.shuffle(&mut rand::thread_rng());
        list.truncate(self.params.count("size", 10));
        Ok(json!({ "randomSongs": { "song": self.songs(&catalog, &list)? } }))
    }

    fn songs_by_genre(&self) -> Answer {
        let catalog = self.folder_catalog()?;
        let genre = catalog::fold(self.params.required("genre")?);
        let list: Vec<usize> = catalog
            .albums
            .iter()
            .flat_map(|album| &album.songs)
            .copied()
            .filter(|place| catalog.songs[*place].genre.as_deref().is_some_and(|name| catalog::fold(name) == genre))
            .skip(self.params.number("offset").unwrap_or(0))
            .take(self.params.count("count", 10))
            .collect();
        Ok(json!({ "songsByGenre": { "song": self.songs(&catalog, &list)? } }))
    }

    fn top_songs(&self) -> Answer {
        let catalog = self.catalog()?;
        let mut list = match self.params.get("id").and_then(|id| catalog.find(id)) {
            Some(Item::Artist(place)) => catalog.artists[place].songs.clone(),
            _ if self.params.get("id").is_some() => return Err(Failure::not_found("Artist")),
            _ => catalog.songs_by(self.params.required("artist")?),
        };
        let plays = self.plays()?;
        let count = |place: &usize| plays.get(&catalog.songs[*place].id).map_or(0, |(count, _)| *count);
        list.retain(|place| count(place) > 0);
        list.sort_by_key(|place| std::cmp::Reverse(count(place)));
        list.truncate(self.params.count("count", 50));
        Ok(json!({ "topSongs": { "song": self.songs(&catalog, &list)? } }))
    }

    /// Songs by the same artists or of the same genre, in random order.
    fn similar_songs(&self) -> Result<Vec<Value>, Failure> {
        let catalog = self.catalog()?;
        let (songs, itself) = match catalog.find(self.params.required("id")?) {
            Some(Item::Song(place)) => (vec![place], Some(place)),
            Some(Item::Album(place)) => (catalog.albums[place].songs.clone(), None),
            Some(Item::Artist(place)) => (catalog.artists[place].songs.clone(), None),
            None => return Err(Failure::not_found("Song, album or artist")),
        };
        let artists: HashSet<usize> = songs.iter().flat_map(|song| &catalog.songs[*song].artists).copied().collect();
        let genres: HashSet<&str> = songs.iter().filter_map(|song| catalog.songs[*song].genre.as_deref()).collect();
        let mut list: Vec<usize> = (0..catalog.songs.len())
            .filter(|place| {
                let song = &catalog.songs[*place];
                Some(*place) != itself
                    && (song.artists.iter().any(|artist| artists.contains(artist))
                        || song.genre.as_deref().is_some_and(|genre| genres.contains(genre)))
            })
            .collect();
        list.shuffle(&mut rand::thread_rng());
        list.truncate(self.params.count("count", 50));
        self.songs(&catalog, &list)
    }

    fn search(
        &self,
        name: &str,
        artist: impl Fn(&Catalog, usize) -> Value,
        album: impl Fn(&Catalog, usize, &Plays) -> Value,
    ) -> Answer {
        // Without words it finds everything, which is how apps read a whole library.
        let search = Search::new(self.params.get("query").unwrap_or_default());
        let (catalog, plays) = (self.folder_catalog()?, self.plays()?);
        let page = |found: &mut dyn Iterator<Item = usize>, kind: &str| -> Vec<usize> {
            let offset = self.params.number(&format!("{kind}Offset")).unwrap_or(0);
            found.skip(offset).take(self.params.count(&format!("{kind}Count"), 20)).collect()
        };
        let artists = page(&mut catalog.find_artists(&search), "artist");
        let albums = page(&mut catalog.find_albums(&search), "album");
        let songs = page(&mut catalog.find_songs(&search), "song");
        Ok(json!({ name: {
            "artist": artists.into_iter().map(|place| artist(&catalog, place)).collect::<Vec<_>>(),
            "album": albums.into_iter().map(|place| album(&catalog, place, &plays)).collect::<Vec<_>>(),
            "song": self.songs(&catalog, &songs)?,
        }}))
    }

    fn favorites(&self) -> Result<Vec<Value>, Failure> {
        let ids: Vec<String> = self.state.db.with_conn(|c| {
            c.prepare(&format!("SELECT t.id {}", smart_playlist_source("favorites")))?
                .query_map(params![self.user.id], |r| r.get(0))?
                .collect()
        })?;
        let catalog = self.folder_catalog()?;
        self.songs(&catalog, &places_of(&catalog, &ids))
    }

    fn star(&self, starred: bool) -> Answer {
        let catalog = self.catalog()?;
        let ids = self.params.all("id");
        let is_other = |id: &String| matches!(catalog.find(id), Some(Item::Album(_) | Item::Artist(_)));
        if ["albumId", "artistId"].iter().any(|name| self.params.get(name).is_some()) || ids.iter().any(is_other) {
            return Err(Failure::other("Only songs can be favorites"));
        }
        if ids.is_empty() {
            return Err(Failure::missing("id"));
        }
        let now = now_unix();
        let all_found = self.state.db.with_tx(|tx| {
            let mut all_found = true;
            for id in &ids {
                if starred {
                    all_found &= insert_favorite(tx, &self.user.id, id, now)?;
                } else {
                    let sql = "DELETE FROM favorites WHERE user_id = ?1 AND track_id = ?2";
                    tx.execute(sql, params![self.user.id, id])?;
                }
            }
            Ok(all_found)
        })?;
        if all_found { Ok(json!({})) } else { Err(Failure::not_found("Song")) }
    }

    fn client(&self) -> String {
        self.params.get("c").unwrap_or("Subsonic").to_string()
    }

    fn scrobble(&self) -> Answer {
        let ids = self.params.all("id");
        let catalog = self.catalog()?;
        let songs = places_of(&catalog, &ids);
        if ids.is_empty() {
            return Err(Failure::missing("id"));
        }
        if songs.len() < ids.len() {
            return Err(Failure::not_found("Song"));
        }
        let (now, source) = (now_unix(), self.client());
        if self.params.get("submission") == Some("false") {
            let report = NowPlayingInput {
                track_id: ids.first().cloned(),
                position_ms: 0,
                speed: 1.0,
                playing: true,
                source,
            };
            self.state.db.with_conn(|c| store_now_playing(c, &self.user.id, &report, now))?;
            return Ok(json!({}));
        }
        let times = self.params.all("time");
        self.state.db.with_tx(|tx| {
            for (i, id) in ids.iter().enumerate() {
                let duration_ms = catalog.songs[songs[i]].duration_ms;
                let time = times.get(i).and_then(|time| time.parse::<i64>().ok());
                let play = PlayEventInput {
                    // Apps repeat what they are not sure about.
                    id: time.map(|time| hash_token(&format!("{} {id} {time}", self.user.id))),
                    track_id: id.clone(),
                    started_at: time.map_or(now - duration_ms / 1000, |time| time / 1000),
                    listened_ms: duration_ms,
                    duration_ms,
                    completed: true,
                    skipped: false,
                    source: source.clone(),
                };
                insert_play(tx, &self.user.id, &play, now)?;
            }
            Ok(())
        })?;
        Ok(json!({}))
    }

    fn now_playing(&self) -> Answer {
        let now = now_unix();
        let playing = self.state.db.with_conn(|c| now_playing(c, &self.user.id, now))?;
        let catalog = self.catalog()?;
        let mut entries = Vec::new();
        if playing["playing"] == true
            && let Some(Item::Song(place)) = playing["track_id"].as_str().and_then(|id| catalog.find(id))
            && let Some(mut song) = self.songs(&catalog, &[place])?.pop()
        {
            song["username"] = self.user.username.clone().into();
            song["minutesAgo"] = ((now - playing["updated_at"].as_i64().unwrap_or(now)).max(0) / 60).into();
            song["playerId"] = 0.into();
            song["playerName"] = playing["source"].clone();
            entries.push(song);
        }
        Ok(json!({ "nowPlaying": { "entry": entries } }))
    }

    /// Playlists of this user, or only the one with `id`.
    fn playlist_rows(&self, id: Option<&str>) -> Result<Vec<Value>, Failure> {
        let entries = format!(
            "FROM playlist_tracks pt JOIN tracks t ON t.id = pt.track_id JOIN libraries l ON l.id = t.library_id
             WHERE pt.playlist_id = p.id AND {VISIBLE}"
        );
        Ok(self.state.db.with_conn(|c| {
            c.prepare(&format!(
                "SELECT p.id, p.name, p.created_at, p.updated_at, (SELECT COUNT(*) {entries}),
                        (SELECT COALESCE(SUM(t.duration_ms), 0) {entries}),
                        (SELECT t.cover_hash {entries} AND t.cover_hash IS NOT NULL ORDER BY pt.position LIMIT 1)
                 FROM playlists p
                 WHERE p.user_id = ?1 AND (?2 IS NULL OR p.id = ?2)
                 ORDER BY p.sort_order ASC, p.created_at ASC"
            ))?
            .query_map(params![self.user.id, id], |r| {
                Ok(without_nulls(json!({
                    "id": r.get::<_, String>(0)?,
                    "name": r.get::<_, String>(1)?,
                    "owner": self.user.username,
                    "public": false,
                    "created": iso_time(r.get(2)?),
                    "changed": iso_time(r.get(3)?),
                    "songCount": r.get::<_, i64>(4)?,
                    "duration": seconds(r.get(5)?),
                    "coverArt": r.get::<_, Option<String>>(6)?,
                })))
            })?
            .collect()
        })?)
    }

    fn playlists(&self) -> Answer {
        if self.params.get("username").is_some_and(|name| !name.eq_ignore_ascii_case(&self.user.username)) {
            return Err(Failure::forbidden());
        }
        Ok(json!({ "playlists": { "playlist": self.playlist_rows(None)? } }))
    }

    fn playlist_song_ids(c: &rusqlite::Connection, user_id: &str, id: &str) -> rusqlite::Result<Vec<String>> {
        c.prepare(&format!(
            "SELECT t.id FROM playlist_tracks pt JOIN tracks t ON t.id = pt.track_id
             JOIN libraries l ON l.id = t.library_id
             WHERE pt.playlist_id = ?2 AND {VISIBLE} ORDER BY pt.position ASC"
        ))?
        .query_map(params![user_id, id], |r| r.get(0))?
        .collect()
    }

    fn playlist(&self, id: &str) -> Answer {
        let Some(mut playlist) = self.playlist_rows(Some(id))?.pop() else {
            return Err(Failure::not_found("Playlist"));
        };
        let ids = self.state.db.with_conn(|c| Self::playlist_song_ids(c, &self.user.id, id))?;
        let catalog = self.catalog()?;
        playlist["entry"] = self.songs(&catalog, &places_of(&catalog, &ids))?.into();
        Ok(json!({ "playlist": playlist }))
    }

    fn playlist_name(&self) -> Result<Option<&str>, Failure> {
        let Some(name) = self.params.get("name").map(str::trim) else {
            return Ok(None);
        };
        if name.is_empty() || name.chars().count() > 120 {
            return Err(Failure::other("A playlist name has 1 to 120 characters"));
        }
        Ok(Some(name))
    }

    fn create_playlist(&self) -> Answer {
        let (name, songs, now) = (self.playlist_name()?, self.params.all("songId"), now_unix());
        let id = match (self.params.get("playlistId"), name) {
            (Some(id), _) => id.to_string(),
            (None, Some(_)) => Uuid::now_v7().to_string(),
            (None, None) => return Err(Failure::missing("name")),
        };
        let is_new = self.params.get("playlistId").is_none();
        let found = self.state.db.with_tx(|tx| {
            if let (true, Some(name)) = (is_new, name) {
                insert_playlist(tx, &id, &self.user.id, name, now)?;
            } else {
                rename_playlist(tx, &self.user.id, &id, name)?;
            }
            Ok(set_playlist_tracks(tx, &self.user.id, &id, &songs, now)?.is_some())
        })?;
        if found { self.playlist(&id) } else { Err(Failure::not_found("Playlist")) }
    }

    fn update_playlist(&self) -> Answer {
        let (id, name, now) = (self.params.required("playlistId")?, self.playlist_name()?, now_unix());
        let added = self.params.all("songIdToAdd");
        let removed: HashSet<usize> =
            self.params.all("songIndexToRemove").iter().filter_map(|place| place.parse().ok()).collect();
        let found = self.state.db.with_tx(|tx| {
            if !owns_playlist(tx, id, &self.user.id)? {
                return Ok(false);
            }
            rename_playlist(tx, &self.user.id, id, name)?;
            let songs: Vec<String> = Self::playlist_song_ids(tx, &self.user.id, id)?
                .into_iter()
                .enumerate()
                .filter(|(place, _)| !removed.contains(place))
                .map(|(_, song)| song)
                .chain(added)
                .collect();
            Ok(set_playlist_tracks(tx, &self.user.id, id, &songs, now)?.is_some())
        })?;
        if found { Ok(json!({})) } else { Err(Failure::not_found("Playlist")) }
    }

    fn delete_playlist(&self) -> Answer {
        let id = self.params.required("id")?;
        let sql = "DELETE FROM playlists WHERE id = ?1 AND user_id = ?2";
        match self.state.db.with_tx(|tx| tx.execute(sql, params![id, self.user.id]))? {
            0 => Err(Failure::not_found("Playlist")),
            _ => Ok(json!({})),
        }
    }

    fn play_queue(&self) -> Answer {
        type Row = (String, Option<String>, i64, i64, String);
        let row: Option<Row> = self.state.db.with_conn(|c| {
            c.query_row(
                "SELECT track_ids, current_track_id, position_ms, changed_at, changed_by
                 FROM play_queues WHERE user_id = ?1",
                params![self.user.id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .optional()
        })?;
        let Some((track_ids, current, position_ms, changed_at, changed_by)) = row else {
            return Ok(json!({}));
        };
        let ids: Vec<String> = serde_json::from_str(&track_ids).unwrap_or_default();
        let catalog = self.catalog()?;
        let songs = places_of(&catalog, &ids);
        let current = current.filter(|id| songs.iter().any(|place| catalog.songs[*place].id == *id));
        Ok(json!({ "playQueue": without_nulls(json!({
            "position": current.is_some().then_some(position_ms),
            "current": current,
            "username": self.user.username,
            "changed": iso_time(changed_at),
            "changedBy": changed_by,
            "entry": self.songs(&catalog, &songs)?,
        }))}))
    }

    fn save_play_queue(&self) -> Answer {
        let ids = self.params.all("id");
        let current = self.params.get("current").filter(|id| ids.iter().any(|known| known == id));
        self.state.db.with_conn(|c| {
            if ids.is_empty() {
                return c.execute("DELETE FROM play_queues WHERE user_id = ?1", params![self.user.id]);
            }
            c.execute(
                "INSERT OR REPLACE INTO play_queues
                 (user_id, track_ids, current_track_id, position_ms, changed_at, changed_by)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![
                    self.user.id,
                    json!(ids).to_string(),
                    current,
                    self.params.number::<i64>("position").unwrap_or(0).max(0),
                    now_unix(),
                    self.client(),
                ],
            )
        })?;
        Ok(json!({}))
    }

    async fn stream(&self, headers: &HeaderMap) -> Result<Response, Failure> {
        let id = self.params.required("id")?;
        let max_kbps = self.params.number("maxBitRate").unwrap_or(0);
        stream_subsonic(&self.state, &self.user, id, self.params.get("format"), max_kbps, headers)
            .await?
            .ok_or_else(|| Failure::not_found("Song"))
    }

    async fn download(&self, headers: HeaderMap) -> Result<Response, Failure> {
        let id = self.params.required("id")?;
        let Some(Item::Song(_)) = self.catalog()?.find(id) else {
            return Err(Failure::not_found("Song"));
        };
        Ok(download_track_file(State(self.state.clone()), self.user.clone(), Path(id.to_string()), headers).await)
    }

    async fn cover(&self, headers: &HeaderMap) -> Result<Response, Failure> {
        let id = self.params.required("id")?;
        let catalog = self.catalog()?;
        // `coverArt` of everything is the hash of the picture, but apps also send other ids.
        let is_hash = catalog.has_cover(id);
        let cover_hash = match catalog.find(id) {
            _ if is_hash => Some(id.to_string()),
            Some(Item::Song(place)) => catalog.songs[place].cover_hash.clone(),
            Some(Item::Album(place)) => catalog.albums[place].cover_hash.clone(),
            Some(Item::Artist(place)) => catalog.artists[place].cover_hash.clone(),
            None => self.playlist_rows(Some(id))?.pop().and_then(|p| p["coverArt"].as_str().map(str::to_string)),
        };
        let cover_hash = cover_hash.ok_or_else(|| Failure::not_found("Cover"))?;
        let res = serve_cover(&self.state, cover_hash, self.params.number("size"), is_hash, headers).await;
        if res.status().is_client_error() { Err(Failure::not_found("Cover")) } else { Ok(res) }
    }

    async fn lyrics(&self, id: &str) -> Result<LyricsResponse, Failure> {
        stored_lyrics(&self.state, &self.user, id).await?.ok_or_else(|| Failure::not_found("Song"))
    }

    async fn lyrics_by_name(&self) -> Answer {
        let title = self.params.get("title").map(catalog::fold).unwrap_or_default();
        let catalog = self.catalog()?;
        let place = match self.params.get("artist") {
            Some(artist) => catalog.songs_by(artist),
            None => (0..catalog.songs.len()).collect(),
        }
        .into_iter()
        .find(|place| catalog::fold(&catalog.songs[*place].title) == title);
        let Some(song) = place.map(|place| &catalog.songs[place]) else {
            return Ok(json!({ "lyrics": { "value": "" } }));
        };
        let text = self.lyrics(&song.id).await?.plain.unwrap_or_default();
        Ok(json!({ "lyrics": { "artist": song.artist, "title": song.title, "value": text } }))
    }

    async fn lyrics_by_id(&self) -> Answer {
        let id = self.params.required("id")?;
        let lyrics = self.lyrics(id).await?;
        let catalog = self.catalog()?;
        let Some(Item::Song(place)) = catalog.find(id) else {
            return Err(Failure::not_found("Song"));
        };
        let synced = !lyrics.synced.is_empty();
        let lines: Vec<Value> = if synced {
            let start = |t: f64| (t * 1000.0).round() as i64;
            lyrics.synced.iter().map(|line| json!({ "start": start(line.t), "value": line.text })).collect()
        } else {
            lyrics.plain.iter().flat_map(|text| text.lines()).map(|line| json!({ "value": line })).collect()
        };
        let song = &catalog.songs[place];
        let list = if lines.is_empty() {
            json!([])
        } else {
            json!([{
                "displayArtist": song.artist,
                "displayTitle": song.title,
                "lang": "und",
                "offset": 0,
                "synced": synced,
                "line": lines,
            }])
        };
        Ok(json!({ "lyricsList": { "structuredLyrics": list } }))
    }
}

fn rename_playlist(tx: &rusqlite::Connection, user_id: &str, id: &str, name: Option<&str>) -> rusqlite::Result<usize> {
    let sql = "UPDATE playlists SET name = COALESCE(?1, name) WHERE id = ?2 AND user_id = ?3";
    tx.execute(sql, params![name, id, user_id])
}

/// Leaves out what is not in the catalog.
fn places_of(catalog: &Catalog, song_ids: &[String]) -> Vec<usize> {
    let place = |id: &String| match catalog.find(id) {
        Some(Item::Song(place)) => Some(place),
        _ => None,
    };
    song_ids.iter().filter_map(place).collect()
}

fn seconds(ms: i64) -> i64 {
    (ms + 500) / 1000
}

struct SongExtra {
    starred: Option<i64>,
    played: Option<i64>,
    lufs: Option<f64>,
    true_peak_db: Option<f64>,
}

fn names_json(catalog: &Catalog, artists: &[usize]) -> Value {
    artists
        .iter()
        .map(|place| {
            let artist = &catalog.artists[*place];
            json!({ "id": artist.id, "name": artist.name })
        })
        .collect()
}

fn genres_json<'a>(genres: impl IntoIterator<Item = &'a String>) -> Value {
    genres.into_iter().map(|name| json!({ "name": name })).collect()
}

fn song_json(catalog: &Catalog, place: usize, track: &TrackDto, extra: &SongExtra) -> Value {
    let song = &catalog.songs[place];
    let album = &catalog.albums[song.album];
    let path = std::path::Path::new(&track.rel_path);
    let suffix = path.extension().and_then(|ext| ext.to_str()).unwrap_or(&track.format).to_ascii_lowercase();
    // Relative to -18 LUFS, the level of ReplayGain 2. The apps of Onritsu aim higher.
    let round = |number: f64, digits: f64| (number * digits).round() / digits;
    let gain = extra.lufs.filter(|lufs| *lufs > -70.0).map(|lufs| {
        let peak = extra.true_peak_db.map(|db| round(10f64.powf(db / 20.0), 1e6));
        json!({ "trackGain": round(-18.0 - lufs, 100.0), "trackPeak": peak })
    });
    without_nulls(json!({
        "id": track.id,
        "parent": album.id,
        "isDir": false,
        "title": track.title,
        "album": album.name,
        "albumId": album.id,
        "artist": track.artist,
        "artistId": song.artists.first().map(|place| &catalog.artists[*place].id),
        "artists": names_json(catalog, &song.artists),
        "displayArtist": track.artist,
        "albumArtists": names_json(catalog, &album.artists),
        "displayAlbumArtist": album.artist,
        "track": track.track_number,
        "discNumber": track.disc_number,
        "year": track.year,
        "genre": song.genre,
        "genres": genres_json(&song.genre),
        "coverArt": track.cover_hash,
        "size": track.file_size,
        "contentType": crate::routes::stream::mime_for_format(&track.format, path),
        "suffix": suffix,
        "duration": seconds(track.duration_ms),
        "bitRate": track.bitrate_kbps,
        "samplingRate": track.sample_rate,
        "channelCount": track.channels,
        "path": track.rel_path,
        "isVideo": false,
        "type": "music",
        "mediaType": "song",
        "created": iso_time(track.created_at),
        "starred": extra.starred.map(iso_time),
        "playCount": track.play_count,
        "played": extra.played.map(iso_time),
        "replayGain": gain,
    }))
}

fn album_plays(catalog: &Catalog, place: usize, plays: &Plays) -> Option<(i64, i64)> {
    catalog.albums[place]
        .songs
        .iter()
        .filter_map(|song| plays.get(&catalog.songs[*song].id))
        .fold(None, |sum: Option<(i64, i64)>, (count, last)| {
            let (all, latest) = sum.unwrap_or_default();
            Some((all + count, latest.max(*last)))
        })
}

fn album_json(catalog: &Catalog, place: usize, plays: &Plays) -> Value {
    let album: &Album = &catalog.albums[place];
    let played = album_plays(catalog, place, plays);
    without_nulls(json!({
        "id": album.id,
        "name": album.name,
        "artist": album.artist,
        "artistId": album.artists.first().map(|place| &catalog.artists[*place].id),
        "artists": names_json(catalog, &album.artists),
        "displayArtist": album.artist,
        "coverArt": album.cover_hash,
        "songCount": album.songs.len(),
        "duration": seconds(album.duration_ms),
        "playCount": played.map_or(0, |(count, _)| count),
        "played": played.map(|(_, last)| iso_time(last)),
        "created": iso_time(album.created_at),
        "year": album.year,
        "genre": album.genres.first(),
        "genres": genres_json(&album.genres),
    }))
}

/// An album for the older calls, which know folders instead of tags.
fn album_folder_json(catalog: &Catalog, place: usize, plays: &Plays) -> Value {
    let mut album = album_json(catalog, place, plays);
    album["parent"] = album["artistId"].clone();
    album["title"] = album["name"].clone();
    album["album"] = album["name"].clone();
    album["isDir"] = true.into();
    album["mediaType"] = "album".into();
    album
}

fn artist_json(catalog: &Catalog, place: usize) -> Value {
    let artist: &Artist = &catalog.artists[place];
    without_nulls(json!({
        "id": artist.id,
        "name": artist.name,
        "coverArt": artist.cover_hash,
        "albumCount": artist.albums.len(),
    }))
}

fn folder_artist_json(catalog: &Catalog, place: usize) -> Value {
    let artist = &catalog.artists[place];
    json!({ "id": artist.id, "name": artist.name })
}

#[cfg(test)]
mod tests;
