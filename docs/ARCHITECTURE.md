# Onritsu Architecture

## 1. System Overview

1. **`crates/core` (`onritsu-core`)**: Rust library for reading and writing audio tags and covers (`lofty`), scanning folders, and the loudness and gain math. Used by the server and by the Android JNI library.
2. **`crates/core-ffi` (`onritsu-core-ffi`)**: thin JNI layer (`jni` crate, no UniFFI) with one job: writing tags and covers into local files on Android. `scripts/build-android-ffi.sh` builds `libonritsu_core_ffi.so` for `arm64-v8a`, `armeabi-v7a` and `x86_64` into `android/app/src/main/jniLibs`. An APK built without it runs, but cannot edit tags of local files.
3. **`crates/server` (`onritsu-server`)**: one Axum binary that embeds `web/dist`, keeps its state in SQLite, runs the background workers (folder watcher, loudness and waveform analysis, transcode cache) and serves the REST API under `/api/v1`. `ffmpeg` and `ffprobe` are called as external programs.
4. **`web/`**: static Svelte 5 + TypeScript app, installable as a PWA. Playback through the Web Audio API with two decks (preloading and crossfade), per-track gain, a 10-band equalizer, speed control and Media Session integration.
5. **`android/`**: Kotlin, Jetpack Compose, Media3 (ExoPlayer and MediaSession), Room and a Glance widget. Plays music on the phone without a server, and syncs with a server when one is connected.

### Web and Android

Library, playlists, favorites, plays and tag edits work the same in both apps. Intended differences:

- **Web only:** sign-up with an invite, users, invites, library members, API keys, adding and removing libraries, deleting tracks on the server.
- **Offline copies:** single songs or all of them on Android. On the web all or none: `keep.svelte.ts` stores them in the browser, `sw.js` plays them, and `snapshot.ts` answers the lists without the server. Changes need the server there.
- **Android only:** local music without a server, export and import of the local library data, home screen widget, Android Auto.
- **Equalizer:** 10 fixed bands on the web. On Android the number and frequencies of the bands come from the phone's audio driver.
- **Loudness of local files on Android** is measured on the phone, the server is not involved.

## 2. Database Schema

SQLite at `<data_dir>/onritsu.db`, WAL mode, foreign keys on. Every write of more than one statement runs in a transaction. IDs are UUIDv7 strings, timestamps are Unix seconds. Migrations run on startup; a server refuses to open a database from a newer version. Current schema version: 6.

- `users (id, username, password_hash, role, created_at, disabled_at)`: roles `owner`, `admin`, `member`
- `sessions (token_hash, user_id, kind, label, created_at, last_used_at, expires_at, scope, scope_library_id, secret)`: kinds `cookie`, `bearer`, `api_key`; scopes `full`, `now_playing`, `subsonic`, `upload` (bound to one library). Only `subsonic` keys have a `secret`, the key itself
- `invites (code_hash, created_by, role, max_uses, uses, expires_at, created_at)`
- `libraries (id, name, root_path, owner_user_id, is_shared, created_at)`
- `library_members (library_id, user_id, permission)`: `read` or `write`
- `tracks (id, library_id, rel_path, file_size, mtime, format, duration_ms, bitrate_kbps, sample_rate, channels, title, artist, album_artist, album, track_number, disc_number, year, genre, cover_hash, lufs, true_peak_db, replay_gain_db, waveform_blob, created_at, updated_at, missing_since, loudness_failed_at, waveform_failed_at, public_cover_url)`: `public_cover_url` is a link to the cover that anyone can open, for services that cannot reach the server, such as Discord. An importer sets it, and another cover in the file clears it
- `playlists (id, user_id, name, is_system, system_kind, sort_order, created_at, updated_at)`
- `playlist_tracks (playlist_id, track_id, position, added_at)`
- `wanted_songs (id, user_id, song_key, title, artist, album, favorited_at)`: songs of an import that are in no library of the user yet
- `wanted_entries (playlist_id, wanted_id, position)`: their places in playlists, counted together with `playlist_tracks`
- `wanted_plays (id, wanted_id, started_at, listened_ms, how_it_ended)`: 0 for unknown, 1 for played to the end, 2 for skipped
- `favorites (user_id, track_id, created_at)`
- `play_events (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)`
- `now_playing (user_id, track_id, position_ms, speed, playing, source, updated_at)`
- `play_queues (user_id, track_ids, current_track_id, position_ms, changed_at, changed_by)`: what Subsonic apps save to go on elsewhere
- `lyrics_cache (track_id, source, found, instrumental, synced_json, plain_text, fetched_at)`
- `importers (id, name, base_url, shared_secret, enabled, created_at)`

