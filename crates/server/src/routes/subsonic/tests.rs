use super::*;
use crate::auth::{SCOPE_FULL, SCOPE_SUBSONIC, create_api_key_session, session_cookie_header};
use crate::build_app;
use crate::library::create_library;
use crate::tests::{json_body, minimal_wav_bytes, register_member, send, set_age, setup_owner_bearer, test_state};
use axum::body::Body;
use axum::http::{Request, StatusCode};
use base64::Engine;
use md5::{Digest, Md5};
use tempfile::{TempDir, tempdir};
use tower::ServiceExt;

/// Every call that only reads and needs no id.
const READS: [&str; 20] = [
    "ping", "getLicense", "tokenInfo", "getUser", "getMusicFolders", "getScanStatus", "getArtists", "getIndexes",
    "getGenres", "getRandomSongs", "search2", "search3", "getStarred", "getStarred2", "getNowPlaying", "getPlaylists",
    "getPlayQueue", "getArtistInfo2", "getAlbumInfo2", "getLyrics",
];

struct Server {
    _data: TempDir,
    music: TempDir,
    state: AppState,
    app: Router,
    token: String,
    key: String,
}

async fn body_of(res: Response) -> Vec<u8> {
    axum::body::to_bytes(res.into_body(), usize::MAX).await.unwrap().to_vec()
}

fn user_id(state: &AppState, name: &str) -> String {
    let sql = "SELECT id FROM users WHERE username = ?1";
    state.db.with_conn(|c| c.query_row(sql, [name], |r| r.get(0))).unwrap()
}

/// A shared library with these songs: path, artist, album artist, album, year, genre.
async fn server() -> Server {
    let (data, state) = test_state();
    let app = build_app(state.clone());
    let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
    let music = tempdir().unwrap();
    let songs = [
        ("1 One.wav", "Zoe feat. Ado", Some("Zoe"), Some("Duets"), Some(2001), Some("Pop")),
        ("2 Two.wav", "Zoe", Some("Zoe"), Some("Duets"), Some(2001), Some("pop")),
        ("3 Three.wav", "Ado", None, Some("Kyogen"), Some(2022), Some("J-Rock")),
        ("4 Four.wav", "Čechomor", None, None, None, None),
    ];
    for (path, ..) in songs {
        std::fs::write(music.path().join(path), minimal_wav_bytes()).unwrap();
    }
    let library = create_library(&state.db, "Music", music.path(), None, true).unwrap().id;
    scan_library(&state.db, &state.config.cache_dir(), &library).unwrap();
    state
        .db
        .with_conn(|c| {
            for (i, (path, artist, album_artist, album, year, genre)) in songs.iter().enumerate() {
                c.execute(
                    "UPDATE tracks SET title = ?2, artist = ?3, album_artist = ?4, album = ?5, year = ?6, genre = ?7,
                            track_number = ?8, created_at = ?8, duration_ms = 100000, lufs = -10.0, true_peak_db = 0.0
                     WHERE rel_path = ?1",
                    params![path, &path[2..path.len() - 4], artist, album_artist, album, year, genre, i as i64 + 1],
                )?;
            }
            Ok(())
        })
        .unwrap();
    let key = create_api_key_session(&state.db, &user_id(&state, "adam"), "Car", SCOPE_SUBSONIC).unwrap().0;
    Server { _data: data, music, state, app, token, key }
}

impl Server {
    async fn raw(&self, uri: &str) -> Response {
        send(&self.app, "GET", uri, None, None, None).await
    }

    async fn call_with(&self, key: &str, call: &str) -> Value {
        let separator = if call.contains('?') { '&' } else { '?' };
        let res = self.raw(&format!("/rest/{call}{separator}f=json&c=test&apiKey={key}")).await;
        assert_eq!(res.status(), StatusCode::OK, "{call}");
        json_body(res).await["subsonic-response"].clone()
    }

    /// The answer of a call that has to work.
    async fn get(&self, call: &str) -> Value {
        let answer = self.call_with(&self.key, call).await;
        assert_eq!(answer["status"], "ok", "{call}: {answer}");
        answer
    }

