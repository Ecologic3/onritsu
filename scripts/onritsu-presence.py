#!/usr/bin/env python3
"""Minimal stdlib-only Discord Rich Presence bridge for an Onritsu server.

Polls GET /api/v1/now-playing on your Onritsu server and sets a Discord
"Listening to" activity over the local Discord desktop IPC socket.
Skips Android playback so mobile Discord RPC doesn't duplicate status.

Usage:
  ONRITSU_URL=https://music.example.com \
  ONRITSU_API_KEY=onr_key_... \
  DISCORD_APP_ID=1234567890123456789 \
  python3 scripts/onritsu-presence.py
"""
import json
import os
import socket
import struct
import sys
import time
import urllib.error
import urllib.request
import uuid

SERVER = os.environ.get("ONRITSU_URL", "").rstrip("/")
API_KEY = os.environ.get("ONRITSU_API_KEY", "").strip()
CLIENT_ID = os.environ.get("DISCORD_APP_ID", "").strip()
POLL = float(os.environ.get("ONRITSU_POLL_SECS", "5"))
FALLBACK_ART = os.environ.get("DISCORD_ART_ASSET", "music")


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def fetch_now_playing():
    req = urllib.request.Request(SERVER + "/api/v1/now-playing", method="GET")
    req.add_header("Authorization", "Bearer " + API_KEY)
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.loads(r.read() or b"{}")


class DiscordIpc:
    def __init__(self):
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

    def _send(self, op, payload):
        data = json.dumps(payload).encode()
        self.sock.sendall(struct.pack("<II", op, len(data)) + data)
        op_in, length = struct.unpack("<II", self._read_exact(8))
        reply = json.loads(self._read_exact(length))
        if op_in == 2:
            raise OSError(f"discord closed: {reply}")
        return reply

    def connect(self):
        for path in self._paths():
            if not os.path.exists(path):
                continue
            sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            sock.settimeout(10)
            try:
                sock.connect(path)
            except OSError:
                sock.close()
                continue
            self.sock = sock
            try:
                self._send(0, {"v": 1, "client_id": CLIENT_ID})
                log("connected to Discord:", path)
                return True
            except OSError:
                self.close()
        return False

    def close(self):
        if self.sock:
            try:
                self.sock.close()
            except OSError:
                pass
        self.sock = None

    def set_activity(self, activity):
        args = {"pid": os.getpid()}
        if activity is not None:
            args["activity"] = activity
        reply = self._send(1, {"cmd": "SET_ACTIVITY", "args": args, "nonce": str(uuid.uuid4())})
        if reply.get("evt") == "ERROR":
            log("discord rejected activity:", reply.get("data"))


def clamp_text(val, fallback):
    s = (val or "").strip() or fallback
    if len(s) < 2:
        s += "\u2800"
    return s[:128]


def build_activity(np):
    now = time.time()
    speed = float(np.get("speed") or 1.0)
    pos_s = float(np.get("position_ms") or 0) / 1000.0
    dur_s = float(np.get("duration_ms") or 0) / 1000.0
    start = now - pos_s / speed
    act = {
        "type": 2,
        "status_display_type": 2,
        "details": clamp_text(np.get("title"), "Unknown Track"),
        "state": clamp_text(np.get("artist"), "Unknown Artist"),
        "assets": {
            "large_image": FALLBACK_ART,
            "large_text": clamp_text(np.get("album") or np.get("title"), "Onritsu"),
        },
    }
    if dur_s > 0:
        act["timestamps"] = {
            "start": int(start * 1000),
            "end": int((start + dur_s / speed) * 1000),
        }
    return act


def main():
    if not SERVER or not API_KEY or not CLIENT_ID:
        sys.exit("Set ONRITSU_URL, ONRITSU_API_KEY, and DISCORD_APP_ID in environment.")

    ipc = DiscordIpc()
    shown = None
    fails = 0
    while True:
        try:
            np = fetch_now_playing()
            fails = 0
        except urllib.error.HTTPError as err:
            log(f"server HTTP {err.code}")
            np = None
            fails += 1
        except (urllib.error.URLError, OSError, ValueError) as err:
            if fails == 0:
                log("server unreachable:", err)
            np = None
            fails += 1

        if np is None and fails < 3:
            time.sleep(POLL)
            continue

        if ipc.sock is None and not ipc.connect():
            shown = None
            time.sleep(15)
            continue

        try:
            active = np and np.get("playing") and np.get("source") != "android"
            if active:
                speed = float(np.get("speed") or 1.0)
                pos_s = float(np.get("position_ms") or 0) / 1000.0
                start = time.time() - pos_s / speed
                key = (np.get("track_id"), speed)
                if not (isinstance(shown, tuple) and shown[:2] == key and abs(shown[2] - start) < 3.0):
                    ipc.set_activity(build_activity(np))
                    shown = key + (start,)
                    log("listening:", np.get("artist"), "-", np.get("title"))
            elif shown != "clear":
                ipc.set_activity(None)
                shown = "clear"
                log("cleared")
        except (OSError, ValueError) as err:
            log("discord:", err)
            ipc.close()
            shown = None

        time.sleep(POLL)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