### Missing, moved and unavailable files

A scan does not delete a track because its file is gone. The row gets `missing_since` and disappears from every listing, count, playlist, stats list and stream, while its playlist entries, favorites and plays stay in the database. When the file is back, so is everything else (`restored`). A file that was renamed or moved inside the library keeps its track ID (`moved`). If it moves to the path of a missing track with the same song, it takes over the playlist entries, favorites and plays of that track. Network drives are also scanned every 10 minutes, because changes made by other machines cause no event.

If the root folder of a library is missing, empty after it had tracks, or unreadable, nothing in the database changes, and the library reports `available: false`.

## 3. REST API (`/api/v1`)

Everything except `/health`, `/setup/status`, `/setup`, `/auth/login` and `/auth/register` needs the HttpOnly cookie `onritsu_session` or `Authorization: Bearer <token>`.

### Errors

Errors are JSON, `{"error": "<code>"}`, with extra fields where listed below. A request body that cannot be parsed gets 400 or 422 with plain text, and some 404 and 405 answers have no body.

| Status | Meaning |
| --- | --- |
| 401 | No valid session, or `invalid_credentials` from `POST /auth/login` |
| 403 | Signed in, but not allowed. `insufficient_scope`: the token does not cover this request. |
| 409 | Conflict, for example `library_unavailable` or `file_changed` |
| 413 | `payload_too_large` |
| 422 | Understood, but unusable, for example `no_valid_audio` |
| 429 | Login locked, with `retry_after_secs` |
| 500 | `internal_error`. Details are only in the server log. |

Changes sent with the session cookie from a page of another origin are 403 `foreign_origin`. Requests with a Bearer token or without `Origin` are not checked.

### System and accounts

- `GET /health`: `status`, `name`, `version`, `api_version`, `min_app_api_version`, `server_id`, `setup_required`. No library data. `server_id` is made up once and stays, so an app recognises the server at another address. The Android app compares the two numbers with its own before signing in and before every sync, and says which side is too old. `api_version` goes up when the app needs something new from the server, `min_app_api_version` when older apps stop working.
- `GET /status`: version, schema version, track and analysis counts, cache size
- `GET /setup/status`, `POST /setup`: first owner account and library, only while no user exists
- `POST /auth/login`: `{username, password, mode: "cookie"|"bearer"}`. Failed attempts lock the pair of username and client address, not the username alone.
- `POST /auth/logout`, `GET /auth/me`, `POST /auth/register` (invite code)
- `POST /auth/change-password`: a wrong current password is 403 `invalid_current_password`. Otherwise 200 with `revoked_api_keys`: all API keys with the scopes `full` and `subsonic` are deleted, `now_playing` keys and upload tokens of importers stay. `onritsu-server reset-password <username>` does the same on the command line and signs the account out.
- `GET/POST /auth/api-keys`, `DELETE /auth/api-keys/{id}`: `scope` is `full` (default), `now_playing`, which can only call `GET /now-playing`, or `subsonic`, which can only use `/rest`
- `GET/POST /admin/invites`, `DELETE /admin/invites/{id}`
- `GET /admin/users`, `PATCH/DELETE /admin/users/{id}`

The client address is the peer of the connection. If that peer is listed in `ONRITSU_TRUSTED_PROXIES`, it is taken from `X-Forwarded-For`.

### Libraries

