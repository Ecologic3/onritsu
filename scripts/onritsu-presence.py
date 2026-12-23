#!/usr/bin/env python3
"""Discord Rich Presence for the desktop, using only the Python standard library.

Polls GET /api/v1/now-playing on an Onritsu server and shows the track as a
"Listening to" activity in the Discord desktop app on this computer. The status is
cleared when nothing plays or the server cannot be reached. Playback on Android is
skipped, because the Android app sets its own status.

The picture is the public cover link the server has for the track, then a cover from
MusicBrainz if that is turned on, then the image asset of the Discord application.

Usage:
  ONRITSU_URL=https://music.example.com \
  ONRITSU_API_KEY=onr_key_... \
  python3 scripts/onritsu-presence.py

ONRITSU_API_KEY    key with the scope "now_playing", it can read nothing else
ONRITSU_CA_FILE    PEM file of a private certificate authority, for a home CA
ONRITSU_POLL_SECS  seconds between two requests (default 5)
ONRITSU_MUSICBRAINZ  1 looks up covers on musicbrainz.org and coverartarchive.org (default 0)
DISCORD_APP_ID     another Discord application (default: Onritsu)
DISCORD_ART_ASSET  name of the image asset in that application (default "music")
"""
import http.client
import json
import os
import re
import select
import signal
import socket
import ssl
import struct
import sys
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import uuid
from email.utils import parsedate_to_datetime

ONRITSU_APP_ID = "1585316865616519266"  # Public, and the same for everyone.
OP_HANDSHAKE, OP_FRAME, OP_CLOSE, OP_PING, OP_PONG = range(5)
MAX_FAILS = 3
RECONNECT_SECS = 15
END_GRACE_SECS = 30
MAX_COVER_URL_LEN = 256


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """urllib would send the API key along to wherever the redirect points."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, f"redirects to {newurl}", headers, fp)


def tls_context(ca_file=None):
    context = ssl.create_default_context()
    if ca_file:
        context.load_verify_locations(cafile=ca_file)
        # Home CAs often lack the key usage extension that Python 3.13 insists on. The
        # certificate chain and the host name are still verified.
        context.verify_flags &= ~ssl.VERIFY_X509_STRICT
    return context


class Server:
    def __init__(self, url, api_key, ca_file=None):
        self.url = url.rstrip("/") + "/api/v1/now-playing"
        self.api_key = api_key
        self.opener = urllib.request.build_opener(
            NoRedirect, urllib.request.HTTPSHandler(context=tls_context(ca_file))
        )

    def now_playing(self):
        """Returns the reply and the server's own clock, which updated_at refers to."""
        req = urllib.request.Request(self.url, headers={"Authorization": "Bearer " + self.api_key})
        with self.opener.open(req, timeout=10) as res:
            np = json.loads(res.read() or b"{}")
            if not isinstance(np, dict):
                raise ValueError("unexpected reply")
            try:
                clock = parsedate_to_datetime(res.headers["Date"]).timestamp()
            except (TypeError, ValueError):
                clock = time.time()
        return np, clock


def is_active(np, clock):
    if not np or not np.get("playing") or not np.get("track_id") or np.get("source") == "android":
        return False
    updated_at = np.get("updated_at")
    duration = float(np.get("duration_ms") or 0) / 1000
    if updated_at and duration > 0:
        # The player reports every track change, pause and seek. Without any report for a whole
        # track length it is gone, even if the last report said "playing".
        speed = float(np.get("speed") or 1)
        return clock - updated_at <= duration / speed + END_GRACE_SECS
    return True


CREDIT = r"\s(?:feat|ft)\.?\s"


def main_part(name):
    """A name without what follows in brackets, guest credits and "- Single"."""
    name = unicodedata.normalize("NFKC", name).strip()
    return re.split(rf"\s*[(\[]|{CREDIT}|\s-\s(?:single|ep)$", name, maxsplit=1, flags=re.I)[0] or name


def letters(text):
    return "".join(c for c in text.lower() if c.isalnum())


def name_key(name):
    name = main_part(name)
    return letters(name) or name


def artist_key(name):
    """The order of the words does not count, because sort names are "Last, First"."""
    name = main_part(name)
    return "".join(sorted(letters(word) for word in re.split(r"[\s,]+", name))) or name


def artist_names(credit):
    """The whole credit and every artist in it."""
    credit = unicodedata.normalize("NFKC", credit).strip()
    return [credit] + [part.strip() for part in re.split(rf"[,;&/]|{CREDIT}", credit, flags=re.I) if part.strip()]