    async fn error(&self, call: &str) -> i64 {
        self.call_with(&self.key, call).await["error"]["code"].as_i64().unwrap_or(-1)
    }

    fn track(&self, title: &str) -> String {
        let sql = "SELECT id FROM tracks WHERE title = ?1";
        self.state.db.with_conn(|c| c.query_row(sql, [title], |r| r.get(0))).unwrap()
    }

    fn number(&self, sql: &str) -> i64 {
        self.state.db.with_conn(|c| c.query_row(sql, [], |r| r.get(0))).unwrap()
    }
}

fn texts(list: &Value, field: &str) -> Vec<String> {
    list.as_array().unwrap().iter().map(|item| item[field].as_str().unwrap_or_default().to_string()).collect()
}

#[tokio::test]
async fn only_a_key_for_subsonic_signs_in_and_only_here() {
    let s = server().await;
    let code = async |params: &str| {
        let res = s.raw(&format!("/rest/ping?f=json&{params}")).await;
        json_body(res).await["subsonic-response"]["error"]["code"].as_i64().unwrap_or(0)
    };
    let key = &s.key;
    let token = |secret: &str, salt: &str| hex::encode(Md5::digest(format!("{secret}{salt}")));
    let right = token(key, "c19b2d");
    let on_account = token("supersecret123", "c19b2d");
    let full = create_api_key_session(&s.state.db, &user_id(&s.state, "adam"), "all", SCOPE_FULL).unwrap().0;
    register_member(&s.app, &s.token, "eve").await;
    for (params, expected) in [
        (format!("apiKey={key}"), 0),
        (format!("u=ADAM&p={key}"), 0),
        (format!("u=adam&p=enc:{}", hex::encode(key)), 0),
        (format!("u=adam&t={right}&s=c19b2d"), 0),
        (format!("u=adam&t={}&s=c19b2d", right.to_uppercase()), 0),
        (String::new(), 10),
        ("u=adam".into(), 10),
        (format!("u=adam&t={right}"), 10),
        ("u=adam&p=supersecret123".into(), 40),
        (format!("u=adam&t={on_account}&s=c19b2d"), 40),
        (format!("u=adam&t={right}&s=other"), 40),
        (format!("u=eve&p={key}"), 40),
        (format!("u=eve&t={right}&s=c19b2d"), 40),
        (format!("u=adam&apiKey={key}"), 43),
        ("apiKey=nonsense".into(), 44),
        (format!("apiKey={full}"), 44),
        (format!("apiKey={}", s.token), 44),
    ] {
        assert_eq!(code(&params).await, expected, "{params}");
    }

    // The key opens nothing else, and the session of the web app does not count here.
    for uri in ["/api/v1/tracks", "/api/v1/auth/me", "/api/v1/now-playing"] {
        assert_eq!(send(&s.app, "GET", uri, Some(key), None, None).await.status(), StatusCode::FORBIDDEN, "{uri}");
    }
    let cookie = session_cookie_header(&s.token);
    let req = Request::builder().uri("/rest/ping?f=json").header(header::COOKIE, cookie);
    let req = req.header(header::AUTHORIZATION, format!("Bearer {}", s.token)).body(Body::empty()).unwrap();
    let answer = json_body(s.app.clone().oneshot(req).await.unwrap()).await;
    assert_eq!(answer["subsonic-response"]["error"]["code"], 10);

    s.state.db.with_conn(|c| c.execute("UPDATE users SET disabled_at = 1 WHERE username = 'adam'", [])).unwrap();
    assert_eq!(code(&format!("apiKey={key}")).await, 44);
}