- `GET /libraries`: each item has `can_write` (scan, upload, edit tags, delete tracks), `can_manage` (delete the library, manage members) and `available`. Members with `write` get `can_write`. `can_manage` is for the library's owner, and for admins on shared or ownerless libraries. `root_path` is an empty string unless the user is an admin, the owner of the server or the owner of the library.
- `POST /libraries` (admins), `DELETE /libraries/{id}`
- `GET/POST /libraries/{id}/members`, `DELETE /libraries/{id}/members/{user_id}`
- `POST /libraries/{id}/scan`: report with `added`, `updated`, `removed`, `skipped`, `errors`, `moved`, `restored`. `removed` counts tracks that were hidden. 409 `library_unavailable` if the root folder is missing, unreadable or unexpectedly empty; uploads, tag edits and track deletion answer the same.
- `POST /libraries/{id}/upload`: multipart audio files, optional `subfolder`. Existing files are never overwritten: other content under the same name becomes `name (2).ext`, identical content is skipped. The reply lists `uploaded` (final relative paths), `duplicates`, `failed` and `failed_details` (`{name, error}` with `unsupported_format`, `unreadable_audio`, `write_failed` or `too_large`). 201 if something is new, 200 if there were only duplicates, 422 `no_valid_audio` if nothing was usable. The 422 reply lists the failures too.

### Tracks

- `GET /tracks`: filters `library_id`, `artist`, `album`, `album_artist`, `no_album`, `folder`, `q`, `favorites`, and `limit`, `offset`. `artist` finds every song the artist is on, whatever the case
- `GET /artists`, `GET /albums`: with `cover_track_id` and the matching `cover_hash`
- **Several artists:** `artist` is the name as it is in the file, such as "A, B & C". Songs with more than one artist also have `artists`, and `/artists`, the filter and the stats count them for each. Commas, `;`, "feat." and the like always separate. "A & B" only does when the library has songs of A or B alone, because it can be the name of one act. `crates/server/src/artists.rs` and `Artists.kt` do the same, `web/src/lib/artists.vectors.json` tests both
- `GET /folders`
- `GET /tracks/{id}`: 404 `track_not_found` for a deleted track, 404 `audio_file_missing` while only its file is gone
- `DELETE /tracks/{id}`: deletes the file. 409 `file_changed` if the file is missing or is not the one in the database. The server then scans the library.
- `PATCH /tracks/{id}`: writes tags and cover into the file. A field that is absent or null stays as it is. `clear_fields` empties any of `album`, `album_artist`, `genre`, `year`, `track_number`, `disc_number`. Body limit 12 MiB. A WebP cover is stored as JPEG in MP4 files. Errors: 400 `invalid_clear_field`, `invalid_year` (1000 to 9999), 409 `audio_file_read_only`, `file_changed` (missing, not the file in the database, or changed by another program in the last 3 seconds; the server then scans the library), 422 `tags_not_supported_for_format` (WebM), `fragmented_mp4`, `mdta_tags` (QuickTime tags), `cover_not_supported_for_format`, `tags_not_writable` (for example FLAC in Ogg).
- `GET /tracks/{id}/stream?quality=original|high|medium|low`: original file with HTTP ranges, or Opus in WebM. A transcode that takes longer than about 4 seconds is sent while it is written, as 200 with `Accept-Ranges: none`. A request for any other range waits for the finished file, so `Range: bytes=0-0` tells a client when it can seek. 500 `transcode_failed` if there is no playable fallback.
- `GET /tracks/{id}/file`: original file for offline copies
- `GET /tracks/{id}/cover?size=512&v=<cover_hash>`: with the current hash in `v` the reply can be cached forever, otherwise it has an ETag and must be revalidated. `size` is rounded up to 128, 256, 512 or 1024. A cover over 40 megapixels counts as no cover, as a new cover it is 400 `cover_too_large`.
- `GET /tracks/{id}/waveform`: 120 values from 0 to 1. 404 `waveform_unavailable` if the file has none, 503 `waveform_busy` with `Retry-After` while other files are analyzed.
- `GET /tracks/{id}/lyrics?allow_lrclib=true|false`: local `.lrc` or `.txt`, then LRCLIB if the client allows it. A positive `[offset:ms]` shows the lines earlier, time stamps of single words are left out. At most 50 time stamps per line, 5000 lines and 1 MB of text, the same on Android.

### Playlists, stats and presence

