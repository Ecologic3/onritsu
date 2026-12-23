import contextlib
import http.server
import importlib.util
import json
import os
import shutil
import socket
import ssl
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

SCRIPTS = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("onritsu_presence", SCRIPTS / "onritsu-presence.py")
presence = importlib.util.module_from_spec(spec)
spec.loader.exec_module(presence)
presence.log = lambda *args: None

TRACK = {
    "track_id": "t1", "title": "Song", "artist": "Artist", "album": "Album", "duration_ms": 200_000,
    "position_ms": 50_000, "speed": 1.0, "playing": True, "source": "web", "updated_at": 1000,
}


def track(**changes):
    return {**TRACK, "updated_at": time.time(), **changes}


class FakeDiscord:
    """Speaks just enough of Discord's IPC protocol, and pings before every answer."""

    def __init__(self, folder):
        self.path = os.path.join(folder, "discord-ipc-0")
        self.activities = []
        self.pongs = 0
        self.start()

    def start(self):
        self.server = socket.socket(socket.AF_UNIX)
        self.server.bind(self.path)
        self.server.listen()
        self.conns = []
        threading.Thread(target=self._accept, args=(self.server,), daemon=True).start()

    def stop(self):
        self.server.close()
        os.unlink(self.path)
        for conn in self.conns:
            with contextlib.suppress(OSError):
                conn.shutdown(socket.SHUT_RDWR)

    def _accept(self, server):
        with contextlib.suppress(OSError):
            while True:
                conn, _ = server.accept()
                self.conns.append(conn)
                threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn):
        with contextlib.suppress(OSError, struct.error):
            while True:
                op, length = struct.unpack("<II", conn.recv(8, socket.MSG_WAITALL))
                data = conn.recv(length, socket.MSG_WAITALL)
                if op == presence.OP_PONG:
                    self.pongs += 1
                    continue
                body = json.loads(data)
                if op == presence.OP_FRAME:
                    self.activities.append(body["args"].get("activity"))
                self._send(conn, presence.OP_PING, {})
                self._send(conn, presence.OP_FRAME, {"nonce": body.get("nonce"), "evt": None})

    @staticmethod
    def _send(conn, op, body):
        data = json.dumps(body).encode()
        conn.sendall(struct.pack("<II", op, len(data)) + data)


class FakeServer:
    reply = None

    def now_playing(self):
        if isinstance(self.reply, Exception):
            raise self.reply
        return self.reply, time.time()


class Active(unittest.TestCase):
    def test_only_a_playing_desktop_track(self):
        self.assertTrue(presence.is_active(TRACK, 1010))
        self.assertFalse(presence.is_active({**TRACK, "playing": False}, 1010))
        self.assertFalse(presence.is_active({**TRACK, "source": "android"}, 1010))
        self.assertFalse(presence.is_active({"playing": False, "track_id": None}, 1010))

    def test_old_reports_expire(self):
        self.assertTrue(presence.is_active(TRACK, 1000 + 200 + 29))
        self.assertFalse(presence.is_active(TRACK, 1000 + 200 + 31))
        self.assertFalse(presence.is_active({**TRACK, "speed": 2.0}, 1000 + 100 + 31))


