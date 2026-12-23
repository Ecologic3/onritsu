# Changelog

Versions follow [Semantic Versioning](https://semver.org). There has been no release yet.

## Unreleased

### Your library is safe

- A missing, empty or unreadable music folder no longer deletes tracks, playlist entries, favorites and plays. The library is marked as unavailable until the folder is back.
- Tracks whose file is gone are hidden and come back with the file.
- Renamed and moved files keep their playlists, favorites and plays.
- Uploads never overwrite an existing file, skip exact duplicates and refuse files that are not audio.
- Only the owner of a library can delete it. Members with write access can still scan, upload and edit.
- Hidden folders are no longer scanned, and the folder watcher no longer triggers itself.

### Server

- `401` now only means that the session is invalid. A wrong current password returns `403`.
- API keys can be limited to reading the current track, and importer tokens to uploading into one library for 24 hours.
- Failed logins lock username and address together, so nobody can lock another person's account. New setting `ONRITSU_TRUSTED_PROXIES`.
- Tag edits can clear album, genre, year and number fields. Covers up to 12 MiB per request.
- `.m3u8` import compares paths, not only file names, and lists what it could not find.
- Skipped songs no longer count as plays. Stats use your time zone.
- The current track expires when a player disappears.
- `GET /health` no longer shows the number of tracks.
- Importers can send a public link to the cover, for the Discord status.

### Web

- Fixed an endless request loop on the login screen and after an expired session.
- Fixed shuffle: every song plays once before one repeats, and "Play Next" works.
- Write access can be granted on shared libraries.

### Android

- Media notification, lock-screen controls and reliable background playback.
- Certificates from authorities installed on the phone are accepted.
- An expired session asks for the password and keeps offline downloads.
- Downloads and uploads continue when you leave the screen.
- Without a server: even volume, `.lrc` lyrics, LRCLIB lookup, tag editing, export and import of your data.
- Covers in the Discord status, from your importer or from MusicBrainz (off by default).
- Targets Android 16 (API 36).

### Docker

- **Changed:** the container runs as user 1000 instead of root. If your data folder belongs to root, the container stops and shows the command that fixes it. See [Self-Hosting](docs/SELF_HOSTING.md#file-ownership).
- Built-in health check.

### Discord script

- Clears the status when nothing plays, the player is gone or the server cannot be reached, and reconnects after Discord restarts.
- `ONRITSU_CA_FILE` for a private certificate authority.
- Covers, from your importer or with `ONRITSU_MUSICBRAINZ=1` from MusicBrainz.

### Website

- Corrected the comparison with other players, with sources.
- No requests to other domains. The fonts are hosted on the site.
