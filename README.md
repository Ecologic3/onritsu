# Onritsu (音律)

![Onritsu on a phone: every song brings the colors of its cover](docs/images/onritsu.gif)

A self-hosted and local-first music player: a **Rust server** with a **Svelte 5 web app** built in, and a **native Android app** that also works without any server. A Tauri desktop app is planned for v2.

## Features

- FLAC, MP3, Opus, Ogg Vorbis, M4A, AAC, WAV and WebM
- Watched folders, uploads, `.m3u8` import, or an external service that speaks the [HTTP Sidecar Importer](docs/SELF_HOSTING.md#external-http-sidecar-importer-protocol) protocol. The server downloads nothing itself
- Playlists, liked songs and listening history from the data that Spotify gives its users. Songs you do not have yet are listed as missing and take their places once you add them
- Accounts with invite links, private and shared libraries with read or write members, API keys
- [Other music apps](docs/SELF_HOSTING.md#other-music-apps) can connect through the Subsonic API
- Songs, artists, albums and folders, playlists, favorites, smart playlists
- Even volume (EBU R128), equalizer, playback speed (0.5x to 2x), sleep timer, waveform seek bar
- Synced and plain lyrics from local `.lrc` and `.txt` files, optional LRCLIB lookup that is off by default. "Scan phone" finds `.lrc` files only, a folder both
- Tag and cover editing in the files themselves (not WebM)
- Opus transcoding for mobile data, with a size-limited cache
- Play history and listening stats, optional Discord status
- The setups for the server [update themselves](docs/SELF_HOSTING.md#updating), and so does the app

### Web and Android

![The phone app: player, playlist, lyrics and stats](docs/images/phone.webp)

![The web app with the playlist Evening](docs/images/browser.webp)

Both apps look the same and use the same library, playlists, favorites and stats. The differences:

| | Web | Android |
| --- | --- | --- |
| Works without a server | No | Yes, with music on the phone |
| Offline downloads | All songs, over HTTPS | Single songs or all |
| Equalizer | 10 bands | The bands the phone's audio driver offers |
| Sign up with an invite, users, library members, API keys | Yes | No |
| Add and remove server libraries, delete tracks on the server | Yes | No |
| Home screen widget | No | 3x1 and 4x1 |
| [Android Auto](docs/SELF_HOSTING.md#android-auto) | No | In the APK, not in the Play Store version. Not tried in a car yet |
| Discord status | [With a script](docs/SELF_HOSTING.md#discord-status-on-the-desktop) on the desktop | Through the Discord app on the phone |
| Covers in the Discord status | Links from an importer, or MusicBrainz with `ONRITSU_MUSICBRAINZ=1` | Links from an importer, or MusicBrainz when turned on |

## Install

**Android:** on Google Play. It is in a closed test there and not public yet.

**Windows, Linux and Docker:** the setups come with the first public release, together with an APK of the app. [Self-hosting](docs/SELF_HOSTING.md) explains how to run them, with reverse proxies, settings and backups.

### Build it yourself

You need a current stable Rust, Node.js 26 with `npm`, and `ffmpeg` and `ffprobe` on `PATH` (loudness, waveforms, transcoding).

```bash
npm --prefix web ci && npm --prefix web run build
ONRITSU_MUSIC_DIR=/path/to/music cargo run --release -p onritsu-server
```

Open `http://127.0.0.1:8080` and create the owner account. [Self-hosting](docs/SELF_HOSTING.md#build-it-yourself) has the same with Docker and as a service.

## Support

[support@onritsu.app](mailto:support@onritsu.app), or an issue in this repository. To change something yourself, see [Contributing](.github/CONTRIBUTING.md) and [Architecture](docs/ARCHITECTURE.md). [Privacy policy](https://onritsu.app/privacy).

## License

**GNU AGPL v3 or later** (`AGPL-3.0-or-later`), see [LICENSE](LICENSE). The fonts in `site/fonts/` are under the SIL Open Font License 1.1.
