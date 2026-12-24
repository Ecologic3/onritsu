# Onritsu Privacy Policy

**Last updated:** 2026-12-23

Onritsu is an open-source, local-first music player for Android with an optional self-hosted music server and web app. The same policy is published at `site/privacy.html`.

## Data We Collect

**None.** Onritsu has no analytics, no telemetry, no crash reporting, no ads and no third-party tracking. The project runs no central server and never receives your personal data, listening history or library.

## Android Without a Server

- Audio files, playlists, favorites and listening stats stay on your device. They are not part of Android's cloud backup.
- The app makes no network requests unless you turn on online lyrics or covers from MusicBrainz.

## With a Self-Hosted Server (Optional)

- Your sign-in, playlists, favorites, play history, the track you are playing and files you upload go to the server address you enter, and nowhere else.
- The sign-in is stored on Android encrypted with the Android Keystore, and in browsers as a cookie that scripts cannot read.
- The server is run by you or by the person who invited you. Their rules apply, and an administrator of the server can access the data on it.
- If an administrator adds an external importer, the searches and links you enter there are sent to that importer.

## Online Lyrics (Optional)

Lookup through [LRCLIB](https://lrclib.net) is **off by default**. When it is on and a track has no local `.lrc` or `.txt` file, the title, artist, album and duration are sent to `lrclib.net`. With a server, the request comes from the server. Without one, it comes from your phone.

## Discord Status (Optional)

**Off by default.** When you turn it on, the title, artist, album and position of the current track are handed to the Discord app on the same device, and Discord shows them on your profile. If an importer on your server added a public link to the cover, Discord gets that link too. Discord's own privacy policy applies to that. The desktop script `scripts/onritsu-presence.py` does the same with the Discord desktop app.

Covers from MusicBrainz are a separate switch, also **off by default**. When it is on and a track has no cover link from your server, the artist, album and title are sent to `musicbrainz.org`, and the cover is requested from `coverartarchive.org` and `archive.org`. Discord then gets the link to that cover.

## Android Permissions

- `READ_MEDIA_AUDIO` / `READ_EXTERNAL_STORAGE`: find and play audio files on your device.
- `WRITE_EXTERNAL_STORAGE` (Android 9 and older): save the tags you edit into your audio files.
- `FOREGROUND_SERVICE_MEDIA_PLAYBACK` and `WAKE_LOCK`: background playback and lock-screen controls.
- `INTERNET` and `ACCESS_NETWORK_STATE`: your self-hosted server, online lyrics and covers from MusicBrainz.
- `RECEIVE_BOOT_COMPLETED`: the home screen widget after a restart.

## Website

The site sets no cookies and loads nothing from other domains. The demo player keeps its theme, track, position, speed and equalizer in the browser's local storage. The site is hosted on GitHub Pages, and [GitHub logs visitors' IP addresses](https://docs.github.com/en/pages/getting-started-with-github-pages/what-is-github-pages#data-collection) for security purposes.

## Contact

Questions or privacy requests: [privacy@onritsu.app](mailto:privacy@onritsu.app). Everything else: [support@onritsu.app](mailto:support@onritsu.app). Your address and message are only used to answer you.