- `GET/POST /playlists`, `PUT /playlists/order`, `GET/PATCH/DELETE /playlists/{id}`
- `PUT/POST/DELETE /playlists/{id}/tracks`: PUT and POST skip unknown or inaccessible tracks and list them in `skipped`
- `POST /playlists/import-m3u8`: `matched`, `unmatched` and up to 200 `unmatched_entries`. `name` has 1 to 120 characters.
- `POST /import`: playlists, favorites and plays from another service. The apps read them from the data that Spotify gives its users and send nothing else from it. `songs` is a list of `[title, artist, album]`, everything else names a song by its place in it: `playlists` with `name` and `songs`, `favorites` with the newest first, `plays` as `[song, ended_at, listened_ms, how_it_ended]`. Body limit 64 MiB. The same data again only adds what is new. Returns `playlists` and, for `songs` and `plays`, how many are `matched` of the `total`.
- `POST /importers/{id}/library`: the same with a file as the body, which an importer with `supports_library` reads. Needs `Content-Length`, at most 2 GiB. The server only passes the file on.
- A song that is in no library waits as a wanted song. It takes its places in playlists, its favorite and its plays when a scan, an edited tag or a newly shared library brings it. Case, accents, featured artists and additions such as "Remastered 2011" do not matter, "Live" and "Remix" do (`wanted.rs`, on Android `SongMatcher.kt`).
- `GET /wanted-songs?playlist=<id>`: those of one playlist in its order, or without `playlist` all that are favorites or in a playlist, the most played first. `POST /wanted-songs/{id}/track` with `track_id` puts any song in its place, 404 if it is no longer wanted. `DELETE /wanted-songs/{id}` takes it out of the favorites and every playlist, `DELETE /playlists/{id}/tracks` accepts its id too.
- `GET /smart-playlists`, `GET /smart-playlists/{kind}`: `most-played`, `recently-added`, `never-played`, `favorites`
- `POST/DELETE /favorites/{track_id}`
- `POST /plays`: batches, safe to send twice. Both apps send a play when it lasted at least 8 seconds of real time. `completed` means the song ran to its end, also when it fades into the next one. `skipped` means another song was started before that. Closing the player, the page or the app is neither. `source` is cut to 64 characters.
- `GET /stats?range=week|month|year|all&tz_offset_minutes=60`: 7 days, 5 weeks from Monday, 12 months or everything, each with the running one. Days use the given offset, in minutes east of UTC. `tracks` holds every played song, the most played first. `artists` (12) and `days` name songs by their place in it: a day has `[place, plays, listened_ms]` for each of its songs. Skipped plays do not count as plays and are returned as `skipped_plays`.
- `GET /stats/tracks/{id}`
- `GET/POST /now-playing`: includes `public_cover_url`. `playing` turns false once the track must have ended (remaining time at the reported speed plus 30 seconds)

- `GET/POST /importers`, `DELETE /importers/{id}` (adding and removing: admins): `name`, `base_url`, `shared_secret`, `enabled`. `base_url` is empty for members.
- `GET /importers/{id}/capabilities`, `/importers/{id}/search?q=`, `/importers/{id}/jobs`, `POST /importers/{id}/import` with `library_id` and `id` or `url`. 502 if the importer does not answer, 403 `cannot_write_to_library`. Redirects are not followed, an answer may be 2 MiB. Finished jobs get the `track_id` of their song, for users who can hear it. The server knows it from the upload with the job's token, in memory only, so not after a restart.
- `GET /importers/{id}/cover?id=`: the cover of a search result, for results with `has_cover`. 404 for anything that is not a JPEG, PNG or WebP. Apps never load pictures from other servers.

### Subsonic API (`/rest`)

Outside of `/api/v1`, for other music apps: version 1.16.1 with OpenSubsonic (`apiKeyAuthentication`, `formPost`, `songLyrics`, `topSongsByArtistId`), as XML or JSON, by `GET` or form `POST`, with or without `.view`. The code is in `crates/server/src/routes/subsonic/`.

- **Sign-in:** only keys with the scope `subsonic`, as `apiKey`, as the password `p`, or as `t` and `s`. No cookie and no Bearer token counts, so pages of any origin may call it.
- **Ids:** songs and playlists have the ids of the database. Albums and artists have none there, so theirs are hashes of the names, and `coverArt` is the hash of the picture. `catalog.rs` puts them together from the songs and keeps the result until the database changes.
- **Stream:** the original, unless `format` or `maxBitRate` asks for something else. Then MP3, or Opus in Ogg for `format=opus`.
- **Left out:** JSONP, because a script on this address could be used against the web app. Unknown calls are error 0. `star` of an album or artist is an error, not a silent success.

### HTTP Sidecar Importer protocol

The server contains no downloaders. Admins can register an external HTTP service, and Onritsu calls it with `Authorization: Bearer <shared_secret>`:

- `GET <importer>/capabilities`, `GET <importer>/search?q=...`, `GET <importer>/cover?id=...`, `POST <importer>/import`, `GET <importer>/jobs`

The importer sends finished files back to the upload endpoint with a callback token. That token has the scope `upload`, works for one library only and is valid for 24 hours. The full protocol is in [SELF_HOSTING.md](SELF_HOSTING.md#external-http-sidecar-importer-protocol).

### Song sources (Android)

Onritsu itself finds no new songs on a phone. A build can bring a Gradle module that does, with `-PONRITSU_SONG_SOURCE=<folder>`. The module implements `SongSource` from `android/source/` and names its class in `META-INF/services/app.onritsu.source.SongSource`. Then Add music has the search without a server too, as "This phone" next to the importers of the server.

The module returns search results and puts finished files into a folder. With a `libraryName` it also reads the data that this service gives its users. The app writes the tags and the cover (`SongStore`) and saves them to `Music/Onritsu/<artist>/<album>/`, up to Android 9 to its own folder. `ONRITSU_APPLICATION_ID` gives such a build a name of its own, `ONRITSU_ABIS` limits it to some processors.

## 4. Audio Pipeline

- **Even volume (EBU R128):** `ffmpeg -af ebur128=peak=true`, once per file version. Target -14 LUFS, boost at most +10 dB and never above -1 dBTP.
- **Waveforms:** mono PCM from `ffmpeg`, reduced to 120 RMS peaks (120 bytes per track).
- **Input:** every `ffmpeg` and `ffprobe` call takes its file from `onritsu_core::ffmpeg_input`, which allows only the accepted formats and local files. Without it a crafted upload could make them open other files.
- **Failed analysis** is recorded with its time and tried again later, not stored as a result.
- **Transcoding:** Opus at 192k (`high`), 128k (`medium`) or 64k (`low`), cached in `<data_dir>/cache/transcodes/` with a size limit. Sources that are already at or below the target bitrate are sent as they are.

## 5. Build, CI and Release

- **`ci.yml`:** legal firewall, site and script checks, web (type check, tests, build), Rust (clippy, tests), Android (JNI library, lint, unit tests, debug build, release build with R8), Docker image with smoke test.
- **`dependencies.yml`:** `cargo deny` with `.github/deny.toml` and `npm audit`, on manifest changes and once a week.
- **`release.yml`:** runs on `v*` tags and reuses `ci.yml`. It builds the bundle for Google Play, creates the GitHub release with the notes, uploads the bundle and hands the tag to the repository that builds the setups and the APK. The last two only happen if they are set up, see [CONTRIBUTING.md](../.github/CONTRIBUTING.md#releases). Without such a repository it builds the APK itself and attaches it to the release with `SHA256SUMS`. It releases no server. It stops before publishing if a check fails or a signing secret is missing. `latest` only moves for stable versions.
- **Android Auto** is in debug builds and in builds with `ONRITSU_ANDROID_AUTO=true`, which only the APK has. Google reviews every Play Store version with it by hand. `android/app/src/car/` holds what these builds declare in addition. The code for it (`CarLibrary`, `CoverProvider`) is in all builds, and the service lets only cars and trusted system apps browse.
- **Setups:** the server does not install, start or update itself. The setups for Windows, Linux and Docker bring a program that does, see [SELF_HOSTING.md](SELF_HOSTING.md#updating). For it the server has `ONRITSU_LOCAL_SETUP`, `ONRITSU_STOP_WITH_STDIN` and `ONRITSU_IMPORTER_URL`.
- **Updates of the APK** (`AppUpdates`, `UpdateJobService`): once a day on Wi-Fi, installed while the app is neither open nor playing. Android asks the first time, up to Android 11 every time. Only in builds with `ONRITSU_UPDATES_FROM`, the address of the latest release in the GitHub API. Test versions get the newest entry of the release list instead, because the latest release is never a test version. Without it there are no updates and no requests, so not in builds from source and not in the Play Store version.
- **Updates of the web app:** it is part of the server. After an update of the server it reloads itself as soon as its page is in the background and neither plays nor uploads.
- **Versions** come from the tag through `scripts/release-version.py`. Android reads `ONRITSU_VERSION_NAME` and `ONRITSU_VERSION_CODE`.
- **`pages.yml`:** deploys `site/`, started by hand.
