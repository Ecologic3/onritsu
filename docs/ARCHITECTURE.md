# Onritsu Architecture Blueprint

## 1. System Overview

Onritsu is a monorepo composed of four layers:

1. **`crates/core` (`onritsu-core`)**: Pure-Rust domain library containing audio metadata/cover art read & write (`lofty`), filesystem scanning, playlist parsing (`.m3u8`), EBU R128 loudness calculation helpers, and waveform peak generation. Designed to compile for server Linux, Android via UniFFI (M2), and Desktop via Tauri (v2).
2. **`crates/server` (`onritsu-server`)**: Single-binary Axum HTTP server that embeds `web/dist`, manages SQLite (default, WAL mode; designed with clean repository abstractions for future Postgres), runs background workers (filesystem watcher, loudness/waveform analysis, transcode cache), and exposes the `/api/v1` REST API.
3. **`web/`**: Static Svelte 5 + TypeScript + Vite PWA with Web Audio API playback (gapless queue, crossfade, EBU R128 `GainNode`, 10-band EQ, speed control), waveform canvas scrubbing, dynamic album-art accent tinting, and Media Session integration.
4. **`android/` (Milestone 2)**: Native Kotlin + Jetpack Compose + Media3 (ExoPlayer) + Room + Glance 3x1 widget + Discord RPC (`IDiscordRpcService`). Unified local-first player that also syncs with an Onritsu server.

## 2. Database Schema (Multi-User from Day 1)

SQLite is the default embedded database (`<data_dir>/onritsu.db`, WAL mode, foreign keys enabled). All IDs are URL-safe UUIDv7 / ULID strings; timestamps are Unix epoch seconds (integers) for SQLite/Postgres portability.

Core tables:
- `users (id, username, password_hash, role, created_at, disabled_at)` - roles: `owner`, `admin`, `member`
- `sessions (token_hash, user_id, kind, label, created_at, last_used_at, expires_at)` - kinds: `cookie`, `bearer`, `api_key`
- `invites (code_hash, created_by, role, max_uses, uses, expires_at, created_at)`
- `libraries (id, name, root_path, owner_user_id, is_shared, created_at)` - `owner_user_id IS NULL` or `is_shared = 1` allows family/homelab shared libraries alongside private per-user libraries
- `library_members (library_id, user_id, permission)` - `read` | `write`
- `tracks (id, library_id, rel_path, file_size, mtime, format, duration_ms, bitrate_kbps, sample_rate, channels, title, artist, album_artist, album, track_number, disc_number, year, genre, cover_hash, lufs, true_peak_db, replay_gain_db, waveform_blob, created_at, updated_at)`
- `playlists (id, user_id, name, is_system, system_kind, sort_order, created_at, updated_at)`
- `playlist_tracks (playlist_id, track_id, position, added_at)`
- `favorites (user_id, track_id, created_at)`
- `play_events (id, user_id, track_id, started_at, listened_ms, duration_ms, completed, skipped, source)`
- `now_playing (user_id, track_id, position_ms, speed, playing, source, updated_at)`
- `lyrics_cache (track_id, source, found, instrumental, synced_json, plain_text, fetched_at)`
- `importers (id, name, base_url, shared_secret, enabled, created_at)` - admin-registered external HTTP Sidecar Importers

## 3. REST API Contract (`/api/v1`)

All endpoints except `/health`, `/setup/status`, `/setup`, and `/auth/login` require either an HttpOnly session cookie (`onritsu_session`) or `Authorization: Bearer <token>`.

### System & Auth
- `GET  /api/v1/health` - liveness, version, setup status
- `GET  /api/v1/setup/status` - whether initial owner account exists
- `POST /api/v1/setup` - 1-click initial owner + default library creation (only works when 0 users exist)
- `POST /api/v1/auth/login` - `{username, password, mode: "cookie"|"bearer"}`
- `POST /api/v1/auth/logout`
- `GET  /api/v1/auth/me`
- `POST /api/v1/auth/register` - register using an invite code
- `GET/POST/DELETE /api/v1/auth/api-keys` - personal API keys (Discord RPC, scripts)
- `GET/POST/DELETE /api/v1/admin/invites` - admin invite management

