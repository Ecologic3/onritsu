# Onritsu (音律)

A fast, self-hosted and local-first music player ecosystem: **Rust server**, **Svelte 5 Web PWA**, and **native Android app** (with Tauri desktop planned for v2).

## Philosophy

- **Own your music:** Onritsu is built for your own audio library (Opus, FLAC, MP3, M4A/AAC, Ogg, WAV). Your files and embedded tags are the source of truth.
- **Local-first + self-hosted:** Run standalone on Android against local folders, self-host the single-binary server on a mini PC / NAS / Raspberry Pi for multi-device streaming and sync, or expand into multi-user family libraries.
- **Clean core, open seams:** Onritsu core contains no platform scrapers or third-party downloaders. Bring music via watched folders, direct upload, `.m3u8` import, or any user-configured external service implementing the open **HTTP Sidecar Importer** protocol.
- **Web and Android parity:** Both clients share the same features, shortcuts, and dark-first dynamic-accent design language.

## v1 Features

- Multi-user accounts (1-click solo owner setup, invite links, personal API keys) with private and shared libraries
- Songs, Artists, Albums, and Folder browsing
- Custom-ordered playlists, `.m3u8` import, Favorites, and dynamic Smart Playlists
- Gapless playback (plus dual-deck crossfade on Web), playback speed (`0.5x-2x`), sleep timer, built-in Equalizer
- EBU R128 loudness normalization ("even volume") and interactive waveform seek bar
- Synced/plain lyrics (local `.lrc`/`.txt` files + optional opt-in LRCLIB lookup)
- In-app tag and cover art editing (written back directly to audio files via `lofty`)
- On-the-fly cached Opus transcoding with LRU disk cap for mobile bandwidth savings
- Play history, detailed listening stats, offline sync ("On Phone"), Android 3x1 widget, and Discord Rich Presence

## Repository Layout

- `crates/core` - Shared Rust library (audio tag/cover read+write via `lofty`, scanner, loudness helpers; powers Server, Android JNI, and future Tauri desktop)
- `crates/core-ffi` - Rust JNI native library for on-device Android local tag editing (`scripts/build-android-ffi.sh`)
- `crates/server` - Rust (`axum`) HTTP API server + SQLite (Postgres-ready) + embedded Web PWA
- `web/` - Svelte 5 + TypeScript + Vite SPA/PWA
- `android/` - Native Kotlin + Jetpack Compose + Media3 (ExoPlayer) + Room + Glance 3x1 widget app
- `docker/` - Multi-stage Dockerfile and `docker-compose.yml`
- `site/` - Static landing page and Privacy Policy (`index.html`, `privacy.html`; manual Pages deploy via `.github/workflows/pages.yml`)
- `scripts/` - Utility scripts (`build-android-ffi.sh`, `onritsu-presence.py` desktop Discord Rich Presence bridge)
- `docs/` - [Architecture](docs/ARCHITECTURE.md), [Self-Hosting Guide](docs/SELF_HOSTING.md), [Privacy Policy](docs/PRIVACY.md), [Play Store Checklist](docs/PLAY_STORE_CHECKLIST.md), and [Agent Progress Log](docs/PROGRESS.md)

## Development Quickstart

### Prerequisites
- Rust toolchain (`rustc`, `cargo`)
- Node.js + `npm`
- `ffmpeg` and `ffprobe` on `PATH` (for waveforms, EBU R128 loudness, and transcoding)

### Build Web UI & Run Server

```bash
cd web && npm install && npm run build && cd ..
ONRITSU_MUSIC_DIR=/path/to/music cargo run -p onritsu-server
```

Open `http://127.0.0.1:8080` and complete the 1-click owner setup wizard.

### Environment Variables

- `ONRITSU_BIND` - Listen address (default: `127.0.0.1:8080`)
- `ONRITSU_DATA_DIR` - SQLite DB and cover/transcode cache folder (default: `./data`)
- `ONRITSU_MUSIC_DIR` - Optional initial music directory to auto-register and scan on startup
- `ONRITSU_PUBLIC_URL` - Optional canonical server base URL (e.g. `https://music.example.com`) used for sidecar importer callback uploads
- `ONRITSU_TRANSCODE_CACHE_MB` - Maximum disk size in MiB for the LRU Opus transcode cache (default: `1024`, minimum: `64`)

### Migrate Existing Legacy Library DB

After completing owner setup and scanning your music library, import legacy playlists, play history, and EBU R128 loudness records idempotently:

```bash
cargo run -p onritsu-server -- migrate-legacy /path/to/music.db <username>
```

### Run Tests

```bash
npm --prefix web run check && npm --prefix web run build
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```

## License

Onritsu is licensed under **GNU AGPLv3 or later** (`AGPL-3.0-or-later`). See [LICENSE](LICENSE) and [CLA.md](CLA.md).