class CoverSearch:
    """Asks MusicBrainz for the release and the Cover Art Archive for its front cover.

    The rules are the same as in the Android app (CoverSearch.kt). Every method raises OSError
    or ValueError if the answer is unknown, which is not the same as "no cover".
    """

    MUSICBRAINZ = "https://musicbrainz.org/ws/2/"
    COVERS = "https://coverartarchive.org/release-group/"
    AGENT = "Onritsu-presence/1.0 (https://onritsu.app)"
    PAUSE_SECS = 1.1  # MusicBrainz allows one request a second.
    RETRY_SECS = (2, 5)
    MAX_COVERS = 3
    MAX_LENGTH_DIFF_MS = 10_000

    def __init__(self):
        self.follow = urllib.request.build_opener()
        self.stay = urllib.request.build_opener(NoRedirect)
        self.asked_at = 0

    def album_cover(self, artist, album):
        groups = self._search("release-group", "releasegroup", album, artist, 10).get("release-groups") or []
        return self._first_cover(
            g["id"] for g in groups if name_key(g["title"]) == name_key(album) and self._is_by(g, artist)
        )

    def song_cover(self, artist, title, album, duration_ms):
        found = {}
        for song in self._search("recording", "recording", title, artist, 25).get("recordings") or []:
            length = song.get("length")
            if name_key(song["title"]) != name_key(title) or not self._is_by(song, artist):
                continue
            if length and duration_ms and abs(length - duration_ms) > self.MAX_LENGTH_DIFF_MS:
                continue
            for release in song.get("releases") or []:
                group = release["release-group"]
                rank = (
                    not album or name_key(group.get("title") or release["title"]) != name_key(album),
                    bool(group.get("secondary-types")),  # Live, Compilation, Remix and so on.
                    release.get("status") != "Official",
                    release.get("date") or "9999",
                )
                found[group["id"]] = min(rank, found.get(group["id"], rank))
        return self._first_cover(sorted(found, key=found.get))

    @staticmethod
    def _is_by(entry, artist):
        names = set()
        for credit in entry.get("artist-credit") or []:
            who = credit.get("artist") or {}
            names.update([credit.get("name"), who.get("name"), who.get("sort-name")])
            names.update(alias.get("name") for alias in who.get("aliases") or [])
        return not {artist_key(n) for n in names if n}.isdisjoint(artist_key(n) for n in artist_names(artist))

    def _search(self, kind, field, name, artist, limit):
        def quoted(text):
            return '"' + main_part(text).replace("\\", "\\\\").replace('"', '\\"') + '"'

        artists = " OR ".join(f"artist:{q}" for q in dict.fromkeys(quoted(n) for n in artist_names(artist)[:2]))
        query = urllib.parse.urlencode({"query": f"{field}:{quoted(name)} AND ({artists})", "fmt": "json", "limit": limit})
        with self._request(self.follow, "GET", f"{self.MUSICBRAINZ}{kind}?{query}", self.PAUSE_SECS) as res:
            return json.loads(res.read())

    def _first_cover(self, group_ids):
        for group_id, _ in zip(group_ids, range(self.MAX_COVERS)):
            try:
                link = self._image_link(f"{self.COVERS}{group_id}/front-500")
                with self._request(self.follow, "HEAD", link) as res:
                    if res.headers.get_content_maintype() == "image" and len(link) <= MAX_COVER_URL_LEN:
                        return link
            except urllib.error.HTTPError as err:
                err.close()
                if err.code != 404:
                    raise
        return None

    def _image_link(self, url):
        """Where the archive keeps the image. This link stays the same, unlike the one after it."""
        try:
            self._request(self.stay, "HEAD", url).close()
        except urllib.error.HTTPError as err:
            if not err.headers.get("Location"):
                raise
            err.close()
            return err.headers["Location"].replace("http://", "https://", 1)
        return url

    def _request(self, opener, method, url, pause_secs=0):
        for wait in (0, *self.RETRY_SECS):
            time.sleep(max(wait, self.asked_at + pause_secs - time.monotonic(), 0))
            try:
                req = urllib.request.Request(url, headers={"User-Agent": self.AGENT}, method=method)
                return opener.open(req, timeout=10)
            except OSError as err:
                error = err
                if isinstance(err, urllib.error.HTTPError):
                    if err.code < 500 and err.code != 429:
                        raise
                    err.close()
            finally:
                if pause_secs:
                    self.asked_at = time.monotonic()
        raise error