### Libraries, Browsing & Streaming
- `GET/POST/DELETE /api/v1/libraries` & `POST /api/v1/libraries/:id/scan`
- `GET  /api/v1/tracks` - filterable by library, artist, album, folder, query, favorites
- `GET/PATCH/DELETE /api/v1/tracks/:id` - metadata details, in-app tag/cover edit (writes back to audio file), delete
- `GET  /api/v1/artists`, `GET /api/v1/albums`, `GET /api/v1/folders`
- `GET  /api/v1/tracks/:id/stream?quality=original|high|medium|low` - HTTP Range direct stream or cached/on-the-fly Opus transcode
- `GET  /api/v1/tracks/:id/file` - original audio file for offline sync
- `GET  /api/v1/tracks/:id/cover?size=512` - cached square thumbnail or original cover
- `GET  /api/v1/tracks/:id/waveform` - 120 normalized RMS peaks (`0.0..1.0`)
- `GET  /api/v1/tracks/:id/lyrics` - local `.lrc` first, then optional user-enabled LRCLIB cache
- `POST /api/v1/libraries/:id/upload` - multipart direct audio file upload

### Playlists, Favorites, Stats & Presence
- `GET/POST /api/v1/playlists`, `PUT /api/v1/playlists/order`
- `GET/PATCH/DELETE /api/v1/playlists/:id`
- `PUT/POST/DELETE /api/v1/playlists/:id/tracks`
- `GET  /api/v1/smart-playlists` & `GET /api/v1/smart-playlists/:kind` (`most-played`, `recently-added`, `never-played`, `favorites`)
- `POST/DELETE /api/v1/favorites/:trackId`
- `POST /api/v1/plays` - batch offline-safe play event ingestion
- `GET  /api/v1/stats?range=week|month|year|all` & `GET /api/v1/stats/tracks/:id`
- `GET/POST /api/v1/now-playing` - live presence for Discord RPC helpers

### Generic HTTP Sidecar Importer Protocol (Clean Core Seam)
Onritsu server never embeds downloaders. Admins may optionally register an external HTTP importer (`importers` table). Onritsu proxies requests to it using `Authorization: Bearer <shared_secret>`:
- `GET  <sidecar>/capabilities` -> `{"name": "...", "supports_search": true, "supports_url": true}`
- `GET  <sidecar>/search?q=...` -> `{"items": [{"id", "title", "artist", "duration_ms", "thumbnail_url"}]}`
- `POST <sidecar>/import` -> `{"id" | "url", "callback_upload_url", "callback_token"}` -> sidecar returns `{"job_id"}` and uploads finished audio file(s) to Onritsu's clean upload endpoint (or drops them into the watched folder).
- `GET  <sidecar>/jobs` -> active/recent import job progress.

## 4. Audio Pipeline Details

- **Even Volume (EBU R128):** Background worker runs `ffmpeg -af ebur128=peak=true` once per file hash/mtime. Target `-14.0 LUFS`; gain boost capped so true peak never exceeds `-1.0 dBTP` and gain never exceeds `+10.0 dB`.
- **Waveforms:** Background worker decodes mono PCM via `ffmpeg` and computes 120 stretched RMS peaks (`0..255` stored as 120-byte blob).
- **Transcoding:** Mobile bitrate saver transcodes lossless/high-bitrate sources (e.g. FLAC/WAV) to Opus (`192k` high, `128k` medium, `64k` low) with on-disk LRU cache in `<data_dir>/cache/transcodes/`.
- **Web Audio Engine:** Web Audio API graph with dual audio elements for gapless/crossfade, EBU R128 `GainNode`, 10-band `BiquadFilterNode` Equalizer, and playback rate `0.5x..2.0x`.
