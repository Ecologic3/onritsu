# Onritsu (音律)

A self-hosted and local-first music player: a **Rust server** with a **Svelte 5 web app** built in, and a **native Android app** that also works without any server. A Tauri desktop app is planned for v2.

## Overview

- **Files:** plays FLAC, MP3, Opus, Ogg Vorbis, M4A, AAC, WAV and WebM. Tag and cover edits are written into the files (not WebM).
- **Server:** optional. The Android app also works alone. The server runs on x86-64 and ARM64 Linux and adds streaming, sync and several users.
- **Getting music in:** watched folders, uploads, `.m3u8` import, or an external service that speaks the [HTTP Sidecar Importer](docs/SELF_HOSTING.md#external-http-sidecar-importer-protocol) protocol. Onritsu downloads nothing itself.

## Features

- Accounts with invite links, private and shared libraries with read or write members, API keys
- Songs, artists, albums and folders, playlists, favorites, smart playlists, `.m3u8` import
- Even volume (EBU R128), equalizer, playback speed (0.5x to 2x), sleep timer, waveform seek bar
- Synced and plain lyrics from local `.lrc` and `.txt` files, optional LRCLIB lookup that is off by default. "Scan phone" finds `.lrc` files only, a folder both
- Tag and cover editing in the files themselves
- Opus transcoding for mobile data, with a size-limited cache
- Play history and listening stats, optional Discord status

### Web and Android

Both apps look the same and use the same library, playlists, favorites and stats. The differences:

| | Web | Android |
| --- | --- | --- |
| Works without a server | No | Yes, with music on the phone |
| Offline downloads | No | Yes |
| Equalizer | 10 bands | The bands the phone's audio driver offers |
| Crossfade | Yes | No |
| Users, invites, library members, API keys | Yes | No |
| Add and remove server libraries, delete tracks on the server | Yes | No |
| Home screen widget | No | 3x1 and 4x1 |
| Discord status | With `scripts/onritsu-presence.py` on the desktop | Through the Discord app on the phone |
| Covers in the Discord status | Links from an importer, or MusicBrainz with `ONRITSU_MUSICBRAINZ=1` | Links from an importer, or MusicBrainz when turned on |

## Repository Layout

- `crates/core` - audio tags and covers (`lofty`), folder scanner, loudness helpers
- `crates/core-ffi` - JNI library around `crates/core` for tag editing on Android (`scripts/build-android-ffi.sh`)
- `crates/server` - HTTP API (`axum`), SQLite, embedded web app
- `web/` - Svelte 5, TypeScript, Vite
- `android/` - Kotlin, Jetpack Compose, Media3, Room, Glance
- `docker/` - Dockerfile, compose file, health check, image smoke test
- `site/` - landing page and privacy policy, deployed by hand with `.github/workflows/pages.yml`
- `scripts/` - JNI build, Discord status for the desktop, release and repository checks
- `docs/` - [Architecture](docs/ARCHITECTURE.md), [Interface](docs/UI.md), [Self-Hosting](docs/SELF_HOSTING.md), [Privacy](docs/PRIVACY.md), [Play Store Checklist](docs/PLAY_STORE_CHECKLIST.md), [Progress Log](docs/PROGRESS.md)

Changes are listed in the [changelog](CHANGELOG.md).

## Quickstart

You need a current stable Rust, Node.js 22 with `npm`, and `ffmpeg` and `ffprobe` on `PATH` (loudness, waveforms, transcoding).

```bash
npm --prefix web ci && npm --prefix web run build
ONRITSU_MUSIC_DIR=/path/to/music cargo run --release -p onritsu-server
```

Open `http://127.0.0.1:8080` and create the owner account. For Docker, reverse proxies, all environment variables, backups and private certificate authorities see [Self-Hosting](docs/SELF_HOSTING.md).

### Discord status on the desktop

Create an API key with the scope `now_playing` in Settings:

```bash
ONRITSU_URL=https://music.example.com \
ONRITSU_API_KEY=onr_key_... \
python3 scripts/onritsu-presence.py
```

Set `ONRITSU_CA_FILE` to a PEM file if your server uses a private certificate authority, and `ONRITSU_MUSICBRAINZ=1` to look up covers on MusicBrainz. Without a cover, Discord shows the Onritsu logo.

## Support

[support@onritsu.app](mailto:support@onritsu.app), or an issue in this repository.

## Checks

See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

**GNU AGPL v3 or later** (`AGPL-3.0-or-later`), see [LICENSE](LICENSE) and [CLA.md](CLA.md). The fonts in `site/fonts/` are under the SIL Open Font License 1.1.