class Covers:
    """Remembers what CoverSearch found. The search runs in the background."""

    MISS_SECS = 7 * 86_400
    FAIL_SECS = 60

    def __init__(self, path, search=None):
        self.path = path
        self.search = search or CoverSearch()
        self.worker = None
        self.retry_at = 0
        try:
            with open(path, encoding="utf-8") as file:
                self.known = json.load(file)
        except (OSError, ValueError):
            self.known = {}

    def get(self, np):
        """The cover, or None while it is unknown or if there is none."""
        artist, title, album = np.get("artist"), np.get("title"), np.get("album")
        if not artist or not title or artist == "Unknown Artist":
            return None
        steps = [(f"song\n{artist}\n{title}\n{album or ''}",
                  lambda: self.search.song_cover(artist, title, album, np.get("duration_ms")))]
        if album:
            steps.insert(0, (f"album\n{artist}\n{album}", lambda: self.search.album_cover(artist, album)))
        for key, _ in steps:
            if not self._is_known(key):
                break
            if self.known[key][0]:
                return self.known[key][0]
        else:
            return None
        if time.monotonic() >= self.retry_at and not (self.worker and self.worker.is_alive()):
            self.worker = threading.Thread(target=self._find, args=(steps,), daemon=True)
            self.worker.start()
        return None

    def _is_known(self, key):
        link, found_at = self.known.get(key, (None, 0))
        return bool(link) or time.time() - found_at < self.MISS_SECS

    def _find(self, steps):
        try:
            for key, search in steps:
                if not self._is_known(key):
                    self.known[key] = [search(), time.time()]
                    self._save()
                if self.known[key][0]:
                    return
        except (OSError, ValueError, KeyError, TypeError, http.client.HTTPException) as err:
            log("cover lookup:", err)
            self.retry_at = time.monotonic() + self.FAIL_SECS

    def _save(self):
        os.makedirs(os.path.dirname(self.path), exist_ok=True)
        with open(self.path + ".tmp", "w", encoding="utf-8") as file:
            json.dump(self.known, file, ensure_ascii=False)
        os.replace(self.path + ".tmp", self.path)


