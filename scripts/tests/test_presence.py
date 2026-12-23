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
import urllib.parse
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


    def test_the_picture_is_the_servers_link_then_a_found_cover_then_the_asset(self):
        found = {}
        self.bridge.covers = mock.Mock(get=lambda np: found.get(np["title"]))
        self.server.reply = track()
        self.bridge.step()
        found["Song"] = "https://covers.example.com/found.jpg"
        self.bridge.step()
        self.bridge.step()
        self.server.reply = track(public_cover_url="https://covers.example.com/own.jpg")
        self.bridge.step()
        images = [a["assets"]["large_image"] for a in self.discord.activities]
        self.assertEqual(images, ["music", "https://covers.example.com/found.jpg", "https://covers.example.com/own.jpg"])


def credit(name, sort_name=None):
    return [{"name": name, "artist": {"name": name, "sort-name": sort_name or name}}]


class FakeArchive(http.server.BaseHTTPRequestHandler):
    """MusicBrainz, the Cover Art Archive and the image host in one."""

    def answer(self, code, body=b"", **headers):
        self.send_response(code)
        for name, value in headers.items():
            self.send_header(name.replace("_", "-"), value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        url = urllib.parse.urlsplit(self.path)
        self.server.seen.append(url.path)
        if self.server.failures:
            return self.answer(self.server.failures.pop())
        self.server.queries.append(urllib.parse.parse_qs(url.query)["query"][0])
        self.answer(200, json.dumps(self.server.answers.get(url.path, {})).encode())

    def do_HEAD(self):
        self.server.seen.append(self.path)
        if self.path.startswith("/images/"):
            return self.answer(200, Content_Type="image/jpeg")
        group = self.path.split("/")[2]
        if group in self.server.covers:
            return self.answer(307, Location=f"/images/{group}.jpg")
        self.answer(404)

    def log_message(self, *args):
        pass


class CoverSearch(unittest.TestCase):
    def setUp(self):
        self.archive = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeArchive)
        self.archive.seen, self.archive.queries, self.archive.failures = [], [], []
        self.archive.answers, self.archive.covers = {}, set()
        threading.Thread(target=self.archive.serve_forever, daemon=True).start()
        self.addCleanup(self.archive.server_close)
        self.addCleanup(self.archive.shutdown)
        base = f"http://127.0.0.1:{self.archive.server_port}"
        self.search = presence.CoverSearch()
        self.search.MUSICBRAINZ, self.search.COVERS = f"{base}/mb/", f"{base}/caa/"
        self.search.PAUSE_SECS, self.search.RETRY_SECS = 0, (0, 0)
        # The fake host has no TLS, and redirects there without a host name.
        self.search._image_link = lambda url: base + self.link(url)
        self.link = lambda url: presence.CoverSearch._image_link(self.search, url)

    def test_finds_the_album_under_other_spellings(self):
        self.archive.covers = {"right"}
        self.archive.answers["/mb/release-group"] = {"release-groups": [
            {"id": "other-artist", "title": "Discovery", "artist-credit": credit("Somebody")},
            {"id": "remix", "title": "Discovery Remixed", "artist-credit": credit("Yonezu Kenshi")},
            {"id": "right", "title": "DISCOVERY", "artist-credit": credit("米津玄師", "Yonezu, Kenshi")},
        ]}
        link = self.search.album_cover("Kenshi Yonezu", "Discovery (Deluxe Edition)")
        self.assertTrue(link.endswith("/images/right.jpg"))
        self.assertEqual(self.archive.queries, ['releasegroup:"Discovery" AND (artist:"Kenshi Yonezu")'])

    def test_prefers_the_first_official_release_of_the_same_recording(self):
        def release(group, date, status="Official", *kinds):
            return {"title": group, "date": date, "status": status,
                    "release-group": {"id": group, "title": group, "secondary-types": list(kinds)}}

        self.archive.covers = {"live", "hits", "bootleg", "later", "album"}
        self.archive.answers["/mb/recording"] = {"recordings": [
            {"title": "Song", "length": 300_000, "artist-credit": credit("Artist"), "releases": [release("live", "1990")]},
            {"title": "Song Two", "length": 200_000, "artist-credit": credit("Artist"), "releases": [release("x", "1990")]},
            {"title": "Song", "length": 201_000, "artist-credit": credit("Artist"), "releases": [
                release("hits", "1991", "Official", "Compilation"), release("bootleg", "1992", "Bootleg"),
                release("later", "1999"), release("no-cover", "1993"), release("album", "1994"),
            ]},
        ]}
        self.assertTrue(self.search.song_cover("Artist", "Song", None, 200_000).endswith("/images/album.jpg"))
        self.assertTrue(self.search.song_cover("Artist", "Song", "Later", 200_000).endswith("/images/later.jpg"))

    def test_tries_again_and_tells_an_error_from_no_cover(self):
        self.archive.failures = [503, 503]
        self.assertIsNone(self.search.album_cover('A "B" & C', "Album"))
        self.assertEqual(self.archive.queries, ['releasegroup:"Album" AND (artist:"A \\"B\\" & C" OR artist:"A \\"B\\"")'])
        self.archive.failures = [503] * 3
        with self.assertRaises(urllib.error.HTTPError) as caught:
            self.search.album_cover("Artist", "Album")
        caught.exception.close()


class Covers(unittest.TestCase):
    def setUp(self):
        folder = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, folder)
        self.path = os.path.join(folder, "onritsu", "covers.json")
        self.search = mock.Mock()
        self.search.album_cover.return_value = None
        self.search.song_cover.return_value = "https://covers.example.com/song.jpg"

    def get(self, covers, np=TRACK):
        first = covers.get(np)
        if covers.worker:
            covers.worker.join()
        return first, covers.get(np)

    def test_remembers_hits_and_misses(self):
        link = "https://covers.example.com/song.jpg"
        self.assertEqual(self.get(presence.Covers(self.path, self.search)), (None, link))
        self.assertEqual(self.get(presence.Covers(self.path, self.search)), (link, link))
        self.search.album_cover.assert_called_once_with("Artist", "Album")
        self.search.song_cover.assert_called_once_with("Artist", "Song", "Album", 200_000)

    def test_an_error_is_not_a_miss(self):
        self.search.album_cover.side_effect = urllib.error.URLError("down")
        covers = presence.Covers(self.path, self.search)
        self.assertEqual(self.get(covers), (None, None))
        self.assertEqual(self.search.album_cover.call_count, 1)
        self.search.album_cover.side_effect = None
        covers.retry_at = 0
        self.assertEqual(self.get(covers), (None, "https://covers.example.com/song.jpg"))

    def test_untagged_songs_are_not_looked_up(self):
        covers = presence.Covers(self.path, self.search)
        self.assertEqual(self.get(covers, {**TRACK, "artist": "Unknown Artist"}), (None, None))
        self.assertEqual(self.search.mock_calls, [])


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
