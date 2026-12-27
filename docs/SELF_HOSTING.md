# Self-hosting Onritsu

The server is one Rust binary with the web app inside and an SQLite database. There are two ways to run it:

- **[A setup](#setups)** for Windows, Linux (x86-64 and ARM64, the same file for a PC and a server) or Docker. It contains everything the server needs and updates itself. The setups come with the first public release.
- **[Your own build](#build-it-yourself)** from this repository, with or without Docker.

| | Setup | Own build |
| --- | --- | --- |
| Address | `http://<your-server>:6674` | `http://<your-server>:8080` |
| Database | `data/onritsu.db` in the [folder of Onritsu](#files) | `onritsu.db` in `ONRITSU_DATA_DIR`, in Docker `/data/onritsu.db` |
| [Variables](#environment-variables) | `onritsu.env`, in Docker `environment:` | The environment of the server, in Docker `environment:` |
| Log | `log.txt`, in Docker `docker logs onritsu` | The output of the server, in Docker `docker logs onritsu` |
| Commands | `onritsu` | `onritsu-server` |
| Updates | By itself | By hand |

## Setups

After the installation Onritsu opens in the browser. Create the owner account there, on the machine itself: other devices cannot do it. On a machine without a screen, the setup asks for the music folder and the account in the terminal.

In Docker, open `http://<your-server>:6674` instead. Do this before the port can be reached from the internet: until the owner exists, whoever opens the page first can become the owner.

If port 6674 is taken, the setups for Windows and Linux use the next free one.

### Commands

| Command | |
| --- | --- |
| `onritsu` | Starts it and opens the browser |
| `onritsu quit` | Stops it |
| `onritsu update` | Changes to the newest version now |
| `onritsu setup` | Asks for the music folder and the first account in the terminal, if nobody answered during the installation. Not on Windows |
| `onritsu reset-password NAME` | Gives an account a [new password](#forgotten-password) |
| `onritsu remove` | Uninstalls it. The music stays |

On Windows, write `%LOCALAPPDATA%\Onritsu\Onritsu.exe` instead of `onritsu`.

In Docker, `setup`, `update` and `reset-password` run in the container, for example `docker exec -it onritsu onritsu setup`. Docker does the rest.

### Files

| | Folder of Onritsu |
| --- | --- |
| Linux | `~/.local/share/onritsu` |
| Windows | `%LOCALAPPDATA%\Onritsu` |
| Docker | `/data` in the container |

- `data/onritsu.db`: the database
- `log.txt`: the log. In Docker it is in `docker logs onritsu`
- `onritsu.env`: optional, [environment variables](#environment-variables) with one `NAME=value` per line. They count after a restart, `onritsu quit` and then `onritsu`. In Docker, write them under `environment:` instead

In Docker all files belong to the owner of the music folder. There is no user to set.

## Build it yourself

### With Docker

`docker/docker-compose.yml` builds the image and takes `MUSIC_DIR`, `DATA_DIR`, `PUID` and `PGID` from the environment or from the file `docker/.env`:

```bash
cd docker
mkdir -p data
echo "MUSIC_DIR=/srv/media/music" > .env
docker compose up -d --build
```

Open `http://<your-server>:8080` and create the owner account, before the port can be reached from the internet. Until the owner exists, whoever opens the page first can become the owner.

The container runs as user and group 1000, not as root. If the data folder belongs to another user, the container stops and names the file it cannot write. Fix the owner once:

```bash
docker compose down
sudo chown -R 1000:1000 ./data
docker compose up -d
```

If your folders belong to another user, set `PUID` and `PGID` to that user instead. The music folder only has to be readable. For uploads, tag edits and deleting tracks it must also be writable.

The image checks `GET /api/v1/health` every 30 seconds. `docker ps` shows the result.

### Without Docker

You need a current stable Rust, Node.js 26 with `npm`, and `ffmpeg` with `ffprobe`: without them there is no loudness, no waveform and no transcoding.

```bash
npm --prefix web ci && npm --prefix web run build
cargo build --release -p onritsu-server
sudo install target/release/onritsu-server /usr/local/bin/
sudo mkdir -p /var/lib/onritsu && sudo chown "$USER" /var/lib/onritsu
ONRITSU_BIND=0.0.0.0:8080 ONRITSU_DATA_DIR=/var/lib/onritsu ONRITSU_MUSIC_DIR=/srv/music onritsu-server
```

Open `http://<your-server>:8080` and create the owner account. Without `ONRITSU_BIND` only the machine itself can connect.

To start it with the machine, save this as `/etc/systemd/system/onritsu.service`, with the owner of the data folder as `User`, and run `sudo systemctl enable --now onritsu`. The log is in `journalctl -u onritsu`.

```ini
[Unit]
Description=Onritsu
After=network-online.target
Wants=network-online.target

[Service]
User=your-user
Environment=ONRITSU_BIND=0.0.0.0:8080
Environment=ONRITSU_DATA_DIR=/var/lib/onritsu
Environment=ONRITSU_MUSIC_DIR=/srv/music
ExecStart=/usr/local/bin/onritsu-server
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
```

## Updating

**Setups** update themselves. They look for a new version every few hours and change to it when nobody listens. If it does not work, the old one comes back, with a copy of the database from before. `onritsu update` does it at once. `ONRITSU_AUTO_UPDATE=false` in [`onritsu.env`](#environment-variables), in Docker under `environment:`, turns it off.

**Your own build** stays as it is. Make a [backup](#backups) first: the database is upgraded on the first start, and an older server refuses to open it afterwards. Then run `git pull` and build again, with Docker:

```bash
cd docker
docker compose up -d --build
```

Without Docker, repeat the build and `sudo install` from [above](#without-docker), and run `sudo systemctl restart onritsu`.

## Phones in the same network

The app lists the servers it finds in the local network when you sign in. For that the server announces itself over mDNS (`_onritsu._tcp`), with `ONRITSU_PUBLIC_URL` or its address in the network. Settings in the web app shows the same address. When the router gives the machine another one, the app follows, as long as the connection is plain HTTP inside a private network.

A server that only listens on loopback does not announce itself, nor does one in a container, which does not know the address of its host.

A firewall on the machine has to let the port in. The setups for Windows and Linux ask for that during the installation. For your own build: `sudo ufw allow 8080/tcp`, or `sudo firewall-cmd --permanent --add-port=8080/tcp --add-service=mdns && sudo firewall-cmd --reload`. The second part lets the app find the server.

## Reverse proxy (TLS)

Use HTTPS as soon as the server is reachable from outside the machine. Browsers need it to install the web app, to keep songs offline and to copy to the clipboard, and it protects the session cookie.

The examples have the port of the setups. For your own build write 8080.

### Nginx

```nginx
location / {
    proxy_pass http://127.0.0.1:6674;
    proxy_set_header Host $http_host;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    client_max_body_size 256M; # the largest upload Onritsu takes
    proxy_buffering off;
    proxy_read_timeout 1h; # adding a large library answers after its first scan
}
```

### Caddy

```caddyfile
music.example.com {
    reverse_proxy 127.0.0.1:6674
}
```

If changes in the browser fail with "Not allowed from this address", the proxy replaces the `Host` header. Pass it on as above, send `X-Forwarded-Host`, or set `ONRITSU_PUBLIC_URL` to the address in the browser.

### Trusted proxies

Failed logins are counted per username and client address. Behind a proxy the server only sees the proxy, so it reads the client address from `X-Forwarded-For`, but only when the connection comes from an address in `ONRITSU_TRUSTED_PROXIES`. The default is loopback, which fits a proxy on the same machine talking to a server outside Docker.

With Docker the proxy's connection arrives from the Docker network instead. Without this setting all clients share one address, and one person's failed logins lock that username for everybody:

```yaml
    ports:
      - "127.0.0.1:6674:6674" # only the proxy on this machine can connect
    environment:
      ONRITSU_TRUSTED_PROXIES: "127.0.0.1,172.16.0.0/12"
```

List only addresses that belong to your proxy. Anyone who connects from a trusted address can choose the client address the server sees.

### Private certificate authority

Onritsu for Android accepts certificates from authorities you installed on the phone: Settings, search for "CA certificate", and install the root certificate of your authority. The certificate must name the host you enter in the app. Desktop browsers use the certificate store of the system or the browser. The Discord script takes the file in `ONRITSU_CA_FILE`.

## Other music apps

Apps made for Subsonic, Navidrome and other OpenSubsonic servers can connect to Onritsu. Tested with Tempo 3.9 and Ultrasonic 4.9 on Android. They see the libraries, playlists, favorites and play counts of your account.

1. In the web app, open Settings, API keys, New API key, and choose the access "Subsonic apps".
2. In the other app, enter the address of the server without `/rest`, your username, and the key as the password. Apps with a field for an API key only need the key.

The password of your account does not work there. The key opens only this API, not the settings, uploads or tags. The server has to keep these keys readable in its database, because most of these apps send a hash that cannot be checked otherwise. Deleting the key signs the app out, and changing your password deletes all of them.

Onritsu has no ratings, no favorite albums or artists, no podcasts, radio, bookmarks or shared links, so apps hide these or leave them empty. An app that asks for less data gets MP3 or Opus. These apps do not say when they pause, so your Discord status shows a song until it would have ended. Lyrics come from files and from what was already looked up on LRCLIB.

## Android Auto

The APK works with Android Auto, the version from the Play Store does not. The APK comes with the first public release. Until then, a [debug build](../.github/CONTRIBUTING.md#checks) has it too. It was tested with a program that behaves like a car, not in a car.

Android Auto hides apps that do not come from the Play Store. To see Onritsu there, open the settings of Android Auto, tap "Version" at the bottom, then "Version and permission info" ten times. The menu at the top now has "Developer settings", turn on "Unknown sources" there.

The car shows the lists of the app's menu, and songs start their list as they do in the app. The assistant finds songs, artists, albums and playlists by name. Lists with more than 300 artists or albums begin with their first letters. A list of songs ends after a few hundred, "Shuffle" at the top plays from all of them.

## Discord status on the desktop

Create an API key with the access "Now playing" in Settings, API keys, and run [`onritsu-presence.py`](https://github.com/Ecologic3/onritsu/blob/main/scripts/onritsu-presence.py) from this repository next to Discord. It only needs Python 3.

```bash
ONRITSU_URL=https://music.example.com \
ONRITSU_API_KEY=onr_key_... \
python3 scripts/onritsu-presence.py
```

Set `ONRITSU_CA_FILE` to a PEM file if your server uses a private certificate authority, and `ONRITSU_MUSICBRAINZ=1` to look up covers on MusicBrainz. Without a cover, Discord shows the Onritsu logo.

## Environment variables

The setups set `ONRITSU_BIND`, `ONRITSU_DATA_DIR`, `ONRITSU_MUSIC_DIR`, `ONRITSU_LOCAL_SETUP`, `ONRITSU_STOP_WITH_STDIN` and the importer themselves. The defaults are those of your own build.

| Variable | Default | Purpose |
| --- | --- | --- |
| `ONRITSU_BIND` | `127.0.0.1:8080` (`0.0.0.0:8080` in Docker) | IP address and port to listen on |
| `ONRITSU_DATA_DIR` | `./data` (`/data` in Docker) | Database (`onritsu.db`), cover cache and transcode cache |
| `ONRITSU_MUSIC_DIR` | *(unset)* | Folder to register as a shared library on startup. See [Music folders](#music-folders) before you change it |
| `ONRITSU_PUBLIC_URL` | *(the listen address, or the address in the browser when listening on `0.0.0.0`)* | Base URL that importers use to send files back. Also accepted as the address of the web app |
| `ONRITSU_TRUSTED_PROXIES` | loopback | Comma-separated IP addresses or CIDR ranges whose `X-Forwarded-For` is believed |
| `ONRITSU_DISCOVERY` | `true` | `false` stops the server from [announcing itself](#phones-in-the-same-network) in the local network |
| `ONRITSU_LOCAL_SETUP` | `false` | `true` lets only the machine itself create the first account |
| `ONRITSU_IMPORTER_URL` | *(unset)* | Address of an [importer](#external-http-sidecar-importer-protocol) to register on startup |
| `ONRITSU_IMPORTER_NAME`, `ONRITSU_IMPORTER_SECRET` | `Importer`, *(unset)* | Its name and shared secret |
| `ONRITSU_STOP_WITH_STDIN` | *(unset)* | Set it to `1` in a program that starts the server, and the server stops when its standard input is closed. The clean way on Windows |
| `ONRITSU_TRANSCODE_CACHE_MB` | `1024` | Size limit of the transcode cache in MiB, at least `64` |
| `RUST_LOG` | `info` | Log level (`error`, `warn`, `info`, `debug`) |

## Music folders

The first library is the music folder of your account on Windows and Linux or the one you chose in `onritsu setup`, `/music` in Docker, and `ONRITSU_MUSIC_DIR` in your own build. Add more in Settings, Libraries, Add library. In Docker, add the folder to `volumes:` first and enter its path inside the container.

To move the folder in Docker, only change its path on the machine under `volumes:`.

In your own build without Docker, a different path in `ONRITSU_MUSIC_DIR` adds a second library, it does not move the first one. To move a library together with its playlists, favorites and plays, stop the server, move the folder, change the variable and run:

```bash
sqlite3 onritsu.db "UPDATE libraries SET root_path='/new/path' WHERE root_path='/old/path'"
```

New files appear on their own. One upload can have up to 256 MiB, copy larger ones into the folder. On a network share, files added from another computer appear within 10 minutes, or right away with Rescan in Settings, Libraries.

### When the folder is missing

If the root folder of a library is gone, empty or unreadable, for example because a disk is not mounted, the scan stops, the database stays as it is, and the library is marked as unavailable. Mount the folder again and rescan.

If single files disappear, their tracks are hidden everywhere, but playlist entries, favorites and plays are kept and come back with the file. Renaming or moving a file inside the library keeps all of that too.

In Docker, start the container after the disk is mounted. Docker otherwise mounts the empty folder underneath and does not notice the disk later.

## Backups

The database holds accounts, playlists, favorites, plays and settings. The table [at the top](#self-hosting-onritsu) says where it is. Tags and covers are in your music files, so back up the music folder as well. Everything else can be made again, except your `onritsu.env`.

The simple way: stop Onritsu, copy `onritsu.db` and start it again.

While it runs, use SQLite's backup command (package `sqlite3`) instead of copying the file. Only the account the server runs as can read the database, so make the backup as that account or as root. The copy contains password hashes and API keys, `umask` keeps other accounts out:

```bash
cd ~/.local/share/onritsu/data # or the folder of your database
(umask 077 && sqlite3 onritsu.db ".backup '$HOME/onritsu-$(date +%F).db'")
```

To restore, stop Onritsu, replace `onritsu.db`, delete `onritsu.db-wal` and `onritsu.db-shm`, and start it again. In an image you built, the restored file must belong to user 1000.

Android without a server keeps its data on the phone and is not part of Google's backup. Use the export in Settings.

## Forgotten password

Set a new password on the machine the server runs on. The command shows it, and signs the account out everywhere. The server can keep running.

```bash
# Setup
onritsu reset-password NAME
docker exec -it onritsu onritsu reset-password NAME

# Own build, without Docker as the user the server runs as
docker exec onritsu onritsu-server reset-password NAME
ONRITSU_DATA_DIR=/var/lib/onritsu onritsu-server reset-password NAME
```

After 5 wrong attempts the login is locked for 5 minutes, and for up to 15 minutes when it happens again. A new password does not end that, a restart of the server does.

## Moving from an older database

Only for the database of the player that came before Onritsu, with the tables `songs`, `playlists`, `playlist_songs` and `plays`. Create the owner account and let the first scan finish, then import playlists, plays and loudness values. Running it twice does no harm. With your own build:

```bash
ONRITSU_DATA_DIR=/var/lib/onritsu onritsu-server migrate-legacy /path/to/music.db <username>
# Docker, with the file in the data folder
docker exec onritsu onritsu-server migrate-legacy /data/music.db <username>
```

## External HTTP sidecar importer protocol

The server contains no media downloaders. Admins can register an external HTTP service in **Add music** that implements these endpoints. If a shared secret is set, Onritsu sends it as `Authorization: Bearer <shared_secret>`.

- `GET /capabilities` -> `{"name": "My Importer", "supports_search": true, "supports_url": true, "supports_library": true}` (optional). The apps only look at `supports_library`: with it they offer to import the data that the service gives its users.
- `GET /search?q=<query>` -> `{"items": [{"id": "...", "title": "...", "artist": "...", "album": "...", "duration_ms": 180000, "has_cover": true}]}`. Only `id` and `title` are required.
- `GET /cover?id=<id>` -> the cover of a result as JPEG, PNG or WebP, at most 2 MiB (optional, asked only for results with `has_cover`)
- `POST /import` receives `{"id": "...", "url": "...", "library_id": "...", "callback_upload_url": "...", "callback_token": "..."}` and returns `{"job_id": "..."}`
- `GET /jobs` -> `{"jobs": [{"id": "...", "status": "queued|running|done|error", "title": "...", "error": "..."}]}`. The apps show `error` as it is. Keep finished jobs for a few minutes: one that is missing here counts as failed.
- `POST /library` receives a file with such data, as the user picked it, and returns what is in it like the body of [`POST /import`](ARCHITECTURE.md#playlists-stats-and-presence), within 5 minutes. For other files it answers with an error status and `{"error": "..."}`, which the apps show as it is. Only needed with `supports_library`.

Set a job to `done` only after its upload was answered, so that the song is in the library when the apps ask for it.

The importer sends finished files as multipart `POST` to `callback_upload_url` with `Authorization: Bearer <callback_token>`. The token can only upload, only to that library, and expires after 24 hours. The upload never overwrites: a file that already exists with the same content is listed in `duplicates`, one with other content is stored as `name (2).ext`. Treat both as success.

Two more form fields are optional: `subfolder`, a path inside the library, and `public_cover_url`, a link to the cover of the uploaded files that anyone can open (`https`, at most 256 characters). Onritsu does not load that link. It is only shown as the picture in the Discord status, because Discord cannot reach a private server.
