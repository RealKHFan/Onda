"""More of Onda Server: accounts and admins, Subsonic methods, byte ranges, tag formats, the cache, changed and removed songs,
failed downloads and sign-ins, and each user's own password store."""
import hashlib
import http.client
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse

sys.path.insert(0, os.path.dirname(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from onda_server import proton, tags  # noqa: E402
from onda_server.hub import Hub  # noqa: E402
from onda_server.library import Cache  # noqa: E402
from onda_server.store import Store  # noqa: E402
from onda_server.web import serve  # noqa: E402
from test_server import FAKE, mp3, until  # noqa: E402


class ParseTest(unittest.TestCase):
    def test_lists_keep_only_entries_that_can_be_addressed(self):
        text = "notice before the list\n" + json.dumps([
            {"uid": "a", "name": {"ok": True, "value": "Song.mp3"}, "type": "file",
             "activeRevision": {"uid": "r1", "claimedSize": 123, "claimedDigests": {"sha1": "abc"}}},
            {"uid": "b", "name": {"ok": True, "value": "Folder"}, "type": "folder"},
            {"uid": "c", "name": {"ok": False, "error": {}}, "type": "file"},
            {"uid": "d", "name": {"ok": True, "value": "a/b.mp3"}, "type": "file"},
            {"name": {"ok": True, "value": "no uid.mp3"}, "type": "file"},
            {"uid": "e", "name": {"ok": True, "value": "Song (2).mp3"}, "type": "file", "trashTime": "2026-12-14T10:00:00.000Z"},
            {"uid": "f", "name": {"ok": True, "value": "Kept.mp3"}, "type": "file", "trashTime": None},
            "not an object",
        ])
        nodes = proton.parse_list(text)
        self.assertEqual([(n.uid, n.name, n.folder, n.size, n.rev, n.sha1) for n in nodes],
                         [("a", "Song.mp3", False, 123, "r1", "abc"), ("b", "Folder", True, 0, "", ""), ("f", "Kept.mp3", False, 0, "", "")])
        self.assertEqual(proton.parse_list("no list at all"), [])

    def test_signed_out_is_told_apart(self):
        self.assertTrue(proton.Session.failure(b"warning\nYou need to login first\n", 1).signed_out)
        other = proton.Session.failure(b"Node not found\n", 1)
        self.assertFalse(other.signed_out)
        self.assertEqual(str(other), "Node not found")
        self.assertEqual(str(proton.Session.failure(b"", 3)), "The Proton Drive tool stopped (3).")

    def test_audio_names(self):
        self.assertTrue(proton.is_audio("x.FLAC"))
        self.assertFalse(proton.is_audio("cover.jpg"))
        self.assertFalse(proton.is_audio("noextension"))


@unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg to make test files")
class TagFormatsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.dir)

    def test_missing_details_are_written_into_each_kind_of_file(self):
        codecs = {"mp3": ["-c:a", "libmp3lame"], "flac": ["-c:a", "flac"], "m4a": ["-c:a", "aac"], "ogg": ["-c:a", "libvorbis"],
                  "opus": ["-c:a", "libopus"], "wav": ["-c:a", "pcm_s16le"], "aiff": ["-c:a", "pcm_s16be"]}
        cover = (b"\xff\xd8\xff\xe0" + bytes(64), "image/jpeg")
        for ext, codec in codecs.items():
            with self.subTest(ext=ext):
                f = os.path.join(self.dir, f"song.{ext}")
                r = subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo", "-t", "2",
                                    *codec, "-map_metadata", "-1", f], capture_output=True)
                if r.returncode != 0:
                    self.skipTest(f"ffmpeg can't make {ext} here")
                before = tags.read(f)
                self.assertIsNone(before["title"])
                self.assertGreaterEqual(before["duration"], 1)
                self.assertIsNone(tags.write(f, {"title": "Tides", "artist": "Lumen Trio", "album": "Blue", "track": 3, "cover": cover}))
                after = tags.read(f)
                self.assertEqual((after["title"], after["artist"], after["album"], after["track"]), ("Tides", "Lumen Trio", "Blue", 3))
                if ext in ("mp3", "flac", "m4a", "wav", "aiff"):
                    self.assertEqual(after["cover"], cover)
                self.assertGreaterEqual(after["duration"], 1, "the audio is still readable")

    def test_a_file_that_isnt_audio_is_left_alone(self):
        f = os.path.join(self.dir, "notes.mp3")
        with open(f, "wb") as fh:
            fh.write(b"just text, not audio")
        self.assertRaises(tags.Unwritable, tags.write, f, {"title": "X"})
        self.assertIsNone(tags.read(f)["title"])
        for head, why in ((b"\x1a\x45\xdf\xa3" + bytes(60), "WebM"), (b"<!doctype html>" + bytes(60), "web page")):
            with open(f, "wb") as fh:
                fh.write(head)
            with self.assertRaisesRegex(tags.Unwritable, why):
                tags.write(f, {"title": "X"})
            with open(f, "rb") as fh:
                self.assertEqual(fh.read(), head, "left as it was")


class CacheTest(unittest.TestCase):
    def test_least_recently_played_go_first_but_not_one_playing_now(self):
        root = tempfile.mkdtemp()
        try:
            now = time.time()
            files = {}
            for owner, name, age in (("tim", "old.mp3", 7200), ("anna", "older.mp3", 9000), ("tim", "now.mp3", 10), ("tim", "mid.mp3", 3600)):
                os.makedirs(os.path.join(root, owner), exist_ok=True)
                f = files[name] = os.path.join(root, owner, name)
                with open(f, "wb") as fh:
                    fh.write(bytes(100))
                os.utime(f, (now - age, now - age))
            os.makedirs(os.path.join(root, "tim", ".dl-x"))
            with open(os.path.join(root, "tim", ".dl-x", "part.mp3"), "wb") as fh:
                fh.write(bytes(1000))  # a download in progress isn't counted or removed
            Cache(root, 150).trim()
            self.assertEqual({n for n, f in files.items() if os.path.exists(f)}, {"now.mp3"},
                             "oldest first until under the limit; the one played in the last 10 minutes stays")
            self.assertTrue(os.path.exists(os.path.join(root, "tim", ".dl-x", "part.mp3")))
        finally:
            shutil.rmtree(root)


