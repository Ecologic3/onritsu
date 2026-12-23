#!/usr/bin/env python3
"""Discord Rich Presence for the desktop, using only the Python standard library.

Polls GET /api/v1/now-playing on an Onritsu server and shows the track as a
"Listening to" activity in the Discord desktop app on this computer. The status is
cleared when nothing plays or the server cannot be reached. Playback on Android is
skipped, because the Android app sets its own status.

Usage:
  ONRITSU_URL=https://music.example.com \
  ONRITSU_API_KEY=onr_key_... \
  DISCORD_APP_ID=1234567890123456789 \
  python3 scripts/onritsu-presence.py

ONRITSU_API_KEY    key with the scope "now_playing", it can read nothing else
ONRITSU_CA_FILE    PEM file of a private certificate authority, for a home CA
ONRITSU_POLL_SECS  seconds between two requests (default 5)
DISCORD_ART_ASSET  name of the image asset in your Discord application (default "music")
"""
import http.client
import json
import os
import select
import signal
import socket
import ssl
import struct
import sys
import time
import urllib.error
import urllib.request
import uuid
from email.utils import parsedate_to_datetime

OP_HANDSHAKE, OP_FRAME, OP_CLOSE, OP_PING, OP_PONG = range(5)
MAX_FAILS = 3
RECONNECT_SECS = 15
END_GRACE_SECS = 30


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
    def __init__(self, server, ipc, art="music"):
        self.server = server
        self.ipc = ipc
        self.art = art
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
        key = (np["track_id"], float(np.get("speed") or 1))
        start = started_at(np)
        if isinstance(self.shown, tuple) and self.shown[:2] == key and abs(self.shown[2] - start) < 3:
            return
        self.ipc.set_activity(build_activity(np, self.art))
        self.shown = key + (start,)
        log("listening:", np.get("artist"), "-", np.get("title"))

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
    url, api_key, app_id = env("ONRITSU_URL", ""), env("ONRITSU_API_KEY", "").strip(), env("DISCORD_APP_ID", "").strip()
    if not url or not api_key or not app_id:
        sys.exit("Set ONRITSU_URL, ONRITSU_API_KEY, and DISCORD_APP_ID in the environment.")
    try:
        server = Server(url, api_key, env("ONRITSU_CA_FILE"))
    except OSError as err:
        sys.exit(f"ONRITSU_CA_FILE: {err}")

    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    ipc = DiscordIpc(app_id)
    bridge = Bridge(server, ipc, env("DISCORD_ART_ASSET", "music"))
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
