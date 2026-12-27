use crate::AppState;
use crate::auth::AuthUser;
use crate::routes::internal_error;
use crate::routes::playlists::track_visible_with_conn;
use crate::wanted::{self, Imported};
use axum::Json;
use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use serde::Deserialize;

#[derive(Deserialize)]
pub struct WantedQuery {
    pub playlist: Option<String>,
}

#[derive(Deserialize)]
pub struct TakeRequest {
    pub track_id: String,
}

pub async fn import(State(state): State<AppState>, user: AuthUser, Json(data): Json<Imported>) -> Response {
    let db = state.db.clone();
    match tokio::task::spawn_blocking(move || wanted::import(&db, &user.id, &data)).await {
        Ok(Ok(report)) => (StatusCode::OK, Json(report)).into_response(),
        Ok(Err(err)) => internal_error("import", err),
        Err(err) => internal_error("import", err),
    }
}

pub async fn list_wanted(State(state): State<AppState>, user: AuthUser, Query(query): Query<WantedQuery>) -> Response {
    match state.db.read(|c| wanted::list(c, &user.id, query.playlist.as_deref())).await {
        Ok(songs) => (StatusCode::OK, Json(serde_json::json!({ "songs": songs }))).into_response(),
        Err(err) => internal_error("list_wanted", err),
    }
}

pub async fn take_track(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(body): Json<TakeRequest>,
) -> Response {
    let res = state.db.with_tx(|tx| {
        Ok(track_visible_with_conn(tx, &user.id, &body.track_id)? && wanted::take(tx, &user.id, &id, &body.track_id)?)
    });
    answer(res, "take_track")
}

pub async fn remove_wanted(State(state): State<AppState>, user: AuthUser, Path(id): Path<String>) -> Response {
    answer(state.db.with_tx(|tx| wanted::remove(tx, &user.id, &id)), "remove_wanted")
}