class StoreMoreTest(unittest.TestCase):
    def test_settings_devices_and_deleting_a_user(self):
        d = tempfile.mkdtemp()
        try:
            s = Store(d)
            s.add_user("tim", "long enough", admin=True)
            s.add_user("anna", "another one")
            self.assertEqual(s.settings("anna"), {"folders": [], "writeTags": True})
            s.set_settings("anna", folders=["/my-files/Music"], writeTags=False)
            again = Store(d)
            self.assertEqual(again.settings("anna"), {"folders": ["/my-files/Music"], "writeTags": False})
            again.close()
            phone, pc = s.new_token("anna", "Phone"), s.new_token("anna", "PC")
            self.assertEqual({x["device"] for x in s.devices("anna")}, {"Phone", "PC"})
            s.drop_device("anna", next(x["id"] for x in s.devices("anna") if x["device"] == "Phone"))
            self.assertIsNone(s.token_user(phone))
            self.assertEqual(s.token_user(pc), "anna")
            self.assertIsNone(s.token_user("made up"))
            s.set_listens("anna", ["tim"])
            s.set_listens("tim", ["anna"])
            s.delete_user("anna")
            self.assertEqual((s.owners_for("tim"), s.token_user(pc)), ([], None), "their shares and sign-ins go with them")
            s.close()
        finally:
            shutil.rmtree(d)


@unittest.skipUnless(shutil.which("gpg") and shutil.which("pass"), "needs gpg and pass")
class OwnStoreTest(unittest.TestCase):
    def test_each_user_gets_a_password_store_the_tool_can_use_without_asking(self):
        d = tempfile.mkdtemp()
        try:
            stores = []
            for name in ("tim", "anna"):
                s = proton.Session(FAKE, os.path.join(d, name))
                s._start()
                env = s._env()
                self.assertEqual(env["PROTON_DRIVE_CREDENTIALS_STORE"], "pass")
                self.assertTrue(os.path.exists(os.path.join(d, name, "pass", ".gpg-id")))
                # What the tool does with it: insert and show, without a passphrase prompt.
                subprocess.run(["pass", "insert", "-f", "-m", "ch.proton.drive/test"], input=f"session of {name}", text=True, env=env,
                               check=True, capture_output=True)
                shown = subprocess.run(["pass", "show", "ch.proton.drive/test"], env=env, check=True, capture_output=True, text=True).stdout
                self.assertEqual(shown, f"session of {name}")
                gpg_id = os.path.join(d, name, "pass", ".gpg-id")
                with open(gpg_id) as f:
                    stores.append(f.read())
                s.stop()
                s2 = proton.Session(FAKE, os.path.join(d, name))
                s2._start()  # a restart keeps the same key and store
                with open(gpg_id) as f:
                    self.assertEqual(f.read(), stores[-1])
                s2.stop()
            self.assertNotEqual(stores[0], stores[1], "each user has their own key")
        finally:
            shutil.rmtree(d)


