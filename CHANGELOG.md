# Changelog

Versions follow [Semantic Versioning](https://semver.org). There has been no release yet.

## Unreleased

### Files and scans

- A missing, empty or unreadable music folder no longer deletes tracks, playlist entries, favorites and plays. The library is marked as unavailable until the folder is back.
- Tracks whose file is gone are hidden and come back with the file.
- Renamed and moved files keep their playlists, favorites and plays.
- Uploads never overwrite an existing file, skip exact duplicates and refuse files that are not audio.
- Tag edits compare the audio before and after, and never replace a file that another program is still writing. Files that cannot be edited safely (fragmented MP4, QuickTime tags) are refused.
- Deleting or editing a song that was moved or replaced in the meantime never hits another file.
- Edits of the same song at the same time no longer lose each other.
- Network drives are scanned every 10 minutes.
- Only the owner of a library can delete it. Members with write access can still scan, upload and edit.
- Hidden folders are no longer scanned, and the folder watcher no longer triggers itself.

### Server

- Uploaded files can no longer make `ffmpeg` open other files on the server.
- Changing the password deletes API keys with full access.
- Invites end when the admin who made them is disabled or becomes a member.
- Pages on other ports or names of the same host cannot make changes with your login.
- Limits for the size of covers, lyrics, playlist imports and answers of importers, so that one file cannot stop the server.
- The database file can only be read by the account the server runs as.
- A wrong current password returns `403`, so `401` only means a failed login or an invalid session.
- API keys can be limited to reading the current track, and importer tokens to uploading into one library for 24 hours.
- Failed logins lock username and address together, so nobody can lock another person's account. New setting `ONRITSU_TRUSTED_PROXIES`.
- Tag edits can clear album, genre, year and number fields. Covers up to 12 MiB per request.
- `.m3u8` import compares paths, not only file names, and lists what it could not find.
- Skipped songs no longer count as plays. Stats use your time zone.
- Lyrics follow the `[offset]` of the file and no longer show word time stamps.
- The current track expires when a player disappears.
- `GET /health` no longer shows the number of tracks.
- Importers can send a public link to the cover, for the Discord status.

### Interface

- New layout in the web app and the Android app, the same in both: playlists in the side menu with Settings always at the bottom, flat song rows with covers, a player bar with the full waveform, one Now playing screen. Both follow `docs/UI.md`.
- Colors from the cover also tint the backgrounds.
- Select several songs, sort and filter every list, save the queue as a playlist.
- All songs, Never played and On this phone are sorted by title.
- Favorites have a filled heart.
- Back closes an open menu, dialog or Now playing first, then ends a selection.
- Forms stay open until the server has saved the change, and show why it could not.
- Messages say what failed and why.
- Close player stops the music and empties the queue. On Android the notification has the same button.

### Web

- Fixed an endless request loop on the login screen and after an expired session.
- Fixed shuffle: every song plays once before one repeats, and "Play next" works.
- Write access can be granted on shared libraries.
- New API keys can only read the current song unless you pick more.
- The queue comes back after a reload, paused, together with shuffle and repeat.
- A song that cannot be played is skipped. Without a connection it stays, and Play tries again.
- The player bar shows when a song is still loading, and an ended session says so.
- Now playing fits on small phones and on phones held sideways.
- New music shows in an empty library without a reload.
- Artists and albums show the cover of their first song.
- Even volume and a raised equalizer band no longer clip together.
- `.m3u` files in the Windows encodings of Central and Western Europe keep their accents.

### Android

- Media notification, lock-screen controls and reliable background playback.
- Certificates from authorities installed on the phone are accepted.
- An expired session asks for the password and keeps offline downloads.
- Downloads and uploads continue when you leave the screen.
- Uploads added right after a batch start a new list.
- Without a server: even volume, `.lrc` lyrics, LRCLIB lookup, tag editing, export and import of your data.
- Covers in the Discord status, from your importer or from MusicBrainz (off by default).
- A 4x1 widget with the cover, next to the 3x1 one.
- The media notification cannot be dismissed by accident, and other apps cannot close the player.
- The keyboard goes from field to field and submits the last one.
- A new stream quality is used at once, also for the current song.
- Too many sign-in attempts show how long to wait.
- Edit tags is only offered where you have write access.
- A double press on the headset button no longer pauses the music it just started.
- Android no longer offers to resume the music after the player was closed.
- Targets Android 16 (API 36).

### Docker

- The container runs as user 1000, not as root. If the data folder belongs to another user, it stops and shows the command that fixes it. See [Self-Hosting](docs/SELF_HOSTING.md#file-ownership).
- Built-in health check.

### Discord script

- Clears the status when nothing plays, the player is gone or the server cannot be reached, and reconnects after Discord restarts.
- `ONRITSU_CA_FILE` for a private certificate authority.
- Covers, from your importer or with `ONRITSU_MUSICBRAINZ=1` from MusicBrainz.

### Website

- Lists what Onritsu does, what it needs, what it cannot do, and answers common questions.
- Corrected the comparison with other players, with sources.
- No requests to other domains. The fonts are hosted on the site.