class Bridge(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.folder)
        patch = mock.patch.dict(os.environ, {"XDG_RUNTIME_DIR": self.folder})
        patch.start()
        self.addCleanup(patch.stop)
        self.discord = FakeDiscord(self.folder)
        self.addCleanup(self.discord.stop)
        self.server = FakeServer()
        self.bridge = presence.Bridge(self.server, presence.DiscordIpc("1"))
        self.addCleanup(self.bridge.ipc.close)

    def test_shows_once_and_clears(self):
        self.server.reply = track()
        self.bridge.step()
        self.server.reply = track(position_ms=50_500)
        self.bridge.step()
        self.assertEqual([a["details"] for a in self.discord.activities], ["Song"])
        self.server.reply = track(position_ms=120_000)
        self.bridge.step()
        self.assertEqual(len(self.discord.activities), 2)
        self.server.reply = track(playing=False)
        self.bridge.step()
        self.bridge.step()
        self.assertEqual(self.discord.activities[2:], [None])
        self.assertGreater(self.discord.pongs, 0)

    def test_clears_when_the_server_stays_away(self):
        self.server.reply = track()
        self.bridge.step()
        self.server.reply = urllib.error.URLError("refused")
        self.bridge.step()
        self.bridge.step()
        self.assertEqual(len(self.discord.activities), 1)
        self.bridge.step()
        self.assertEqual(self.discord.activities[1:], [None])

    def test_reconnects_and_shows_the_track_again(self):
        self.server.reply = track()
        self.bridge.step()
        self.discord.stop()
        self.bridge.step()
        self.assertIsNone(self.bridge.ipc.sock)
        self.discord.start()
        self.bridge.retry_at = 0
        self.bridge.step()
        self.assertEqual([a["details"] for a in self.discord.activities], ["Song", "Song"])


class Handler(http.server.BaseHTTPRequestHandler):
    seen = []

    def do_GET(self):
        self.seen.append((self.path, self.headers.get("Authorization")))
        if self.path.startswith("/moved"):
            self.send_response(302)
            self.send_header("Location", "/elsewhere")
            self.end_headers()
            return
        body = json.dumps(TRACK).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


@contextlib.contextmanager
def web_server(context=None):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    if context:
        server.socket = context.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield server.server_port
    finally:
        server.shutdown()
        server.server_close()


class Http(unittest.TestCase):
    def setUp(self):
        Handler.seen.clear()

    def test_reads_track_and_clock(self):
        with web_server() as port:
            np, clock = presence.Server(f"http://127.0.0.1:{port}/", "onr_key_x").now_playing()
        self.assertEqual(np["title"], "Song")
        self.assertAlmostEqual(clock, time.time(), delta=3)
        self.assertEqual(Handler.seen, [("/api/v1/now-playing", "Bearer onr_key_x")])

    def test_does_not_follow_redirects(self):
        with web_server() as port, self.assertRaises(urllib.error.HTTPError) as caught:
            presence.Server(f"http://127.0.0.1:{port}/moved", "onr_key_x").now_playing()
        caught.exception.close()
        self.assertEqual(len(Handler.seen), 1)

    @unittest.skipUnless(shutil.which("openssl"), "needs openssl")
    def test_private_ca_only_when_configured(self):
        with tempfile.TemporaryDirectory() as tmp:
            def openssl(*args):
                subprocess.run(["openssl", *args], cwd=tmp, check=True, capture_output=True)

            Path(tmp, "ca.cnf").write_text("[req]\ndistinguished_name=dn\n[dn]\n[ca]\nbasicConstraints=critical,CA:TRUE\n")
            Path(tmp, "san").write_text("subjectAltName=IP:127.0.0.1\n")
            openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.pem",
                    "-subj", "/CN=Home CA", "-days", "2", "-config", "ca.cnf", "-extensions", "ca")
            openssl("req", "-newkey", "rsa:2048", "-nodes", "-keyout", "srv.key", "-out", "srv.csr", "-subj", "/CN=x")
            openssl("x509", "-req", "-in", "srv.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial",
                    "-out", "srv.pem", "-days", "2", "-extfile", "san")
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(f"{tmp}/srv.pem", f"{tmp}/srv.key")
            with web_server(context) as port:
                url = f"https://127.0.0.1:{port}"
                with self.assertRaises(urllib.error.URLError) as caught:
                    presence.Server(url, "k").now_playing()
                self.assertIsInstance(caught.exception.reason, ssl.SSLCertVerificationError)
                self.assertEqual(presence.Server(url, "k", f"{tmp}/ca.pem").now_playing()[0]["title"], "Song")
                with self.assertRaises(urllib.error.URLError):
                    presence.Server(url.replace("127.0.0.1", "localhost"), "k", f"{tmp}/ca.pem").now_playing()


if __name__ == "__main__":
    unittest.main()