#[tokio::test]
async fn keys_are_made_in_the_settings_and_go_with_the_password() {
    let s = server().await;
    let post = async |uri: &str, body: Value| send(&s.app, "POST", uri, Some(&s.token), None, Some(body)).await;
    let made = post("/api/v1/auth/api-keys", json!({ "label": "Phone", "scope": "subsonic" })).await;
    assert_eq!(made.status(), StatusCode::CREATED);
    let made = json_body(made).await;
    let key = made["token"].as_str().unwrap().to_string();
    assert_eq!(key.len(), 23, "short enough to type");
    assert_eq!(s.call_with(&key, "ping").await["status"], "ok");

    let list = json_body(send(&s.app, "GET", "/api/v1/auth/api-keys", Some(&s.token), None, None).await).await;
    assert!(!list.to_string().contains(&key));
    let uri = format!("/api/v1/auth/api-keys/{}", made["id"].as_str().unwrap());
    assert_eq!(send(&s.app, "DELETE", &uri, Some(&s.token), None, None).await.status(), StatusCode::NO_CONTENT);
    assert_eq!(s.call_with(&key, "ping").await["error"]["code"], 44);

    let change = json!({ "current_password": "supersecret123", "new_password": "supersecret124" });
    assert_eq!(json_body(post("/api/v1/auth/change-password", change).await).await["revoked_api_keys"], 1);
    assert_eq!(s.error("ping").await, 44);
}

#[tokio::test]
async fn answers_come_as_xml_or_json_from_get_and_forms() {
    let s = server().await;
    let res = s.raw(&format!("/rest/getMusicFolders.view?apiKey={}", s.key)).await;
    assert_eq!(res.headers()[header::CONTENT_TYPE], "application/xml; charset=utf-8");
    assert_eq!(res.headers()[header::CACHE_CONTROL], "no-store");
    let xml = String::from_utf8(body_of(res).await).unwrap();
    assert!(xml.starts_with("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<subsonic-response "), "{xml}");
    for part in [r#"status="ok""#, r#"version="1.16.1""#, r#"xmlns="http://subsonic.org/restapi""#, r#"name="Music"/></musicFolders>"#] {
        assert!(xml.contains(part), "{part} in {xml}");
    }

    let form = Request::builder()
        .method("POST")
        .uri("/rest/getUser?f=json")
        .header(header::CONTENT_TYPE, "application/x-www-form-urlencoded; charset=UTF-8")
        .header(header::ORIGIN, "https://player.example")
        .body(Body::from(format!("apiKey={}&username=adam", s.key)))
        .unwrap();
    let res = s.app.clone().oneshot(form).await.unwrap();
    assert_eq!(res.headers()[header::ACCESS_CONTROL_ALLOW_ORIGIN], "*");
    assert_eq!(json_body(res).await["subsonic-response"]["user"]["username"], "adam");

    // Without a key, as apps ask before they sign in.
    let res = json_body(s.raw("/rest/getOpenSubsonicExtensions?f=json").await).await;
    assert_eq!(res["subsonic-response"]["openSubsonicExtensions"][0]["name"], "apiKeyAuthentication");
    for missing in ["getPodcasts", "getBookmarks", "getShares", "getChatMessages", "nonsense"] {
        assert_eq!(s.error(missing).await, 0, "{missing}");
    }
    assert_eq!(s.error("getUser?username=eve").await, 50);
}