class Base(unittest.TestCase):
    """A running server with the stand-in tool, signed in as tim with /my-files/Music read."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.drive = os.path.join(self.tmp, "drive")
        self.env = {k: os.environ.get(k) for k in ("ONDA_FAKE_DRIVE", "ONDA_FAKE_SLOW", "ONDA_FAKE_FAIL", "ONDA_FAKE_NO_LINK")}
        os.environ.update(ONDA_FAKE_DRIVE=self.drive, ONDA_FAKE_SLOW="0")
        os.environ.pop("ONDA_FAKE_FAIL", None)
        os.environ.pop("ONDA_FAKE_NO_LINK", None)
        mp3(os.path.join(self.drive, "Music/Band - Tagged.mp3"), title="Tagged Title", artist="The Band", album="Tags",
            cover=b"\xff\xd8\xff\xe0own cover")
        mp3(os.path.join(self.drive, "Music/Artist A/Album X/01 Song One.mp3"))
        with open(os.path.join(self.drive, "Music/Artist A/Album X/cover.jpg"), "wb") as f:
            f.write(b"\xff\xd8\xff\xe0folder cover")
        mp3(os.path.join(self.drive, "Music/Plain - No Cover.mp3"), frames=300)
        self.data = os.path.join(self.tmp, "data")
        self.port, self.hub = self.start(self.data)
        self.tim = self.call("POST", "/api/setup", {"name": "tim", "password": "secret pass"})[1]["token"]

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.hub.stop()
        self.hub.store.close()
        for k, v in self.env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        shutil.rmtree(self.tmp, ignore_errors=True)  # the server's threads may still be finishing a file in it

    def start(self, data, write_tags=True):
        store = Store(data)
        hub = Hub(store, FAKE, data, os.path.join(data, "cache"), 50 * 1024 ** 2, own_store=False)
        self.server = serve(store, hub, 0)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self.server.server_address[1], hub

    def sign_in_proton(self, name="tim"):
        d = os.path.join(self.data, "users", name, "proton")
        os.makedirs(d, exist_ok=True)
        open(os.path.join(d, "fake-session"), "w").close()
        self.assertEqual(self.hub.check(name), "connected")

    def read_library(self, token=None, name="tim"):
        self.sign_in_proton(name)
        self.call("POST", "/api/folders", {"folders": ["/my-files/Music"]}, token or self.tim)
        until(lambda: (lambda l: l["songs"] == 3 and l["withDetails"] == 3 and not l["scanning"] and not l["indexing"])(
            self.call("GET", "/api/me", None, token or self.tim)[1]["library"]))

    def call(self, method, path, body=None, token=None, headers=None, port=None):
        c = http.client.HTTPConnection("127.0.0.1", port or self.port, timeout=60)
        h = dict(headers or {})
        if body is not None:
            h["Content-Type"] = "application/json"
        if token:
            h["Authorization"] = "Bearer " + token
        try:
            c.request(method, path, json.dumps(body) if body is not None else None, h)
            r = c.getresponse()
            data = r.read()
        finally:
            c.close()
        return r.status, (json.loads(data) if r.getheader("Content-Type", "").startswith("application/json") and data else data), r

    def sub(self, method, user, password, headers=None, **params):
        q = urllib.parse.urlencode(dict(u=user, t=hashlib.md5((password + "s4lt").encode()).hexdigest(), s="s4lt", v="1.16.1", c="Onda",
                                        f="json", **params))
        status, body, r = self.call("GET", f"/rest/{method}?{q}", headers=headers)
        return (body["subsonic-response"] if isinstance(body, dict) else body), r

    def songs(self, user="tim", password="secret pass", **params):
        r, _ = self.sub("search3", user, password, **{"query": '""', "songCount": 500, **params})
        return {s["title"]: s for s in r["searchResult3"]["song"]}

    def file(self, rel):
        with open(os.path.join(self.drive, "Music", rel), "rb") as f:
            return f.read()


class AccountTest(Base):
    def test_changing_your_password(self):
        self.assertEqual(self.call("POST", "/api/me", {"old": "wrong one!", "password": "new secret"}, self.tim)[0], 400)
        status, r, resp = self.call("POST", "/api/me", {"old": "secret pass", "password": "new secret"}, self.tim)
        self.assertEqual(status, 200)
        self.assertEqual(self.call("GET", "/api/me", None, self.tim)[0], 401, "the old sign-in is gone")
        self.assertEqual(self.call("GET", "/api/me", None, r["token"])[1]["name"], "tim", "this browser got a new one")
        self.assertEqual(self.sub("ping", "tim", "new secret")[0]["status"], "ok")
        self.assertEqual(self.sub("ping", "tim", "secret pass")[0]["error"]["code"], 40, "apps with the old password must sign in again")
        self.assertEqual(self.call("POST", "/api/me", {"old": "new secret", "password": "short"}, r["token"])[0], 400)

    def test_devices_and_signing_out(self):
        phone = self.call("POST", "/api/login", {"name": "tim", "password": "secret pass", "device": "Phone"})[1]["token"]
        devices = self.call("GET", "/api/me", None, self.tim)[1]["devices"]
        self.assertEqual(sorted(d["device"] for d in devices), ["Browser", "Phone"])
        self.call("DELETE", "/api/devices/" + next(d["id"] for d in devices if d["device"] == "Phone"), {}, self.tim)
        self.assertEqual(self.call("GET", "/api/me", None, phone)[0], 401)
        status, _, resp = self.call("POST", "/api/logout", {}, None, {"Cookie": "onda=" + self.tim})
        self.assertIn("Max-Age=0", resp.getheader("Set-Cookie"))
        self.assertEqual(self.call("GET", "/api/me", None, None, {"Cookie": "onda=" + self.tim})[0], 401)

    def test_the_cookie_signs_the_page_in(self):
        status, r, resp = self.call("POST", "/api/login", {"name": "TIM", "password": "secret pass"})
        cookie = resp.getheader("Set-Cookie")
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=Strict", cookie)
        self.assertEqual(self.call("GET", "/api/me", None, None, {"Cookie": cookie.split(";")[0]})[1]["name"], "tim")

    def test_guessing_the_page_password_gets_slowed(self):
        self.call("POST", "/api/users", {"name": "anna", "password": "anna pass 1"}, self.tim)
        for i in range(5):
            self.assertEqual(self.call("POST", "/api/login", {"name": "tim", "password": f"guess {i}"})[0], 401)
        self.assertEqual(self.call("POST", "/api/login", {"name": "tim", "password": "secret pass"})[0], 429)
        self.assertEqual(self.call("POST", "/api/login", {"name": "anna", "password": "anna pass 1"})[0], 200)

    def test_admins_manage_users(self):
        self.assertEqual(self.call("POST", "/api/users", {"name": "Anna Bell", "password": "anna pass 1"}, self.tim)[0], 400)
        self.call("POST", "/api/users", {"name": "anna", "password": "anna pass 1"}, self.tim)
        anna = self.call("POST", "/api/login", {"name": "anna", "password": "anna pass 1"})[1]["token"]
        self.assertEqual(self.call("GET", "/api/users", None, anna)[0], 403)
        self.assertEqual(self.call("POST", "/api/users/tim", {"admin": False}, self.tim)[0], 400, "the last admin stays")
        self.call("POST", "/api/users/anna", {"password": "reset pass 1"}, self.tim)
        self.assertEqual(self.call("GET", "/api/me", None, anna)[0], 401, "a reset signs them out")
        anna = self.call("POST", "/api/login", {"name": "anna", "password": "reset pass 1"})[1]["token"]
        self.call("POST", "/api/users/anna", {"admin": True}, self.tim)
        self.assertEqual(self.call("GET", "/api/users", None, anna)[0], 200)
        self.assertEqual(self.call("DELETE", "/api/users/anna", {}, anna)[0], 400, "nobody deletes themselves")
        self.assertEqual(self.call("POST", "/api/users/ghost", {"admin": True}, self.tim)[0], 404)
        self.sign_in_proton("anna")
        self.assertTrue(os.path.isdir(os.path.join(self.data, "users", "anna")))
        self.assertEqual(self.call("DELETE", "/api/users/anna", {}, self.tim)[0], 200)
        self.assertFalse(os.path.exists(os.path.join(self.data, "users", "anna")), "their sign-in and files on the server go")
        self.assertEqual(self.call("POST", "/api/login", {"name": "anna", "password": "reset pass 1"})[0], 401)

    def test_folders_stay_inside_my_files(self):
        self.sign_in_proton()
        for folders in (["/etc"], ["/my-files/../etc"], ["/my-filesX"]):
            self.assertEqual(self.call("POST", "/api/folders", {"folders": folders}, self.tim)[0], 400, folders)
        self.assertEqual(self.call("GET", "/api/proton/folders?path=/etc", None, self.tim)[0], 400)
        self.assertEqual(self.call("POST", "/api/folders", {"folders": ["/my-files/Music/", "/my-files/Music"]}, self.tim)[1]["folders"],
                         ["/my-files/Music"])

    def test_the_page_and_unknown_paths(self):
        status, page, resp = self.call("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn(b"<title>Onda Server</title>", page)
        self.assertIn("frame-ancestors 'none'", resp.getheader("Content-Security-Policy"))
        self.assertEqual(self.call("GET", "/app.js")[2].getheader("Content-Type"), "text/javascript; charset=utf-8")
        self.assertEqual(self.call("GET", "/icon.png")[1][:4], b"\x89PNG")
        self.assertEqual(self.call("GET", "/secret.key")[0], 404)
        self.assertEqual(self.call("GET", "/api/nope", None, self.tim)[0], 404)
        self.assertEqual(self.call("POST", "/api/me", None, self.tim, {"Content-Type": "application/x-www-form-urlencoded"})[0], 400)


class SubsonicTest(Base):
    def test_methods_apps_use(self):
        self.read_library()
        self.call("POST", "/api/users", {"name": "anna", "password": "anna pass 1", "listensTo": ["tim"]}, self.tim)
        folders = self.sub("getMusicFolders", "anna", "anna pass 1")[0]["musicFolders"]["musicFolder"]
        self.assertEqual(folders, [{"id": 1, "name": "anna's Proton Drive"}, {"id": 2, "name": "tim's Proton Drive"}])
        self.assertEqual(len(self.songs("anna", "anna pass 1", musicFolderId=2)), 3)
        self.assertEqual(self.songs("anna", "anna pass 1", musicFolderId=1), {})
        song = self.songs()["Tagged Title"]
        got = self.sub("getSong", "tim", "secret pass", id=song["id"])[0]["song"]
        self.assertEqual((got["artist"], got["album"], got["suffix"], got["contentType"], got["coverArt"].split("-")[0]),
                         ("The Band", "Tags", "mp3", "audio/mpeg", song["id"]))
        self.assertEqual(got["ondaDriveId"], self.hub.library("tim").get(song["id"])["uid"], "apps can tell it's the same Drive file")
        self.assertGreater(got["duration"], 0)
        self.assertEqual(len(self.sub("getRandomSongs", "tim", "secret pass", size=2)[0]["randomSongs"]["song"]), 2)
        self.assertEqual(self.sub("getPlaylists", "tim", "secret pass")[0]["playlists"], {"playlist": []})
        self.assertEqual(self.sub("getPlaylist", "tim", "secret pass", id="x")[0]["error"]["code"], 70)
        self.assertEqual(self.sub("scrobble", "tim", "secret pass", id=song["id"])[0]["status"], "ok")
        self.assertEqual(self.sub("getLicense", "tim", "secret pass")[0]["license"], {"valid": True})
        self.assertIn("isn't supported", self.sub("getArtists", "tim", "secret pass")[0]["error"]["message"])
        # Search words match title, artist or album; pages follow the offset.
        self.assertEqual(set(self.songs(query="band tags")), {"Tagged Title"})
        page = self.sub("search3", "tim", "secret pass", query="", songCount=2, songOffset=2)[0]["searchResult3"]["song"]
        self.assertEqual(len(page), 1)

    def test_covers(self):
        self.read_library()
        songs = self.songs()
        self.assertNotIn("coverArt", songs["No Cover"])
        self.assertEqual(self.sub("getCoverArt", "tim", "secret pass", id=songs["No Cover"]["id"])[1].status, 404)
        self.assertEqual(self.sub("getCoverArt", "tim", "secret pass", id=songs["Song One"]["coverArt"])[0], b"\xff\xd8\xff\xe0folder cover",
                         "a song without a cover gets its folder's picture")

    def test_byte_ranges_and_head(self):
        self.read_library()
        song = self.songs()["No Cover"]
        whole = self.file("Plain - No Cover.mp3")
        body, r = self.sub("stream", "tim", "secret pass", {"Range": "bytes=-100"}, id=song["id"])
        self.assertEqual((r.status, body, r.getheader("Content-Range")), (206, whole[-100:], f"bytes {len(whole) - 100}-{len(whole) - 1}/{len(whole)}"))
        body, r = self.sub("stream", "tim", "secret pass", {"Range": f"bytes={len(whole) + 10}-"}, id=song["id"])
        self.assertEqual(r.status, 416)
        body, r = self.sub("stream", "tim", "secret pass", {"Range": "bytes=10-"}, id=song["id"])
        self.assertEqual(body, whole[10:])
        q = "u=tim&p=enc:" + "secret pass".encode().hex() + "&f=json&id=" + song["id"]
        status, body, r = self.call("HEAD", "/rest/stream?" + q)
        self.assertEqual((status, body, r.getheader("Content-Length"), r.getheader("Accept-Ranges")), (200, b"", str(len(whole)), "bytes"))

    def test_a_download_that_fails_ends_the_stream_and_the_next_try_works(self):
        self.read_library()
        song = self.songs()["No Cover"]
        shutil.rmtree(os.path.join(self.data, "cache", "tim"))
        os.makedirs(os.path.join(self.data, "cache", "tim"))
        os.environ["ONDA_FAKE_FAIL"] = "No Cover"
        with self.assertRaises(http.client.IncompleteRead):
            self.sub("stream", "tim", "secret pass", id=song["id"])
        os.environ.pop("ONDA_FAKE_FAIL")
        body, r = self.sub("stream", "tim", "secret pass", id=song["id"])
        self.assertEqual(body, self.file("Plain - No Cover.mp3"))


class LibraryTest(Base):
    def test_without_writing_tags_nothing_is_uploaded(self):
        self.call("POST", "/api/me", {"writeTags": False}, self.tim)
        self.read_library()
        log = os.path.join(self.tmp, "uploads.log")
        uploads = []
        if os.path.exists(log):
            with open(log) as f:
                uploads = f.read().splitlines()
        self.assertEqual(uploads, ["/my-files/Onda/onda-library.json"], "only the index file goes to Drive")
        self.assertFalse(self._has_id3(), "the song file is untouched")
        one = self.songs()["Song One"]
        self.assertEqual((one["artist"], one["album"], one["track"]), ("Artist A", "Album X", 1), "names still give the details")

    def _has_id3(self):
        with open(os.path.join(self.drive, "Music/Artist A/Album X/01 Song One.mp3"), "rb") as f:
            return f.read(3) == b"ID3"

    def test_removed_songs_go_and_changed_ones_are_read_again(self):
        self.read_library()
        before = self.songs()
        lib = self.hub.library("tim")
        gone = lib.get(before["No Cover"]["id"])
        self.sub("download", "tim", "secret pass", id=gone["id"])  # cached now
        self.assertTrue(lib.cached(gone))
        os.unlink(os.path.join(self.drive, "Music/Plain - No Cover.mp3"))
        mp3(os.path.join(self.drive, "Music/Band - Tagged.mp3"), title="New Title", artist="The Band", album="Tags")
        self.call("POST", "/api/scan", {}, self.tim)
        until(lambda: (lambda l: l["songs"] == 2 and l["withDetails"] == 2 and not l["scanning"] and not l["indexing"])(
            self.call("GET", "/api/me", None, self.tim)[1]["library"]))
        after = self.songs()
        self.assertEqual(set(after), {"New Title", "Song One"})
        self.assertEqual(after["New Title"]["id"], before["Tagged Title"]["id"], "same file in Drive, same song")
        self.assertFalse(os.path.exists(lib._cached_name(gone)), "a removed song's cached file goes too")

    def test_a_scan_asked_for_during_a_pass_runs_after_it(self):
        os.environ["ONDA_FAKE_SLOW"] = "0.01"
        self.sign_in_proton()
        self.call("POST", "/api/folders", {"folders": ["/my-files/Music"]}, self.tim)
        until(lambda: self.call("GET", "/api/me", None, self.tim)[1]["library"]["indexing"])
        mp3(os.path.join(self.drive, "Music/Late - Arrival.mp3"))
        self.call("POST", "/api/scan", {}, self.tim)
        until(lambda: (lambda l: l["songs"] == 4 and l["withDetails"] == 4 and not l["scanning"] and not l["indexing"])(
            self.call("GET", "/api/me", None, self.tim)[1]["library"]), 60)
        self.assertIn("Arrival", self.songs())

    def test_a_broken_file_doesnt_stop_the_others(self):
        with open(os.path.join(self.drive, "Music/Broken - File.mp3"), "wb") as f:
            f.write(b"not really an mp3" * 100)
        self.sign_in_proton()
        self.call("POST", "/api/folders", {"folders": ["/my-files/Music"]}, self.tim)
        until(lambda: (lambda l: l["songs"] == 4 and l["withDetails"] == 4 and not l["scanning"] and not l["indexing"])(
            self.call("GET", "/api/me", None, self.tim)[1]["library"]))
        songs = self.songs()
        self.assertEqual((songs["File"]["artist"], songs["Tagged Title"]["album"]), ("Broken", "Tags"), "listed by name; the rest read")
        with open(os.path.join(self.drive, "Music/Broken - File.mp3"), "rb") as f:
            self.assertEqual(f.read(), b"not really an mp3" * 100, "and left as it was")

    def test_the_drive_index_holds_every_detail_but_no_pictures(self):
        self.read_library()
        with open(os.path.join(self.drive, "Onda/onda-library.json")) as f:
            index = json.load(f)
        tagged = next(s for s in index["songs"] if s["title"] == "Tagged Title")
        self.assertEqual((tagged["artist"], tagged["album"], tagged["cover"]), ("The Band", "Tags", True))
        self.assertTrue(all(isinstance(v, (str, int, bool, type(None))) or (k == "gain" and all(isinstance(x, (int, float)) for x in v))
                            for s in index["songs"] for k, v in s.items()))


class BackgroundTest(Base):
    def test_each_minute_checks_proton_and_reads_a_new_list(self):
        self.call("POST", "/api/users", {"name": "anna", "password": "anna pass 1"}, self.tim)
        self.sign_in_proton()
        self.hub.store.set_settings("tim", folders=["/my-files/Music"])
        self.hub._status.clear()
        self.hub.tick()
        self.assertEqual((self.hub.status("tim")["proton"], self.hub.status("anna")["proton"]), ("connected", "signedOut"))
        until(lambda: (lambda l: l["songs"] == 3 and l["withDetails"] == 3 and not l["indexing"])(self.hub.library("tim").stats()))
        scanned = self.hub.library("tim").scanned
        self.hub.tick()  # nothing due: no new scan
        time.sleep(0.3)
        self.assertEqual(self.hub.library("tim").scanned, scanned)

    def test_the_drive_index_waits_half_an_hour_between_uploads(self):
        self.read_library()
        log = os.path.join(self.tmp, "uploads.log")

        def index_uploads():
            with open(log) as f:
                return sum(1 for line in f if line.strip().endswith("onda-library.json"))

        first = index_uploads()
        lib = self.hub.library("tim")
        lib._dirty_drive = True
        lib.send_index()
        self.assertEqual(index_uploads(), first, "a change within 30 minutes waits")
        lib.send_index(force=True)
        self.assertEqual(index_uploads(), first + 1)
        lib.send_index(force=True)
        self.assertEqual(index_uploads(), first + 1, "nothing new: nothing sent")


class ProtonSignInTest(Base):
    def test_no_link_from_proton_is_said_plainly(self):
        os.environ["ONDA_FAKE_NO_LINK"] = "1"
        status, r, _ = self.call("POST", "/api/proton/connect", {}, self.tim)
        self.assertEqual(status, 502)
        self.assertIn("sign-in link", r["error"])
        self.assertNotEqual(self.call("GET", "/api/me", None, self.tim)[1]["proton"]["proton"], "waiting")

    def test_cancelling_a_sign_in(self):
        self.call("POST", "/api/proton/connect", {}, self.tim)
        self.assertEqual(self.call("GET", "/api/me", None, self.tim)[1]["proton"]["proton"], "waiting")
        self.call("POST", "/api/proton/cancel", {}, self.tim)
        until(lambda: self.call("GET", "/api/me", None, self.tim)[1]["proton"]["proton"] != "waiting")
        open(os.path.join(self.tmp, "approve"), "w").close()  # too late: the cancelled tool doesn't sign in
        time.sleep(0.5)
        self.assertFalse(os.path.exists(os.path.join(self.data, "users", "tim", "proton", "fake-session")))

    def test_disconnecting(self):
        self.read_library()
        self.call("POST", "/api/proton/disconnect", {}, self.tim)
        self.assertEqual(self.call("GET", "/api/me", None, self.tim)[1]["proton"]["proton"], "signedOut")
        status, r, _ = self.call("GET", "/api/proton/folders?path=/my-files", None, self.tim)
        self.assertEqual((status, r["error"]), (502, "You need to login first"))
        # Songs already on the server still play; new ones can't come from Drive until you connect again.
        cached = next(s for s in self.songs().values())
        self.assertEqual(self.sub("download", "tim", "secret pass", id=cached["id"])[1].status, 200)


if __name__ == "__main__":
    unittest.main()


class ScanAndRenameTest(Base):
    def test_an_app_asks_for_a_scan_and_waits_for_it(self):
        self.read_library()
        mp3(os.path.join(self.drive, "Music/Late - Arrival.mp3"))
        r = self.sub("startScan", "tim", "secret pass")[0]["scanStatus"]
        self.assertTrue(r["scanning"], "asked for, so it counts as scanning at once (no gap before the scan starts)")
        until(lambda: not self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["scanning"])
        st = self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]
        self.assertEqual(st["count"], 4)
        self.assertIn("Arrival", self.songs(), "listed by name right after the scan")
        self.assertIsNone(st["ondaProblem"])

    def test_renaming_a_drive_file_keeps_the_song(self):
        self.read_library()
        song = self.songs()["Song One"]
        r = self.sub("ondaRename", "tim", "secret pass", id=song["id"], name="Artist A - Song One.mp3")[0]
        self.assertEqual(r["status"], "ok", r)
        self.assertEqual((r["song"]["id"], r["song"]["path"]), (song["id"], "Artist A/Album X/Artist A - Song One.mp3"))
        self.assertTrue(os.path.exists(os.path.join(self.drive, "Music/Artist A/Album X/Artist A - Song One.mp3")))
        # Drive keeps the file's id, so the next scan finds the same song (its details and cover stay).
        self.call("POST", "/api/scan", {}, self.tim)
        until(lambda: not self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["scanning"])
        again = self.songs()["Song One"]
        self.assertEqual((again["id"], again["path"], again["album"]), (song["id"], "Artist A/Album X/Artist A - Song One.mp3", "Album X"))

    def test_a_name_differing_only_in_case_goes_through_a_temporary_one(self):
        self.read_library()
        song = self.songs()["No Cover"]
        r = self.sub("ondaRename", "tim", "secret pass", id=song["id"], name="plain - No Cover.mp3")[0]
        self.assertEqual(r["status"], "ok", r)
        self.assertEqual(sorted(os.listdir(os.path.join(self.drive, "Music")))[-1], "plain - No Cover.mp3")
        with open(os.path.join(self.tmp, "renames.log")) as f:
            steps = f.read().splitlines()
        self.assertEqual(len(steps), 2)
        self.assertIn(".onda-", steps[0])

    def test_only_your_own_songs_and_proper_names(self):
        self.read_library()
        self.call("POST", "/api/users", {"name": "anna", "password": "anna pass 1", "listensTo": ["tim"]}, self.tim)
        song = self.songs()["Song One"]
        self.assertEqual(self.sub("ondaRename", "anna", "anna pass 1", id=song["id"], name="x.mp3")[0]["error"]["code"], 50,
                         "a library shared with you is read-only")
        for bad in ("", "../x.mp3", "a/b.mp3", "-x.mp3", ".hidden.mp3", "Song One.flac", "Song One", "x" * 300 + ".mp3"):
            with self.subTest(name=bad):
                self.assertEqual(self.sub("ondaRename", "tim", "secret pass", id=song["id"], name=bad)[0]["status"], "failed")
        self.assertTrue(os.path.exists(os.path.join(self.drive, "Music/Artist A/Album X/01 Song One.mp3")), "nothing was renamed")


class WriteTagsTest(Base):
    def test_details_you_edited_go_into_the_drive_file(self):
        self.call("POST", "/api/me", {"writeTags": False}, self.tim)  # even with "write missing details" off: you asked for these
        self.read_library()
        song = self.songs()["Tagged Title"]
        r = self.sub("ondaWriteTags", "tim", "secret pass", id=song["id"], title="Tagged (Remastered)", artist="The Band", album="")[0]
        self.assertEqual(r["status"], "ok", r)
        until(lambda: self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaWriting"] == 0
              and not self.call("GET", "/api/me", None, self.tim)[1]["library"]["indexing"], 60)
        f = tags.read(os.path.join(self.drive, "Music/Band - Tagged.mp3"))
        self.assertEqual((f["title"], f["artist"], f["album"]), ("Tagged (Remastered)", "The Band", "Tags"), "an empty album isn't written")
        self.assertEqual(f["cover"][0], b"\xff\xd8\xff\xe0own cover", "the file's own cover stays")
        again = self.songs()["Tagged (Remastered)"]
        self.assertEqual(again["id"], song["id"], "a new revision of the same file: the same song")
        with open(os.path.join(self.tmp, "uploads.log")) as fh:
            self.assertIn("/my-files/Music/Band - Tagged.mp3", fh.read().splitlines())

    def test_only_your_own_songs_and_real_details(self):
        self.read_library()
        self.call("POST", "/api/users", {"name": "anna", "password": "anna pass 1", "listensTo": ["tim"]}, self.tim)
        song = self.songs()["Song One"]
        self.assertEqual(self.sub("ondaWriteTags", "anna", "anna pass 1", id=song["id"], title="X")[0]["error"]["code"], 50)
        self.assertEqual(self.sub("ondaWriteTags", "tim", "secret pass", id=song["id"])[0]["status"], "failed", "nothing to write")
        self.assertEqual(self.sub("ondaWriteTags", "tim", "secret pass", id=song["id"], title="x" * 600)[0]["status"], "failed")
        self.assertEqual(self.hub.library("tim").stats()["writing"], 0)


class WriteQueueTest(Base):
    def counting(self, lib, method):
        calls = []
        real = getattr(lib, method)
        setattr(lib, method, lambda *a, **k: (calls.append(1), real(*a, **k))[1])
        return calls

    def test_many_writes_dont_list_the_drive_again_and_join_a_running_pass(self):
        self.read_library()
        lib = self.hub.library("tim")
        scans, passes = self.counting(lib, "scan"), self.counting(lib, "index")
        songs = self.songs()
        with lib._renames:  # holds the first write midway, so the others are asked for while its pass runs
            self.assertEqual(self.sub("ondaWriteTags", "tim", "secret pass", id=songs["Song One"]["id"], title="One (Live)")[0]["status"], "ok")
            until(lambda: lib.indexing)
            for title, new in (("Tagged Title", "Tagged (Edit)"), ("No Cover", "No Cover (Demo)")):
                r = self.sub("ondaWriteTags", "tim", "secret pass", id=songs[title]["id"], title=new)[0]
                self.assertEqual(r["scanStatus"]["ondaWriting"], 3 if new.endswith("(Demo)") else 2)
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        self.assertEqual(scans, [], "writing never lists your Drive again")
        self.assertEqual(len(passes), 1, "the running pass took the later ones on")
        self.assertEqual({"One (Live)", "Tagged (Edit)", "No Cover (Demo)"} - set(self.songs()), set())
        self.assertEqual(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaWriteFailed"], 0)

    def test_songs_say_when_the_server_first_had_them(self):
        """0.1.18: Subsonic's "created" (the apps' Date added) is when the server first found the file, and it stays."""
        import calendar
        before = int(time.time()) - 1
        self.read_library()
        created = self.songs()["Song One"]["created"]
        when = calendar.timegm(time.strptime(created, "%Y-%m-%dT%H:%M:%SZ"))
        self.assertTrue(before <= when <= time.time() + 1, created)
        self.read_library()  # a later look keeps the first date
        self.assertEqual(self.songs()["Song One"]["created"], created)

    def test_the_status_names_the_songs_still_to_write(self):
        """0.1.17 (backlog 27): the apps tick each song off as it's written, not only the count."""
        self.read_library()
        lib = self.hub.library("tim")
        songs = self.songs()
        one, two = songs["Song One"]["id"], songs["Tagged Title"]["id"]
        with lib._renames:  # holds the writing pass, so both are still queued when asked
            self.sub("ondaWriteTags", "tim", "secret pass", id=one, title="One (Live)")
            until(lambda: lib.indexing)
            self.sub("ondaWriteTags", "tim", "secret pass", id=two, title="Tagged (Edit)")
            st = self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]
            self.assertEqual(set(st["ondaWritingIds"]), {one, two})
            self.assertEqual(st["ondaRenamingIds"], [])
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        self.assertEqual(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaWritingIds"], [])

    def test_a_file_that_cant_be_written_is_counted_and_not_tried_forever(self):
        self.read_library()
        lib = self.hub.library("tim")
        s = lib.get(self.songs()["No Cover"]["id"])
        os.unlink(lib._cached_name(s))
        os.environ["ONDA_FAKE_FAIL"] = "No Cover"  # its download breaks
        self.sub("ondaWriteTags", "tim", "secret pass", id=s["id"], title="No Cover (Demo)")
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        st = self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]
        self.assertEqual((st["ondaWriteFailed"], st["ondaWriting"]), (1, 0))
        self.assertIn("No Cover", self.songs())
        os.environ.pop("ONDA_FAKE_FAIL")
        self.sub("ondaWriteTags", "tim", "secret pass", id=s["id"], title="No Cover (Demo)")  # asked again: a new round
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        self.assertEqual(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaWriteFailed"], 0)
        self.assertIn("No Cover (Demo)", self.songs())

    def test_every_way_a_write_goes_wrong_is_counted_with_its_reason(self):
        """User (23 Dec): "Writing your edits: 1 not done: FREAKY", and nothing said why (0.1.19)."""
        from unittest import mock
        from onda_server import library as module
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Song One"]["id"]

        def write():
            self.sub("ondaWriteTags", "tim", "secret pass", id=sid, title="One (Live)")
            until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
            return lib.stats()["writeFailed"], self.hub.problems.items[-1]["what"] if self.hub.problems.items else ""

        with mock.patch.object(module.tags, "write", side_effect=tags.Unwritable("it's a WebM or Matroska file inside")):
            failed, why = write()
            self.assertEqual(failed, 1)
            self.assertRegex(why, "Couldn't write your details into .*WebM")
        with mock.patch.object(module.tags, "write", side_effect=KeyError("TXXX")):
            failed, why = write()
            self.assertEqual(failed, 1)
            self.assertIn("KeyError", why)
        with mock.patch.object(module.tags, "write"), mock.patch.object(module, "LIST_WAITS", (0, 0)):  # the upload changes nothing
            failed, why = write()
            self.assertEqual(failed, 1)
            self.assertIn("still lists the old version", why)
        self.assertIn("Song One", self.songs())
        self.assertEqual(write()[0], 0)
        self.assertIn("One (Live)", self.songs())

    def test_writes_left_over_are_done_by_the_next_round(self):
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Song One"]["id"]
        lib.songs[sid]["want"] = {"title": "One (Live)"}  # as left by a restart
        lib.save()
        self.hub.tick()
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        self.assertIn("One (Live)", self.songs())

    def test_a_rename_and_a_write_of_one_file_leave_one_file(self):
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Tagged Title"]["id"]
        self.sub("ondaWriteTags", "tim", "secret pass", id=sid, title="Tagged (Edit)")
        self.sub("ondaRename", "tim", "secret pass", id=sid, name="Band - Tagged (Edit).mp3", queue="1")
        until(lambda: lib.stats()["writing"] == 0 and lib.stats()["renaming"] == 0 and not lib.indexing, 60)
        names = os.listdir(os.path.join(self.drive, "Music"))
        self.assertIn("Band - Tagged (Edit).mp3", names)
        self.assertNotIn("Band - Tagged.mp3", names)
        self.assertEqual(tags.read(os.path.join(self.drive, "Music/Band - Tagged (Edit).mp3"))["title"], "Tagged (Edit)")


class AlbumArtistTest(unittest.TestCase):
    def test_the_album_artist_follows_a_renamed_artist_but_not_a_different_one(self):
        d = tempfile.mkdtemp()
        try:
            for name, album_artist, expected in (("same.mp3", "Takayan", "takayan"), ("various.mp3", "Various Artists", "Various Artists")):
                f = os.path.join(d, name)
                mp3(f, title="X", artist="Takayan", album="EP")
                from mutagen.easyid3 import EasyID3
                e = EasyID3(f)
                e["albumartist"] = album_artist
                e.save()
                tags.write(f, {"artist": "takayan"})
                self.assertEqual((tags.read(f)["artist"], tags.read(f)["albumArtist"]), ("takayan", expected))
        finally:
            shutil.rmtree(d)


class RenameQueueTest(Base):
    def test_renames_are_queued_and_done_in_the_background(self):
        self.read_library()
        songs = self.songs()
        asks = [(songs["Song One"]["id"], "Artist A - Song One.mp3"), (songs["Tagged Title"]["id"], "band - Tagged.mp3"),
                (songs["No Cover"]["id"], "Band - Tagged.mp3")]  # the last name is taken by the file before it (any case)
        for sid, name in asks:
            r = self.sub("ondaRename", "tim", "secret pass", id=sid, name=name, queue="1")[0]
            self.assertEqual(r["status"], "ok", r)
        until(lambda: self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaRenaming"] == 0)
        st = self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]
        self.assertEqual(st["ondaRenameFailed"], 1)
        self.assertEqual(st["ondaRenamingIds"], [])  # 0.1.17: none left by name either
        names = sorted(os.listdir(os.path.join(self.drive, "Music")))
        self.assertIn("band - Tagged.mp3", names)
        self.assertIn("Plain - No Cover.mp3", names, "a taken name leaves the file as it was")
        self.assertTrue(os.path.exists(os.path.join(self.drive, "Music/Artist A/Album X/Artist A - Song One.mp3")))
        self.assertEqual(self.songs()["Song One"]["path"], "Artist A/Album X/Artist A - Song One.mp3")
        # A bad name is refused at once, not queued.
        self.assertEqual(self.sub("ondaRename", "tim", "secret pass", id=songs["Song One"]["id"], name="x.flac", queue="1")[0]["status"], "failed")

    def test_a_scan_in_between_doesnt_undo_or_fail_a_queued_rename(self):
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Song One"]["id"]
        with lib._renames:  # the queue waits for a scan, which then puts copies of every song in the index
            lib.queue_rename(sid, "Artist A - Song One.mp3")
            time.sleep(0.3)
            with lib._lock:
                lib.songs = {k: dict(v) for k, v in lib.songs.items()}
        until(lambda: lib.stats()["renaming"] == 0)
        self.assertEqual(lib.stats()["renameFailed"], 0)
        self.assertTrue(lib.songs[sid]["path"].endswith("/Artist A - Song One.mp3"))
        self.assertTrue(os.path.exists(os.path.join(self.drive, "Music/Artist A/Album X/Artist A - Song One.mp3")))

    def test_renames_left_over_carry_on_with_the_next_round(self):
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Song One"]["id"]
        lib.songs[sid]["renameTo"] = "Artist A - Song One.mp3"  # as left by a restart
        lib.save()
        self.hub.tick()
        until(lambda: lib.stats()["renaming"] == 0)
        self.assertTrue(os.path.exists(os.path.join(self.drive, "Music/Artist A/Album X/Artist A - Song One.mp3")))