fn answer(res: rusqlite::Result<bool>, context: &str) -> Response {
    match res {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => (StatusCode::NOT_FOUND, Json(serde_json::json!({ "error": "not_found" }))).into_response(),
        Err(err) => internal_error(context, err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::library::{create_library, now_unix, scan_library};
    use crate::tests::{json_body, minimal_wav_bytes, send, setup_owner_bearer, test_state};
    use axum::Router;
    use onritsu_core::{TagUpdate, write_track_tags};
    use serde_json::{Value, json};

    struct Fixture {
        _data: tempfile::TempDir,
        music: tempfile::TempDir,
        state: AppState,
        app: Router,
        token: String,
        library: String,
    }

    impl Fixture {
        /// A library with these songs of Vela.
        async fn new(titles: &[&str]) -> Self {
            let (data, state) = test_state();
            let music = tempfile::tempdir().unwrap();
            let app = crate::build_app(state.clone());
            let token = setup_owner_bearer(&app, "adam", "supersecret123").await;
            let library = create_library(&state.db, "Music", music.path(), None, true).unwrap().id;
            let f = Self { _data: data, music, state, app, token, library };
            for title in titles {
                f.add_file(title);
            }
            f.scan();
            f
        }

        fn add_file(&self, title: &str) {
            let path = self.music.path().join(format!("{title}.wav"));
            std::fs::write(&path, minimal_wav_bytes()).unwrap();
            let tags = TagUpdate { title: Some(title.into()), artist: Some("Vela".into()), ..Default::default() };
            write_track_tags(&path, &tags).unwrap();
            // A file that was changed just now cannot be edited yet.
            let hour_ago = std::time::SystemTime::now() - std::time::Duration::from_secs(3600);
            std::fs::File::options().append(true).open(&path).unwrap().set_modified(hour_ago).unwrap();
        }

        fn scan(&self) {
            scan_library(&self.state.db, &self.state.config.cache_dir(), &self.library).unwrap();
        }

        async fn call(&self, method: &str, uri: &str, body: Value) -> (StatusCode, Value) {
            let res = send(&self.app, method, &format!("/api/v1{uri}"), Some(&self.token), None, Some(body)).await;
            let status = res.status();
            (status, if status == StatusCode::NO_CONTENT { Value::Null } else { json_body(res).await })
        }

        async fn import(&self, data: Value) -> Value {
            let (status, report) = self.call("POST", "/import", data).await;
            assert_eq!(status, StatusCode::OK, "{report}");
            report
        }

        async fn titles(&self, uri: &str, list: &str) -> Vec<String> {
            let (status, body) = self.call("GET", uri, Value::Null).await;
            assert_eq!(status, StatusCode::OK, "{body}");
            body[list].as_array().unwrap().iter().map(|t| t["title"].as_str().unwrap().to_string()).collect()
        }

        async fn wanted(&self) -> Vec<Value> {
            self.call("GET", "/wanted-songs", Value::Null).await.1["songs"].as_array().unwrap().clone()
        }

        async fn playlist_id(&self, name: &str) -> String {
            let (_, body) = self.call("GET", "/playlists", Value::Null).await;
            let found: Vec<&Value> = body["playlists"].as_array().unwrap().iter().filter(|p| p["name"] == name).collect();
            assert_eq!(found.len(), 1, "{body}");
            found[0]["id"].as_str().unwrap().to_string()
        }

        fn count(&self, sql: &str) -> i64 {
            self.state.db.with_conn(|c| c.query_row(sql, [], |r| r.get(0))).unwrap()
        }

        fn id_of(&self, title: &str) -> String {
            self.state.db.with_conn(|c| c.query_row("SELECT id FROM tracks WHERE title = ?1", [title], |r| r.get(0))).unwrap()
        }
    }

    /// Two songs that are there and two that are not, with a playlist of all in this order.
    fn export() -> Value {
        let end = now_unix() - 86_400;
        json!({
            "songs": [["Glass", "Vela", "Clear"], ["Copper - Remastered 2011", "Vela", null], ["Iron", "Vela", null], ["Zinc", "Vela", null]],
            "playlists": [{ "name": "Metal", "songs": [2, 0, 3, 1] }],
            "favorites": [3, 0],
            "plays": [
                [0, end, 90_000, 0], [0, end + 600, 20_000, 2],
                [3, end, 50_000, 1], [3, end + 60, 50_000, 0], [3, end + 120, 50_000, 2], [2, end, 50_000, 1],
                [9, end, 100, 1], [0, 5, 100, 1]
            ],
        })
    }

    #[tokio::test]
    async fn missing_songs_keep_their_place_until_they_are_there() {
        let f = Fixture::new(&["Glass", "Copper"]).await;
        let report = f.import(export()).await;
        assert_eq!(
            report,
            json!({ "playlists": 1, "songs": { "matched": 2, "total": 4 }, "plays": { "matched": 2, "total": 6 } })
        );
        let playlist = f.playlist_id("Metal").await;
        let tracks = format!("/playlists/{playlist}");
        assert_eq!(f.titles(&tracks, "tracks").await, ["Glass", "Copper"]);
        assert_eq!(f.titles(&format!("/wanted-songs?playlist={playlist}"), "songs").await, ["Iron", "Zinc"]);
        let wanted = f.wanted().await;
        let shown: Vec<_> = wanted.iter().map(|w| (w["title"].as_str().unwrap(), w["plays"].as_i64().unwrap(), w["is_favorite"] == true)).collect();
        assert_eq!(shown, [("Zinc", 2, true), ("Iron", 1, false)]);
        assert_eq!(f.titles("/smart-playlists/favorites", "tracks").await, ["Glass"]);

        // The order changes and a song is added, while two of the four are not there.
        let ids = json!({ "track_ids": [f.id_of("Copper"), f.id_of("Glass")] });
        assert_eq!(f.call("PUT", &format!("{tracks}/tracks"), ids).await.1, json!({ "skipped": [] }));
        f.add_file("Tin");
        f.scan();
        f.call("POST", &format!("{tracks}/tracks"), json!({ "track_ids": [f.id_of("Tin")] })).await;

        f.add_file("Iron");
        f.add_file("Zinc");
        f.scan();
        assert_eq!(f.titles(&tracks, "tracks").await, ["Iron", "Copper", "Glass", "Zinc", "Tin"]);
        assert_eq!(f.titles("/smart-playlists/favorites", "tracks").await, ["Zinc", "Glass"]);
        assert_eq!(f.wanted().await, Vec::<Value>::new());
        assert_eq!(f.count("SELECT COUNT(*) FROM wanted_songs"), 0);
        assert_eq!(f.count("SELECT COUNT(*) FROM wanted_plays"), 0);
        assert_eq!(f.count("SELECT COUNT(*) FROM play_events"), 6);
        let (_, zinc) = f.call("GET", &format!("/tracks/{}", f.id_of("Zinc")), Value::Null).await;
        assert_eq!((&zinc["play_count"], &zinc["is_favorite"]), (&json!(2), &json!(true)));
        // One was heard to the end, one nearly, and the third was skipped.
        assert_eq!(f.count("SELECT COUNT(*) FROM play_events p JOIN tracks t ON t.id = p.track_id WHERE t.title = 'Zinc' AND completed = 1"), 2);

        // The same data again changes nothing, neither now nor for a renamed playlist.
        f.call("PATCH", &tracks, json!({ "name": "Heavy" })).await;
        let report = f.import(export()).await;
        assert_eq!(report["songs"], json!({ "matched": 4, "total": 4 }));
        assert_eq!(f.titles(&tracks, "tracks").await, ["Iron", "Copper", "Glass", "Zinc", "Tin"]);
        assert_eq!(f.count("SELECT COUNT(*) FROM play_events"), 6);
        assert_eq!(f.count("SELECT COUNT(*) FROM playlists"), 1);
    }

    #[tokio::test]
    async fn the_same_play_in_two_lists_counts_once() {
        let f = Fixture::new(&["Glass"]).await;
        let minute = (now_unix() - 86_400) / 60 * 60;
        let short = |song: usize| json!([song, minute, 60_000, 0]);
        let full = |song: usize| json!([song, minute + 41, 60_000, 2]);
        let songs = json!([["Glass", "Vela", null], ["Iron", "Vela", null]]);
        // Both at once, and the full list before and after the short one.
        for plays in [json!([short(0), full(0), full(1), short(1)]), json!([short(0), short(1)]), json!([full(0), full(1)])] {
            let report = f.import(json!({ "songs": songs, "plays": plays })).await;
            assert_eq!(report["plays"], json!({ "matched": 1, "total": 2 }));
            assert_eq!(f.count("SELECT COUNT(*) FROM play_events WHERE skipped = 1 AND completed = 0"), 1);
            assert_eq!(f.count("SELECT COUNT(*) FROM wanted_plays WHERE how_it_ended = 2"), 1);
        }
        assert_eq!(f.count("SELECT COUNT(*) FROM play_events"), 1);
        assert_eq!(f.count("SELECT COUNT(*) FROM wanted_plays"), 1);
        // Nobody asked for a song that was only heard.
        assert_eq!(f.wanted().await, Vec::<Value>::new());
        f.add_file("Iron");
        f.scan();
        assert_eq!(f.count("SELECT COUNT(*) FROM play_events"), 2);
    }

    #[tokio::test]
    async fn a_song_can_be_chosen_whatever_its_name_is() {
        let f = Fixture::new(&["Glass", "Something else"]).await;
        f.import(export()).await;
        let playlist = f.playlist_id("Metal").await;
        let iron = f.wanted().await.iter().find(|w| w["title"] == "Iron").unwrap()["id"].as_str().unwrap().to_string();
        let uri = format!("/wanted-songs/{iron}/track");
        assert_eq!(f.call("POST", &uri, json!({ "track_id": "nope" })).await.0, StatusCode::NOT_FOUND);
        let chosen = json!({ "track_id": f.id_of("Something else") });
        assert_eq!(f.call("POST", &uri, chosen.clone()).await.0, StatusCode::NO_CONTENT);
        assert_eq!(f.titles(&format!("/playlists/{playlist}"), "tracks").await, ["Something else", "Glass"]);
        assert_eq!(f.call("POST", &uri, chosen).await.0, StatusCode::NOT_FOUND);

        // New tags can make a song the one that was missing.
        let tags = json!({ "title": "Zinc", "artist": "Vela" });
        assert_eq!(f.call("PATCH", &format!("/tracks/{}", f.id_of("Something else")), tags).await.0, StatusCode::OK);
        assert_eq!(f.titles("/wanted-songs", "songs").await, ["Copper - Remastered 2011"]);
        assert_eq!(f.titles("/smart-playlists/favorites", "tracks").await, ["Zinc", "Glass"]);
    }

    #[tokio::test]
    async fn removed_songs_leave_nothing_but_their_plays() {
        let f = Fixture::new(&["Glass"]).await;
        f.import(export()).await;
        let playlist = f.playlist_id("Metal").await;
        let id = |title: &str| f.state.db.with_conn(|c| c.query_row("SELECT id FROM wanted_songs WHERE title = ?1", [title], |r| r.get::<_, String>(0))).unwrap();

        // Out of a playlist it is still a favorite.
        let ids = json!({ "track_ids": [id("Zinc"), id("Copper - Remastered 2011")] });
        assert_eq!(f.call("DELETE", &format!("/playlists/{playlist}/tracks"), ids).await.0, StatusCode::NO_CONTENT);
        assert_eq!(f.titles("/wanted-songs", "songs").await, ["Zinc", "Iron"]);
        assert_eq!(f.count("SELECT COUNT(*) FROM wanted_songs"), 2);
        let zinc = format!("/wanted-songs/{}", id("Zinc"));
        assert_eq!(f.call("DELETE", &zinc, Value::Null).await.0, StatusCode::NO_CONTENT);
        assert_eq!(f.titles("/wanted-songs", "songs").await, ["Iron"]);
        assert_eq!(f.call("DELETE", "/wanted-songs/nope", Value::Null).await.0, StatusCode::NOT_FOUND);

        f.call("DELETE", &format!("/playlists/{playlist}"), Value::Null).await;
        assert_eq!(f.wanted().await, Vec::<Value>::new());
        assert_eq!(f.count("SELECT COUNT(*) FROM wanted_plays"), 4);
    }

    #[tokio::test]
    async fn nobody_sees_or_gets_the_songs_of_others() {
        let f = Fixture::new(&["Glass"]).await;
        f.import(export()).await;
        let playlist = f.playlist_id("Metal").await;
        let iron = f.wanted().await.iter().find(|w| w["title"] == "Iron").unwrap()["id"].as_str().unwrap().to_string();
        let (_, invite) = f.call("POST", "/admin/invites", json!({ "role": "member", "max_uses": 1 })).await;
        let account = json!({ "invite_code": invite["code"], "username": "eva", "password": "supersecret456", "mode": "bearer" });
        let eva = json_body(send(&f.app, "POST", "/api/v1/auth/register", None, None, Some(account)).await).await;
        let f = Fixture { token: eva["token"].as_str().unwrap().to_string(), ..f };

        assert_eq!(f.wanted().await, Vec::<Value>::new());
        assert_eq!(f.titles(&format!("/wanted-songs?playlist={playlist}"), "songs").await, Vec::<String>::new());
        for (method, uri) in [("DELETE", format!("/wanted-songs/{iron}")), ("POST", format!("/wanted-songs/{iron}/track"))] {
            assert_eq!(f.call(method, &uri, json!({ "track_id": f.id_of("Glass") })).await.0, StatusCode::NOT_FOUND);
        }
        f.import(export()).await;
        assert_ne!(f.playlist_id("Metal").await, playlist);
        assert_eq!(f.count("SELECT COUNT(*) FROM wanted_songs"), 6);
    }

    /// Fifteen years of listening.
    #[tokio::test]
    async fn a_long_history_fits() {
        let f = Fixture::new(&["Glass"]).await;
        let songs: Vec<_> = (0..5_000).map(|i| json!([format!("Song {i}"), format!("Artist {}", i % 700), "Album"])).collect();
        let end = now_unix() - 100_000 * 300;
        let plays: Vec<_> = (0..100_000).map(|i| json!([i % 5_000, end + i * 300, 180_000, 1])).collect();
        let start = std::time::Instant::now();
        let report = f.import(json!({ "songs": songs, "favorites": [1, 2, 3], "plays": plays })).await;
        println!("imported in {:?}", start.elapsed());
        assert_eq!(report["plays"], json!({ "matched": 0, "total": 100_000 }));
        assert_eq!(f.wanted().await[0]["plays"], 20);
    }
}