#[tokio::test]
async fn the_library_can_be_browsed_by_artist_and_album() {
    let s = server().await;
    let artists = s.get("getArtists").await["artists"].clone();
    assert_eq!(texts(&artists["index"], "name"), ["A", "C", "Z"]);
    let ado = &artists["index"][0]["artist"][0];
    assert_eq!((&ado["name"], &ado["albumCount"]), (&json!("Ado"), &json!(2)));

    let ado = s.get(&format!("getArtist?id={}", ado["id"].as_str().unwrap())).await["artist"].clone();
    assert_eq!(texts(&ado["album"], "name"), ["Duets", "Kyogen"]);
    let duets = s.get(&format!("getAlbum?id={}", ado["album"][0]["id"].as_str().unwrap())).await["album"].clone();
    assert_eq!((&duets["artist"], &duets["songCount"], &duets["duration"]), (&json!("Zoe"), &json!(2), &json!(200)));
    assert_eq!(texts(&duets["song"], "title"), ["One", "Two"]);

    let song = s.get(&format!("getSong?id={}", s.track("One"))).await["song"].clone();
    assert_eq!(texts(&song["artists"], "name"), ["Zoe", "Ado"]);
    assert_eq!(song["albumId"], duets["id"]);
    assert_eq!(song["artistId"], duets["artistId"]);
    assert_eq!((&song["suffix"], &song["contentType"]), (&json!("wav"), &json!("audio/wav")));
    assert_eq!(song["replayGain"], json!({ "trackGain": -8.0, "trackPeak": 1.0 }));
    assert_eq!((song.get("starred"), song.get("coverArt")), (None, None));

    // The same by folders.
    let root = s.get("getMusicFolders").await["musicFolders"]["musicFolder"][0]["id"].to_string();
    let top = s.get(&format!("getMusicDirectory?id={root}")).await["directory"].clone();
    assert_eq!(texts(&top["child"], "title"), ["Ado", "Čechomor", "Zoe"]);
    let zoe = s.get(&format!("getMusicDirectory?id={}", top["child"][2]["id"].as_str().unwrap())).await;
    assert_eq!(texts(&zoe["directory"]["child"], "title"), ["Duets"]);
    let album = s.get(&format!("getMusicDirectory?id={}", duets["id"].as_str().unwrap())).await;
    assert_eq!(texts(&album["directory"]["child"], "title"), ["One", "Two"]);
    assert_eq!(texts(&s.get("getIndexes").await["indexes"]["index"], "name"), ["A", "C", "Z"]);

    let genres = s.get("getGenres").await["genres"]["genre"].clone();
    assert_eq!(genres[1], json!({ "value": "Pop", "songCount": 2, "albumCount": 1 }));
    assert_eq!(texts(&s.get("getSongsByGenre?genre=POP").await["songsByGenre"]["song"], "title"), ["One", "Two"]);
    for (call, code) in [
        ("getAlbum", 10),
        ("getAlbum?id=x", 70),
        ("getArtist?id=x", 70),
        ("getSong?id=x", 70),
        ("getMusicDirectory?id=x", 70),
        ("getArtists?musicFolderId=1", 70),
    ] {
        assert_eq!(s.error(call).await, code, "{call}");
    }
}

#[tokio::test]
async fn album_lists_and_search_have_pages() {
    let s = server().await;
    let list = async |query: &str| texts(&s.get(&format!("getAlbumList2?{query}")).await["albumList2"]["album"], "name");
    for (query, expected) in [
        ("type=alphabeticalByName", vec!["Duets", "Kyogen", "Singles"]),
        ("type=alphabeticalByName&size=1&offset=1", vec!["Kyogen"]),
        ("type=alphabeticalByName&offset=3", vec![]),
        ("type=alphabeticalByArtist", vec!["Kyogen", "Singles", "Duets"]),
        ("type=newest", vec!["Singles", "Kyogen", "Duets"]),
        ("type=byYear&fromYear=2000&toYear=2030", vec!["Duets", "Kyogen"]),
        ("type=byYear&fromYear=2030&toYear=2000", vec!["Kyogen", "Duets"]),
        ("type=byGenre&genre=pop", vec!["Duets"]),
        ("type=frequent", vec![]),
        ("type=starred", vec![]),
    ] {
        assert_eq!(list(query).await, expected, "{query}");
    }
    assert_eq!(list("type=random").await.len(), 3);
    assert_eq!(s.error("getAlbumList2").await, 10);
    assert_eq!(s.error("getAlbumList2?type=nonsense").await, 0);
    let folders = s.get("getAlbumList?type=newest&size=1").await["albumList"]["album"][0].clone();
    assert_eq!((&folders["title"], &folders["isDir"]), (&json!("Singles"), &json!(true)));

    let found = s.get("search3?query=ado").await["searchResult3"].clone();
    assert_eq!(texts(&found["artist"], "name"), ["Ado"]);
    assert_eq!(texts(&found["album"], "name"), ["Kyogen"]);
    assert_eq!(found["song"].as_array().unwrap().len(), 2);
    // Everything, page by page, as apps do that keep a copy.
    let mut all = Vec::new();
    for offset in 0..5 {
        let page = s.get(&format!("search3?query=%22%22&songCount=1&songOffset={offset}&artistCount=0")).await;
        assert!(page["searchResult3"]["artist"].as_array().unwrap().is_empty());
        all.extend(texts(&page["searchResult3"]["song"], "title"));
    }
    all.sort();
    assert_eq!(all, ["Four", "One", "Three", "Two"]);
    assert_eq!(s.get("getRandomSongs?size=2").await["randomSongs"]["song"].as_array().unwrap().len(), 2);
    let years = s.get("getRandomSongs?fromYear=2020").await;
    assert_eq!(texts(&years["randomSongs"]["song"], "title"), ["Three"]);
}