class DiscordIpc:
    def __init__(self, client_id):
        self.client_id = client_id
        self.sock = None

    def _paths(self):
        base = os.environ.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
        subs = ("", "app/com.discordapp.Discord/", "snap.discord/", ".flatpak/dev.vencord.Vesktop/xdg-run/")
        for sub in subs:
            for i in range(10):
                yield os.path.join(base, f"{sub}discord-ipc-{i}")

    def _read_exact(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise OSError("discord disconnected")
            buf += chunk
        return buf

    def _write(self, op, data):
        self.sock.sendall(struct.pack("<II", op, len(data)) + data)

    def _read_frame(self):
        """Next data frame, answering pings on the way."""
        while True:
            op, length = struct.unpack("<II", self._read_exact(8))
            data = self._read_exact(length)
            if op == OP_PING:
                self._write(OP_PONG, data)
            elif op == OP_CLOSE:
                raise OSError(f"discord closed: {data.decode(errors='replace')}")
            elif op == OP_FRAME:
                return json.loads(data)

    def connect(self):
        for path in self._paths():
            if not os.path.exists(path):
                continue
            self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            self.sock.settimeout(10)
            try:
                self.sock.connect(path)
                self._write(OP_HANDSHAKE, json.dumps({"v": 1, "client_id": self.client_id}).encode())
                self._read_frame()
                log("connected to Discord:", path)
                return True
            except (OSError, ValueError) as err:
                log(f"discord: {path}: {err}")
                self.close()
        return False

    def close(self):
        if self.sock:
            self.sock.close()
        self.sock = None

    def check(self):
        """Reads whatever Discord sent on its own. Raises OSError once Discord is gone."""
        while select.select([self.sock], [], [], 0)[0]:
            self._read_frame()

    def set_activity(self, activity):
        args = {"pid": os.getpid()}
        if activity is not None:
            args["activity"] = activity
        nonce = str(uuid.uuid4())
        self._write(OP_FRAME, json.dumps({"cmd": "SET_ACTIVITY", "args": args, "nonce": nonce}).encode())
        reply = self._read_frame()
        while reply.get("nonce") != nonce:
            reply = self._read_frame()
        if reply.get("evt") == "ERROR":
            log("discord rejected activity:", reply.get("data"))


def clamp_text(val, fallback):
    s = (val or "").strip() or fallback
    if len(s) < 2:
        s += "\u2800"
    return s[:128]


def started_at(np):
    return time.time() - float(np.get("position_ms") or 0) / 1000 / float(np.get("speed") or 1)


def build_activity(np, art="music"):
    speed = float(np.get("speed") or 1)
    dur_s = float(np.get("duration_ms") or 0) / 1000
    start = started_at(np)
    act = {
        "type": 2,
        "status_display_type": 2,
        "details": clamp_text(np.get("title"), "Unknown Track"),
        "state": clamp_text(np.get("artist"), "Unknown Artist"),
        "assets": {
            "large_image": art,
            "large_text": clamp_text(np.get("album") or np.get("title"), "Onritsu"),
        },
    }
    if dur_s > 0:
        act["timestamps"] = {
            "start": int(start * 1000),
            "end": int((start + dur_s / speed) * 1000),
        }
    return act


class Bridge:
    def __init__(self, server, ipc, art="music", covers=None):
        self.server = server
        self.ipc = ipc
        self.art = art
        self.covers = covers
        self.shown = None
        self.fails = 0
        self.last_error = None
        self.retry_at = 0

    def poll(self):
        """Current track, None when nothing should show, or False to leave the status as it is."""
        try:
            np, clock = self.server.now_playing()
        except (OSError, ValueError, http.client.HTTPException) as err:
            if isinstance(err, urllib.error.HTTPError):
                err.close()
                error = f"server answered {err.code} {err.reason}"
            else:
                error = f"server unreachable: {getattr(err, 'reason', err)}"
            if error != self.last_error:
                log(error)
            self.last_error = error
            self.fails += 1
            return None if self.fails >= MAX_FAILS else False
        if self.last_error:
            log("server is back")
        self.last_error = None
        self.fails = 0
        return np if is_active(np, clock) else None

    def show(self, np):
        if np is None:
            if self.shown != "clear":
                self.ipc.set_activity(None)
                self.shown = "clear"
                log("cleared")
            return
        art = np.get("public_cover_url") or (self.covers and self.covers.get(np)) or self.art
        key = (np["track_id"], float(np.get("speed") or 1), art)
        start = started_at(np)
        if isinstance(self.shown, tuple) and self.shown[:3] == key and abs(self.shown[3] - start) < 3:
            return
        self.ipc.set_activity(build_activity(np, art))
        self.shown = key + (start,)
        log("listening:", np.get("artist"), "-", np.get("title"), "" if art == self.art else "(with cover)")

    def step(self):
        np = self.poll()
        if self.ipc.sock is not None:
            try:
                self.ipc.check()
            except (OSError, ValueError) as err:
                self.lost(err)
        if self.ipc.sock is None:
            if time.monotonic() < self.retry_at:
                return
            if not self.ipc.connect():
                self.retry_at = time.monotonic() + RECONNECT_SECS
                return
            self.shown = None
        if np is False:
            return
        try:
            self.show(np)
        except (OSError, ValueError) as err:
            self.lost(err)

    def lost(self, err):
        log("discord:", err)
        self.ipc.close()
        self.shown = None


def main():
    env = os.environ.get
    url, api_key = env("ONRITSU_URL", ""), env("ONRITSU_API_KEY", "").strip()
    if not url or not api_key:
        sys.exit("Set ONRITSU_URL and ONRITSU_API_KEY in the environment.")
    try:
        server = Server(url, api_key, env("ONRITSU_CA_FILE"))
    except OSError as err:
        sys.exit(f"ONRITSU_CA_FILE: {err}")

    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    ipc = DiscordIpc(env("DISCORD_APP_ID", "").strip() or ONRITSU_APP_ID)
    covers = None
    if env("ONRITSU_MUSICBRAINZ") == "1":
        cache = env("XDG_CACHE_HOME") or os.path.expanduser("~/.cache")
        covers = Covers(os.path.join(cache, "onritsu", "covers.json"))
    bridge = Bridge(server, ipc, env("DISCORD_ART_ASSET", "music"), covers)
    poll_secs = max(1.0, float(env("ONRITSU_POLL_SECS", "5")))
    try:
        while True:
            bridge.step()
            time.sleep(poll_secs)
    finally:
        ipc.close()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
