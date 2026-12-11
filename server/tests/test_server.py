"""Onda Server against a stand-in for Proton's tool: users, sign-in, scan, tags, the Drive index, sharing and streaming."""
import hashlib
import http.client
import json
import os
import shutil
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from mutagen.id3 import APIC, ID3, TALB, TIT2, TPE1  # noqa: E402
from mutagen.mp3 import MP3  # noqa: E402

from onda_server import tags  # noqa: E402
from onda_server.hub import Hub  # noqa: E402
from onda_server.store import Refused, Store  # noqa: E402
from onda_server.web import serve  # noqa: E402

FAKE = os.path.join(os.path.dirname(__file__), "fake_proton_drive.py")
os.chmod(FAKE, os.stat(FAKE).st_mode | stat.S_IXUSR)


def mp3(path, frames=200, **id3):
    """Silent MPEG-1 Layer III frames (128 kbps, 44.1 kHz), with ID3 tags when given."""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write((b"\xff\xfb\x90\x64" + bytes(413)) * frames)
    if id3:
        t = ID3()
        t.add(TIT2(encoding=3, text=id3["title"]))
        t.add(TPE1(encoding=3, text=id3["artist"]))
        t.add(TALB(encoding=3, text=id3["album"]))
        if id3.get("cover"):
            t.add(APIC(encoding=3, mime="image/jpeg", type=3, desc="Cover", data=id3["cover"]))
        t.save(path)


def until(check, seconds=30):
    end = time.time() + seconds
    while time.time() < end:
        if check():
            return True
        time.sleep(0.1)
    raise AssertionError("timed out")


class NamesTest(unittest.TestCase):
    def test_names(self):
        self.assertEqual(tags.from_names("Artist A/Album X/01 Song One.mp3"),
                         {"title": "Song One", "artist": "Artist A", "album": "Album X", "albumArtist": "Artist A", "track": 1})
        n = tags.from_names("Band - Tagged.mp3")
        self.assertEqual((n["artist"], n["title"], n["album"]), ("Band", "Tagged", ""))
        n = tags.from_names("Mix/Band - Thing.flac")
        self.assertEqual((n["artist"], n["title"], n["album"]), ("Band", "Thing", "Mix"))

    def test_missing_takes_only_what_the_file_lacks(self):
        found = {"title": "Real", "artist": None, "album": None, "track": 0, "cover": None}
        add = tags.missing(found, {"title": "Name", "artist": "A", "album": "B", "track": 3}, (b"img", "image/jpeg"))
        self.assertEqual(add, {"artist": "A", "album": "B", "track": 3, "cover": (b"img", "image/jpeg")})
        self.assertEqual(tags.missing({"title": "T", "artist": "A", "album": "B", "track": 1, "cover": (b"x", "image/png")},
                                      {"title": "N", "artist": "A2", "album": "B2", "track": 2}, (b"img", "image/jpeg")), {})


class StoreTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.store = Store(self.dir)

    def tearDown(self):
        self.store.close()
        shutil.rmtree(self.dir)

    def test_users_passwords_tokens_and_shares(self):
        s = self.store
        self.assertFalse(s.has_users())
        s.add_user("Tim", "long enough", admin=True)
        s.add_user("anna", "another one")
        self.assertTrue(s.check("tim", "long enough"))
        self.assertFalse(s.check("tim", "wrong one!"))
        self.assertFalse(s.check("nobody", "long enough"))
        self.assertRaises(Refused, s.add_user, "anna", "whatever123")
        self.assertRaises(Refused, s.add_user, "bad name", "whatever123")
        self.assertRaises(Refused, s.add_user, "ok", "short")
        t = s.new_token("anna", "Phone")
        self.assertEqual(s.token_user(t), "anna")
        s.set_password("anna", "a new password")
        self.assertIsNone(s.token_user(t), "a new password signs every device out")
        s.set_listens("anna", ["tim", "anna", "ghost"])
        self.assertEqual(s.owners_for("anna"), ["tim"])
        self.assertRaises(Refused, s.set_admin, "tim", False)
        self.assertRaises(Refused, s.delete_user, "tim")
        s.delete_user("anna")
        self.assertIsNone(s.user("anna"))
        again = Store(self.dir)
        self.assertEqual(again.password("tim"), "long enough", "the key is kept, so passwords survive a restart")
        again.close()
        with open(os.path.join(self.dir, "onda.db"), "rb") as f:
            self.assertNotIn(b"long enough", f.read(), "passwords aren't stored in the clear")


class ServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.drive = os.path.join(self.tmp, "drive")
        os.environ["ONDA_FAKE_DRIVE"] = self.drive
        os.environ["ONDA_FAKE_SLOW"] = "0"
        self.cover = b"\xff\xd8\xff\xe0fake jpeg"
        mp3(os.path.join(self.drive, "Music/Artist A/Album X/01 Song One.mp3"))
        with open(os.path.join(self.drive, "Music/Artist A/Album X/cover.jpg"), "wb") as f:
            f.write(self.cover)
        mp3(os.path.join(self.drive, "Music/Band - Tagged.mp3"), title="Tagged Title", artist="The Band", album="Tags",
            cover=b"\xff\xd8\xff\xe0own cover")
        with open(os.path.join(self.drive, "Music/notes.txt"), "w") as f:
            f.write("not a song")
        self.servers = []

    def tearDown(self):
        for server, hub in self.servers:
            server.shutdown()
            server.server_close()
            hub.stop()
            hub.store.close()
        shutil.rmtree(self.tmp, ignore_errors=True)  # the server's threads may still be finishing a file in it

    def start(self, data):
        store = Store(data)
        hub = Hub(store, FAKE, data, os.path.join(data, "cache"), 50 * 1024 ** 2, own_store=False)
        server = serve(store, hub, 0)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.servers.append((server, hub))
        return server.server_address[1], hub

    def call(self, port, method, path, body=None, token=None, headers=None):
        c = http.client.HTTPConnection("127.0.0.1", port, timeout=60)
        h = dict(headers or {})
        if body is not None:
            h["Content-Type"] = "application/json"
        if token:
            h["Authorization"] = "Bearer " + token
        c.request(method, path, json.dumps(body) if body is not None else None, h)
        r = c.getresponse()
        data = r.read()
        c.close()
        return r.status, (json.loads(data) if r.getheader("Content-Type", "").startswith("application/json") else data), r

    def sub(self, port, method, user, password, **params):
        salt = "abc123"
        q = urllib.parse.urlencode(dict(u=user, t=hashlib.md5((password + salt).encode()).hexdigest(), s=salt, v="1.16.1", c="Onda", f="json",
                                        **params))
        return self.call(port, "GET", f"/rest/{method}?{q}")

    def test_everything_from_sign_in_to_streaming(self):
        data = os.path.join(self.tmp, "data")
        port, hub = self.start(data)
        status, st, _ = self.call(port, "GET", "/api/status")
        self.assertTrue(st["setup"])
        status, r, resp = self.call(port, "POST", "/api/setup", {"name": "tim", "password": "secret pass"})
        self.assertEqual(status, 200)
        self.assertIn("HttpOnly", resp.getheader("Set-Cookie"))
        tim = r["token"]
        self.assertEqual(self.call(port, "POST", "/api/setup", {"name": "eve", "password": "secret pass"})[0], 400)
        self.assertEqual(self.call(port, "POST", "/api/scan", None, tim)[0], 400, "posts need JSON (no cross-site forms)")

        # Proton sign-in: the link comes from the tool; done when the user approves on Proton's page.
        status, r, _ = self.call(port, "POST", "/api/proton/connect", {}, tim)
        self.assertTrue(r["signInUrl"].startswith("https://account.proton.me/"))
        self.assertEqual(self.call(port, "GET", "/api/me", None, tim)[1]["proton"]["proton"], "waiting")
        open(os.path.join(self.tmp, "approve"), "w").close()
        until(lambda: self.call(port, "GET", "/api/me", None, tim)[1]["proton"]["proton"] == "connected")

        status, r, _ = self.call(port, "GET", "/api/proton/folders?path=/my-files", None, tim)
        self.assertEqual(r["folders"], ["Music"])
        self.call(port, "POST", "/api/folders", {"folders": ["/my-files/Music"]}, tim)
        until(lambda: (lambda l: l["songs"] == 2 and l["withDetails"] == 2 and not l["indexing"] and not l["scanning"])(
            self.call(port, "GET", "/api/me", None, tim)[1]["library"]))

        # Tags: read from the file, or from names and written into the file (with the folder's cover).
        status, r, _ = self.sub(port, "search3", "tim", "secret pass", query='""', songCount=500, songOffset=0)
        songs = {s["title"]: s for s in r["subsonic-response"]["searchResult3"]["song"]}
        self.assertEqual(set(songs), {"Song One", "Tagged Title"})
        self.assertEqual((songs["Song One"]["artist"], songs["Song One"]["album"], songs["Song One"]["track"]), ("Artist A", "Album X", 1))
        self.assertEqual((songs["Tagged Title"]["artist"], songs["Tagged Title"]["album"]), ("The Band", "Tags"))
        self.assertGreater(songs["Song One"]["duration"], 0)
        written = ID3(os.path.join(self.drive, "Music/Artist A/Album X/01 Song One.mp3"))
        self.assertEqual((str(written["TIT2"]), str(written["TPE1"]), str(written["TALB"])), ("Song One", "Artist A", "Album X"))
        self.assertEqual(written.getall("APIC")[0].data, self.cover)
        with open(os.path.join(self.tmp, "uploads.log")) as f:
            uploads = f.read().splitlines()
        self.assertIn("/my-files/Music/Artist A/Album X/01 Song One.mp3", uploads)
        self.assertNotIn("/my-files/Music/Band - Tagged.mp3", uploads, "a file with all its details is left alone")
        with open(os.path.join(self.drive, "Onda/onda-library.json")) as f:
            index = json.load(f)
        self.assertEqual({s["title"] for s in index["songs"]}, {"Song One", "Tagged Title"})

        # Covers and streaming with byte ranges.
        status, img, _ = self.sub(port, "getCoverArt", "tim", "secret pass", id=songs["Tagged Title"]["coverArt"])
        self.assertEqual(img, b"\xff\xd8\xff\xe0own cover")
        with open(os.path.join(self.drive, "Music/Band - Tagged.mp3"), "rb") as f:
            whole = f.read()
        status, got, resp = self.sub(port, "stream", "tim", "secret pass", id=songs["Tagged Title"]["id"])
        self.assertEqual((status, got), (200, whole))
        q = "u=tim&p=" + urllib.parse.quote("secret pass") + "&f=json&id=" + songs["Tagged Title"]["id"]
        status, part, resp = self.call(port, "GET", "/rest/stream.view?" + q, headers={"Range": "bytes=100-199"})
        self.assertEqual((status, part, resp.getheader("Content-Range")), (206, whole[100:200], f"bytes 100-199/{len(whole)}"))

        # A song streams while it's still coming from Drive.
        shutil.rmtree(os.path.join(data, "cache", "tim"))
        os.makedirs(os.path.join(data, "cache", "tim"))
        os.environ["ONDA_FAKE_SLOW"] = "0.01"
        status, got, _ = self.sub(port, "download", "tim", "secret pass", id=songs["Song One"]["id"])
        with open(os.path.join(self.drive, "Music/Artist A/Album X/01 Song One.mp3"), "rb") as f:
            self.assertEqual(got, f.read())
        os.environ["ONDA_FAKE_SLOW"] = "0"

        # A listener sees nothing until the admin shares a library with them.
        self.call(port, "POST", "/api/users", {"name": "anna", "password": "anna pass 1"}, tim)
        status, r, _ = self.sub(port, "search3", "anna", "anna pass 1", query="")
        self.assertEqual(r["subsonic-response"]["searchResult3"]["song"], [])
        status, r, _ = self.sub(port, "stream", "anna", "anna pass 1", id=songs["Song One"]["id"])
        self.assertEqual(r["subsonic-response"]["error"]["code"], 70)
        anna = self.call(port, "POST", "/api/login", {"name": "anna", "password": "anna pass 1"})[1]["token"]
        self.assertEqual(self.call(port, "GET", "/api/users", None, anna)[0], 403)
        self.call(port, "POST", "/api/users/anna", {"listensTo": ["tim"]}, tim)
        status, r, _ = self.sub(port, "search3", "anna", "anna pass 1", query="song one")
        self.assertEqual([s["title"] for s in r["subsonic-response"]["searchResult3"]["song"]], ["Song One"])
        self.assertEqual(self.call(port, "GET", "/api/me", None, anna)[1]["shared"], [{"owner": "tim", "songs": 2}])
        status, got, _ = self.sub(port, "stream", "anna", "anna pass 1", id=songs["Tagged Title"]["id"])
        self.assertEqual(got, whole)

        # Wrong passwords are refused. An app repeating an old one isn't locked out; guessing different ones gets slowed down.
        for _ in range(8):
            r = self.sub(port, "ping", "tim", "old password")[1]
            self.assertEqual(r["subsonic-response"]["error"]["code"], 40)
        self.assertEqual(self.sub(port, "ping", "tim", "secret pass")[1]["subsonic-response"]["status"], "ok")
        for i in range(5):
            self.sub(port, "ping", "tim", f"guess {i}")
        self.assertEqual(self.sub(port, "ping", "tim", "secret pass")[1]["subsonic-response"]["status"], "failed")
        self.assertEqual(self.sub(port, "ping", "anna", "anna pass 1")[1]["subsonic-response"]["status"], "ok", "others aren't locked out")

        # A new server for the same Drive takes the details from Drive's index file instead of reading every song again.
        port2, hub2 = self.start(os.path.join(self.tmp, "data2"))
        self.call(port2, "POST", "/api/setup", {"name": "tim", "password": "secret pass"})
        hub2.session("tim")  # same Proton sign-in in the stand-in tool
        os.makedirs(os.path.join(self.tmp, "data2", "users", "tim", "proton"), exist_ok=True)
        open(os.path.join(self.tmp, "data2", "users", "tim", "proton", "fake-session"), "w").close()
        hub2.store.set_settings("tim", folders=["/my-files/Music"])
        lib = hub2.library("tim")
        lib.scan()
        self.assertEqual({s["title"] for s in lib.list() if s["tagged"] == s["rev"]}, {"Song One", "Tagged Title"})


if __name__ == "__main__":
    unittest.main()