#[tokio::test]
async fn plays_and_favorites_are_the_same_as_in_the_apps() {
    let s = server().await;
    let (one, three) = (s.track("One"), s.track("Three"));
    s.get(&format!("scrobble?id={three}&submission=false")).await;
    let playing = s.get("getNowPlaying").await["nowPlaying"]["entry"][0].clone();
    assert_eq!((&playing["title"], &playing["playerName"]), (&json!("Three"), &json!("test")));
    assert_eq!(s.number("SELECT COUNT(*) FROM play_events"), 0);

    // Sent twice, as apps do after a lost connection.
    for _ in 0..2 {
        s.get(&format!("scrobble?id={three}&time=1700000000000&id={one}&time=1700000200000")).await;
    }
    s.get(&format!("scrobble?id={three}")).await;
    assert_eq!(s.number("SELECT COUNT(*) FROM play_events WHERE completed = 1 AND source = 'test'"), 3);
    assert_eq!(s.number("SELECT MIN(started_at) FROM play_events"), 1_700_000_000);
    assert_eq!(texts(&s.get("getAlbumList2?type=frequent").await["albumList2"]["album"], "name"), ["Kyogen", "Duets"]);
    assert_eq!(texts(&s.get("getTopSongs?artist=Ado").await["topSongs"]["song"], "title"), ["Three", "One"]);
    let song = s.get(&format!("getSong?id={one}")).await["song"].clone();
    assert_eq!((&song["playCount"], &song["played"]), (&json!(1), &json!("2023-11-14T22:16:40Z")));

    s.get(&format!("star?id={one}")).await;
    assert_eq!(texts(&s.get("getStarred2").await["starred2"]["song"], "title"), ["One"]);
    assert!(s.get("getStarred").await["starred"]["song"][0]["starred"].is_string());
    s.get(&format!("unstar?id={one}")).await;
    assert!(s.get("getStarred2").await["starred2"]["song"].as_array().unwrap().is_empty());
    let album = song["albumId"].as_str().unwrap();
    for (call, code) in [
        (format!("star?albumId={album}"), 0),
        (format!("star?id={one}&id={album}"), 0),
        ("star?id=x".to_string(), 70),
        (format!("star?id={one}&id=x"), 70),
        ("star".to_string(), 10),
        ("scrobble?id=x".to_string(), 70),
    ] {
        assert_eq!(s.error(&call).await, code, "{call}");
    }
    assert_eq!(s.number("SELECT COUNT(*) FROM favorites"), 0);
    let similar = s.get(&format!("getSimilarSongs2?id={one}")).await["similarSongs2"]["song"].clone();
    let mut similar = texts(&similar, "title");
    similar.sort();
    assert_eq!(similar, ["Three", "Two"]);
}

