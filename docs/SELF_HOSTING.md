# Self-Hosting Onritsu

Onritsu ships as a single Rust binary with the Svelte 5 Web PWA embedded inside it, backed by SQLite in WAL mode (zero external database required).

## Quickstart with Docker Compose

```yaml
services:
  onritsu:
    image: ghcr.io/ecologic3/onritsu:latest
    container_name: onritsu
    restart: unless-stopped
    ports:
      - "8080:8080"
    environment:
      ONRITSU_BIND: "0.0.0.0:8080"
      ONRITSU_DATA_DIR: "/data"
      ONRITSU_MUSIC_DIR: "/music"
      RUST_LOG: "info"
    volumes:
      - ./data:/data
      - /path/to/your/music:/music # mount :ro if you don't want in-app tag editing/uploads
```

Start the server:

```bash
docker compose up -d
```

Open `http://<your-server>:8080` and finish the 1-click owner setup wizard.

## Reverse Proxy (TLS) Notes

Always serve Onritsu over HTTPS when exposing it beyond `localhost` (required for PWA install, Clipboard API, and secure session cookies).

### Nginx snippet

```nginx
location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    client_max_body_size 256M;
    proxy_buffering off; # preserves instant HTTP Range audio seeking
}
```

### Caddy snippet

```caddyfile
music.example.com {
    reverse_proxy 127.0.0.1:8080
}
```

## Environment Variables

| Variable | Default | Purpose |
| --- | --- | --- |
| `ONRITSU_BIND` | `127.0.0.1:8080` | Bind address and port |
| `ONRITSU_DATA_DIR` | `./data` | SQLite database (`onritsu.db`), cover cache, and Opus transcode cache |
| `ONRITSU_MUSIC_DIR` | *(unset)* | Optional folder to auto-register as a shared library on startup |
| `ONRITSU_PUBLIC_URL` | *(derived from bind addr)* | Canonical base URL passed to sidecar importers as the upload callback target |
| `ONRITSU_TRANSCODE_CACHE_MB` | `1024` | LRU disk cap (MiB, min `64`) for cached Opus transcodes |
| `RUST_LOG` | `info` | Tracing log filter (`error`, `warn`, `info`, `debug`) |

## Backups

Your audio files remain untouched in your music directory. To back up playlists, users, favorites, and play history, snapshot `<ONRITSU_DATA_DIR>/onritsu.db` using SQLite's online backup command:

```bash
sqlite3 /data/onritsu.db ".backup '/backups/onritsu-$(date +%F).db'"
```

## External HTTP Sidecar Importer Protocol

Onritsu core never bundles media downloaders. Admins may optionally register external HTTP services in **Upload & Import** that implement these four endpoints (authenticated with `Authorization: Bearer <shared_secret>` when configured):

- `GET /capabilities` -> `{"name": "My Importer", "supports_search": true, "supports_url": true}`
- `GET /search?q=<query>` -> `{"items": [{"id": "...", "title": "...", "artist": "...", "duration_ms": 180000}]}`
- `POST /import` -> receives `{"id": "...", "url": "...", "library_id": "...", "callback_upload_url": "...", "callback_token": "..."}` and uploads finished audio files via multipart `POST` to `callback_upload_url` using `Authorization: Bearer <callback_token>`
- `GET /jobs` -> `{"jobs": [{"id": "...", "status": "queued|running|done|error", "title": "..."}]}`