#[tokio::test]
async fn playlists_can_be_made_changed_and_deleted() {
    let s = server().await;
    let [one, two, three] = ["One", "Two", "Three"].map(|title| s.track(title));
    let made = s.get(&format!("createPlaylist?name=Road%20%26%20Rain&songId={one}&songId={two}&songId=x")).await;
    let id = made["playlist"]["id"].as_str().unwrap().to_string();
    assert_eq!((&made["playlist"]["name"], &made["playlist"]["duration"]), (&json!("Road & Rain"), &json!(200)));

    s.get(&format!("updatePlaylist?playlistId={id}&name=Rain&songIdToAdd={three}&songIndexToRemove=0")).await;
    let list = s.get(&format!("getPlaylist?id={id}")).await["playlist"].clone();
    assert_eq!((&list["name"], texts(&list["entry"], "title")), (&json!("Rain"), vec!["Two".into(), "Three".into()]));
    s.get(&format!("createPlaylist?playlistId={id}&songId={three}")).await;
    let all = s.get("getPlaylists").await["playlists"]["playlist"].clone();
    assert_eq!((&all[0]["name"], &all[0]["songCount"], &all[0]["owner"]), (&json!("Rain"), &json!(1), &json!("adam")));

    let (eve, _) = register_member(&s.app, &s.token, "eve").await;
    let eve_key = create_api_key_session(&s.state.db, &user_id(&s.state, "eve"), "k", SCOPE_SUBSONIC).unwrap().0;
    for call in ["getPlaylist?id=", "deletePlaylist?id=", "updatePlaylist?name=x&playlistId=", "createPlaylist?playlistId="] {
        assert_eq!(s.call_with(&eve_key, &format!("{call}{id}")).await["error"]["code"], 70, "{call}");
    }
    assert_eq!(send(&s.app, "GET", "/api/v1/tracks", Some(&eve), None, None).await.status(), StatusCode::OK);
    assert_eq!(s.error("createPlaylist").await, 10);
    assert_eq!(s.error(&format!("createPlaylist?name={}", "a".repeat(121))).await, 0);
    s.get(&format!("deletePlaylist?id={id}")).await;
    assert!(s.get("getPlaylists").await["playlists"]["playlist"].as_array().unwrap().is_empty());
}

#[tokio::test]
async fn a_private_library_stays_private() {
    let s = server().await;
    let adam = user_id(&s.state, "adam");
    s.state.db.with_conn(|c| c.execute("UPDATE libraries SET is_shared = 0, owner_user_id = ?1", [&adam])).unwrap();
    register_member(&s.app, &s.token, "eve").await;
    let eve = create_api_key_session(&s.state.db, &user_id(&s.state, "eve"), "k", SCOPE_SUBSONIC).unwrap().0;

    let song = s.get(&format!("getSong?id={}", s.track("One"))).await["song"].clone();
    let [id, album, artist] = ["id", "albumId", "artistId"].map(|field| song[field].as_str().unwrap().to_string());
    let folder = s.get("getMusicFolders").await["musicFolders"]["musicFolder"][0]["id"].to_string();
    for call in READS {
        let answer = s.call_with(&eve, call).await;
        assert_eq!(answer["status"], "ok", "{call}");
        assert!(!answer.to_string().contains("Zoe"), "{call}: {answer}");
        assert_eq!(s.get(call).await["status"], "ok");
    }
    for call in [
        format!("getSong?id={id}"),
        format!("getAlbum?id={album}"),
        format!("getArtist?id={artist}"),
        format!("getMusicDirectory?id={folder}"),
        format!("getAlbumList2?type=newest&musicFolderId={folder}"),
        format!("stream?id={id}"),
        format!("download?id={id}"),
        format!("getCoverArt?id={album}"),
        format!("getLyricsBySongId?id={id}"),
        format!("getSimilarSongs?id={id}"),
        format!("star?id={id}"),
        format!("scrobble?id={id}"),
    ] {
        assert_eq!(s.call_with(&eve, &call).await["error"]["code"], 70, "{call}");
    }
    assert_eq!(s.call_with(&eve, "startScan").await["error"]["code"], 50);
    assert_eq!(s.get("startScan").await["scanStatus"]["scanning"], true);
}

#[tokio::test]
async fn songs_covers_and_lyrics_can_be_fetched() {
    let s = server().await;
    let id = s.track("One");
    let get = async |call: &str| s.raw(&format!("/rest/{call}&apiKey={}", s.key)).await;
    let original = std::fs::read(s.music.path().join("1 One.wav")).unwrap();
    for call in ["stream?id=", "stream?format=raw&maxBitRate=64&id=", "download?id="] {
        let res = get(&format!("{call}{id}")).await;
        assert_eq!(res.headers()[header::CONTENT_TYPE], "audio/wav", "{call}");
        assert_eq!(body_of(res).await, original, "{call}");
    }
    for (format, kind) in [("mp3", "audio/mpeg"), ("opus", "audio/ogg")] {
        let res = get(&format!("stream?id={id}&format={format}&maxBitRate=64")).await;
        assert_eq!(res.headers()[header::CONTENT_TYPE], kind);
        assert!(!body_of(res).await.is_empty());
    }

    // Another song, which gets a cover.
    let fixtures = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../core/tests/fixtures");
    let path = s.music.path().join("cover.mp3");
    std::fs::copy(fixtures.join("tagged.mp3"), &path).unwrap();
    set_age(&path, 3600);
    let library: String = s.state.db.with_conn(|c| c.query_row("SELECT id FROM libraries", [], |r| r.get(0))).unwrap();
    scan_library(&s.state.db, &s.state.config.cache_dir(), &library).unwrap();
    let sql = "SELECT id FROM tracks WHERE rel_path = 'cover.mp3'";
    let with_cover: String = s.state.db.with_conn(|c| c.query_row(sql, [], |r| r.get(0))).unwrap();
    let mut png = std::io::Cursor::new(Vec::new());
    image::DynamicImage::new_rgb8(8, 8).write_to(&mut png, image::ImageFormat::Png).unwrap();
    let cover = json!({ "cover_base64": base64::engine::general_purpose::STANDARD.encode(png.into_inner()) });
    let uri = format!("/api/v1/tracks/{with_cover}");
    assert_eq!(send(&s.app, "PATCH", &uri, Some(&s.token), None, Some(cover)).await.status(), StatusCode::OK);
    let song = s.get(&format!("getSong?id={with_cover}")).await["song"].clone();
    let text = |field: &str| song[field].as_str().unwrap().to_string();
    for (cover, forever) in [(text("coverArt"), true), (text("id"), false), (text("albumId"), false), (text("artistId"), false)] {
        let res = get(&format!("getCoverArt?size=100&id={cover}")).await;
        assert!(res.headers()[header::CONTENT_TYPE].to_str().unwrap().starts_with("image/"), "{cover}");
        assert_eq!(res.headers()[header::CACHE_CONTROL].to_str().unwrap().contains("immutable"), forever);
    }
    assert_eq!(s.error(&format!("getCoverArt?id={id}")).await, 70);
    assert_eq!(s.error("stream?id=x").await, 70);

    std::fs::write(s.music.path().join("1 One.lrc"), "[00:01.50]First\n[00:03.00]Second").unwrap();
    let lyrics = s.get(&format!("getLyricsBySongId?id={id}")).await["lyricsList"]["structuredLyrics"][0].clone();
    assert_eq!(lyrics["line"], json!([{ "start": 1500, "value": "First" }, { "start": 3000, "value": "Second" }]));
    assert_eq!(s.get("getLyrics?artist=zoe&title=ONE").await["lyrics"]["value"], "First\nSecond");
    assert_eq!(s.get("getLyrics?artist=zoe&title=Two").await["lyrics"]["value"], "");
    let none = s.get(&format!("getLyricsBySongId?id={}", s.track("Two"))).await;
    assert_eq!(none["lyricsList"]["structuredLyrics"], json!([]));
}

#[tokio::test]
async fn a_queue_goes_on_in_another_app() {
    let s = server().await;
    assert_eq!(s.get("getPlayQueue").await.get("playQueue"), None);
    let [one, two] = ["One", "Two"].map(|title| s.track(title));
    s.get(&format!("savePlayQueue?id={two}&id={one}&current={one}&position=4200")).await;
    let queue = s.get("getPlayQueue").await["playQueue"].clone();
    assert_eq!(texts(&queue["entry"], "title"), ["Two", "One"]);
    assert_eq!((&queue["current"], &queue["position"], &queue["changedBy"]), (&json!(one), &json!(4200), &json!("test")));
    s.get("savePlayQueue").await;
    assert_eq!(s.get("getPlayQueue").await.get("playQueue"), None);
}
