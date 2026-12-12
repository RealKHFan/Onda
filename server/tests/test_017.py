"""Onda Server 0.1.7: lists sent at once, pictures written into files, lyrics from the files, even loudness measured on the server,
and songs told by their sound (AcoustID, with a stand-in fpcalc and a stand-in AcoustID)."""
import hashlib
import http.client
import http.server
import json
import os
import shutil
import stat
import subprocess
import sys
import threading
import unittest
import urllib.parse

sys.path.insert(0, os.path.dirname(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from mutagen.id3 import ID3, TXXX, USLT  # noqa: E402

from onda_server import tags  # noqa: E402
from test_more import Base  # noqa: E402
from test_server import mp3, until  # noqa: E402

# Invented words only (no real song's lyrics).
LRC = "[00:01.00]Paper boats on the kitchen floor\n[00:04.50]Counting tiles until the kettle sings\n"
EMBEDDED = "A made-up line for testing\nAnother made-up line"
JPEG = b"\xff\xd8\xff\xe0" + b"new cover" * 20


class NewIn017Test(Base):
    def setUp(self):
        super().setUp()
        self.saved_env = {k: os.environ.get(k) for k in ("ONDA_FFMPEG", "ONDA_FFPROBE", "ONDA_FPCALC", "ONDA_ACOUSTID_URL", "ONDA_ACOUSTID_PAUSE")}
        os.environ["ONDA_ACOUSTID_PAUSE"] = "0"

    def tearDown(self):
        for k, v in self.saved_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        super().tearDown()

    def post(self, method, form=None, body=None, ctype="application/x-www-form-urlencoded", user="tim", password="secret pass", conn=None):
        q = urllib.parse.urlencode(dict(u=user, t=hashlib.md5((password + "s4lt").encode()).hexdigest(), s="s4lt", v="1.16.1", c="Onda", f="json"))
        c = conn or http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
        try:
            data = body if body is not None else urllib.parse.urlencode(form or {}).encode()
            c.request("POST", f"/rest/{method}?{q}", data, {"Content-Type": ctype})
            r = c.getresponse()
            return json.loads(r.read())["subsonic-response"]
        finally:
            if conn is None:
                c.close()  # a connection of its own; one passed in is the caller's

    def done(self, key):
        until(lambda: self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"][key] == 0 and not self.hub.library("tim").indexing, 60)

    # ---------- lists at once, pictures into files ----------

    def test_writes_and_renames_go_as_one_list_and_a_picture_goes_into_the_file(self):
        self.read_library()
        songs = self.songs()
        r = self.post("ondaPutCover", body=JPEG, ctype="image/jpeg")
        self.assertEqual(r["ondaCover"], hashlib.sha256(JPEG).hexdigest())
        self.assertEqual(self.post("ondaPutCover", body=b"GIF89a not a jpeg", ctype="image/gif")["status"], "failed")
        before = songs["Tagged Title"]["coverArt"]
        items = [{"id": songs["Tagged Title"]["id"], "title": "Tagged (Edit)", "cover": r["ondaCover"], "coverFrom": "https://pictures.example/a.jpg"},
                 {"id": songs["Song One"]["id"], "title": "One (Live)", "artist": "Artist A", "album": "Album X"},
                 {"id": "not-a-song", "title": "Nope"}]
        w = self.post("ondaWriteTags", {"items": json.dumps(items)})
        self.assertEqual(w["status"], "ok")
        self.assertEqual([x["id"] for x in w["ondaRefused"]], ["not-a-song"])
        self.done("ondaWriting")
        now = self.songs()
        self.assertEqual(now["Tagged (Edit)"]["ondaCoverFrom"], "https://pictures.example/a.jpg")
        self.assertIn("One (Live)", now)
        self.assertEqual(tags.read(os.path.join(self.drive, "Music/Band - Tagged.mp3"))["cover"], (JPEG, "image/jpeg"))  # replaced, not added
        self.assertEqual(len(ID3(os.path.join(self.drive, "Music/Band - Tagged.mp3")).getall("APIC")), 1)
        # A new picture in the file is a new cover link, so the apps don't keep showing the old one from their caches.
        after = now["Tagged (Edit)"]["coverArt"]
        self.assertNotEqual(after, before)
        self.assertEqual(after.split("-")[0], songs["Tagged Title"]["id"])
        for name in (after, before, after.split("-")[0]):  # with the new name, an old one, or the song's id alone
            self.assertEqual(self.sub("getCoverArt", "tim", "secret pass", id=name)[0], JPEG)
        rn = self.post("ondaRename", {"items": json.dumps([{"id": now["One (Live)"]["id"], "name": "Artist A - One (Live).mp3"},
                                                           {"id": now["No Cover"]["id"], "name": "bad/name.mp3"}])})
        self.assertEqual(len(rn["ondaRefused"]), 1)
        self.done("ondaRenaming")
        self.assertTrue(os.path.exists(os.path.join(self.drive, "Music/Artist A/Album X/Artist A - One (Live).mp3")))

    def test_a_write_with_a_picture_never_sent_is_refused(self):
        self.read_library()
        sid = self.songs()["Song One"]["id"]
        w = self.post("ondaWriteTags", {"items": json.dumps([{"id": sid, "cover": "ab" * 32}])})
        self.assertIn("picture", w["ondaRefused"][0]["message"])

    def test_a_picture_too_big_is_not_read_and_the_connection_ends(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
        self.addCleanup(c.close)
        q = urllib.parse.urlencode(dict(u="tim", t=hashlib.md5(b"secret passs4lt").hexdigest(), s="s4lt", v="1.16.1", c="Onda", f="json"))
        c.putrequest("POST", f"/rest/ondaPutCover?{q}")
        c.putheader("Content-Type", "image/jpeg")
        c.putheader("Content-Length", str(11 * 1024 * 1024))
        c.endheaders()
        r = c.getresponse()
        self.assertEqual(json.loads(r.read())["subsonic-response"]["status"], "failed")
        self.assertEqual(r.getheader("Connection"), "close")

    def test_a_wrong_password_still_reads_the_picture_so_the_connection_goes_on(self):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
        self.addCleanup(c.close)
        self.assertEqual(self.post("ondaPutCover", body=JPEG, ctype="image/jpeg", password="wrong", conn=c)["status"], "failed")
        self.assertEqual(self.post("ping", conn=c)["status"], "ok")  # same connection, nothing left over from the picture

    # ---------- lyrics from the files ----------

    def test_lyrics_come_from_an_lrc_file_then_from_the_file_itself(self):
        with open(os.path.join(self.drive, "Music/Plain - No Cover.lrc"), "w", encoding="utf-8") as f:
            f.write("﻿" + LRC)
        t = ID3(os.path.join(self.drive, "Music/Band - Tagged.mp3"))
        t.add(USLT(encoding=3, lang="eng", desc="", text=EMBEDDED))
        t.save()
        self.read_library()
        songs = self.songs()
        self.assertTrue(songs["No Cover"]["ondaLyrics"] and songs["Tagged Title"]["ondaLyrics"])
        self.assertNotIn("ondaLyrics", songs["Song One"])
        synced = self.sub("getLyricsBySongId", "tim", "secret pass", id=songs["No Cover"]["id"])[0]["lyricsList"]["structuredLyrics"][0]
        self.assertTrue(synced["synced"])
        self.assertEqual(synced["line"], [{"start": 1000, "value": "Paper boats on the kitchen floor"},
                                          {"start": 4500, "value": "Counting tiles until the kettle sings"}])
        plain = self.sub("getLyricsBySongId", "tim", "secret pass", id=songs["Tagged Title"]["id"])[0]["lyricsList"]["structuredLyrics"][0]
        self.assertEqual((plain["synced"], [x["value"] for x in plain["line"]]), (False, EMBEDDED.splitlines()))
        self.assertEqual(self.sub("getLyricsBySongId", "tim", "secret pass", id=songs["Song One"]["id"])[0]["lyricsList"]["structuredLyrics"], [])
        # The .lrc changes, then goes: the next look through Drive takes it again, then drops it.
        with open(os.path.join(self.drive, "Music/Plain - No Cover.lrc"), "w", encoding="utf-8") as f:
            f.write("[00:02.00]A different invented line\n")
        os.utime(os.path.join(self.drive, "Music/Plain - No Cover.lrc"), (1, 1))
        self.sub("startScan", "tim", "secret pass")
        until(lambda: self.sub("getLyricsBySongId", "tim", "secret pass", id=songs["No Cover"]["id"])[0]["lyricsList"]["structuredLyrics"][0]["line"][0]["value"]
              == "A different invented line", 60)
        os.unlink(os.path.join(self.drive, "Music/Plain - No Cover.lrc"))
        self.sub("startScan", "tim", "secret pass")
        until(lambda: "ondaLyrics" not in self.songs()["No Cover"], 60)

    # ---------- even loudness ----------

    @unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg")
    def test_loudness_is_measured_once_or_taken_from_the_tags(self):
        tone = os.path.join(self.drive, "Music/Tone - Beep.mp3")
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=4", "-af", "volume=-10dB",
                        "-c:a", "libmp3lame", "-b:a", "128k", tone], check=True)
        tagged = ID3(os.path.join(self.drive, "Music/Band - Tagged.mp3"))
        tagged.add(TXXX(encoding=3, desc="REPLAYGAIN_TRACK_GAIN", text="-6.50 dB"))
        tagged.add(TXXX(encoding=3, desc="REPLAYGAIN_TRACK_PEAK", text="0.980000"))
        tagged.save()
        self.sign_in_proton()
        self.call("POST", "/api/folders", {"folders": ["/my-files/Music"]}, self.tim)
        until(lambda: (lambda l: l["songs"] == 4 and l["withDetails"] == 4 and not l["indexing"])(self.call("GET", "/api/me", None, self.tim)[1]["library"]), 60)
        songs = self.songs()
        self.assertEqual(songs["Tagged Title"]["replayGain"], {"trackGain": -6.5, "trackPeak": 0.98})
        beep = songs["Beep"]["replayGain"]
        self.assertTrue(10 < beep["trackGain"] < 18 and 0.02 < beep["trackPeak"] < 0.06, beep)
        self.assertNotIn("replayGain", songs["Song One"])  # silence: nothing to even out
        self.assertEqual(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaMeasured"], 4)
        # Measured once: a later pass (a write) doesn't measure again.
        os.environ["ONDA_FFMPEG"] = "/nonexistent/ffmpeg"
        self.sub("ondaWriteTags", "tim", "secret pass", id=songs["Beep"]["id"], title="Beep (Edit)")
        self.done("ondaWriting")
        self.assertEqual(self.songs()["Beep (Edit)"]["replayGain"], beep)

    def test_a_write_asked_for_during_a_long_pass_goes_first(self):
        self.read_library()
        lib = self.hub.library("tim")
        ids = [s["id"] for s in lib.list()]
        for s in lib.list():
            s.pop("gain", None)  # as after the update: every song to be measured once
        tried = set()
        order = lib._to_index(tried)
        first = next(order)
        tried.add(first)
        last = [i for i in ids if i != first][-1]
        lib.songs[last]["want"] = {"title": "Asked for"}
        self.assertEqual(next(order), last)  # before the rest of the round

    # ---------- 0.1.10: lengths ----------

    def test_a_song_whose_tags_dont_give_a_length_gets_it_from_ffprobe(self):
        # Opus in a Matroska file: mutagen can't read it, ffprobe can.
        odd = os.path.join(self.tmp, "Odd - Container.mka")
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=7", "-c:a", "libopus", odd],
                       check=True)
        self.assertEqual(tags.read(odd)["duration"], 0)
        self.assertEqual(tags.length(odd), 7)
        os.environ["ONDA_FFPROBE"] = "/nonexistent/ffprobe"
        self.assertEqual(tags.length(odd), 0, "no ffprobe: unknown, not an error")
        self.read_library()
        lib = self.hub.library("tim")
        s = next(x for x in lib.list() if x["rel"].endswith("Band - Tagged.mp3"))
        self.assertGreater(s["duration"], 0)
        # A song without a length (read before 0.1.10) is read again once...
        with lib._lock:
            s["duration"] = 0
        self.assertTrue(lib._unread(s))
        # ...and one nothing can time isn't read again and again (until its file changes).
        broken = os.path.join(self.tmp, "broken.mp3")
        with open(broken, "wb") as f:
            f.write(b"not audio at all" * 100)
        lib._read_tags(s, broken)
        self.assertFalse(s.get("duration"))
        self.assertEqual(s["lengthTried"], s["rev"])
        self.assertFalse(lib._unread(s))
        os.environ.pop("ONDA_FFPROBE")
        lib._read_tags(s, odd)
        self.assertEqual(s["duration"], 7)
        self.assertNotIn("lengthTried", s)

    def test_songs_not_read_yet_go_before_those_only_waiting_to_be_measured(self):
        self.read_library()
        lib = self.hub.library("tim")
        songs = lib.list()
        with lib._lock:
            for s in songs:
                s.pop("gain", None)  # every song waits to be measured (as after updating to 0.1.7)
            new = songs[-1]
            new["tagged"] = None  # and one is new: not read at all
        self.assertEqual(next(lib._to_index(set())), new["id"])

    # ---------- telling songs by their sound ----------

    def acoustid(self, answer):
        """A stand-in AcoustID: records what it was sent, answers [answer]."""
        seen = []

        class H(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                seen.append(urllib.parse.parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode()))
                body = json.dumps(answer(seen[-1])).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *a):
                pass

        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)  # runs after shutdown (cleanups go last first)
        self.addCleanup(srv.shutdown)
        os.environ["ONDA_ACOUSTID_URL"] = f"http://127.0.0.1:{srv.server_address[1]}/v2/lookup"
        fp = os.path.join(self.tmp, "fpcalc")
        with open(fp, "w") as f:
            f.write("#!/bin/sh\necho '{\"duration\": 12.5, \"fingerprint\": \"AQADtEmSKFqS\"}'\n")
        os.chmod(fp, os.stat(fp).st_mode | stat.S_IEXEC)
        os.environ["ONDA_FPCALC"] = fp
        return seen

    def test_songs_are_told_by_their_sound_with_your_key(self):
        rec = {"title": "Glass Harbour", "artists": [{"name": "Dune Choir", "joinphrase": " feat. "}, {"name": "Ana"}],
               "releasegroups": [{"title": "Live Things", "type": "Album", "secondarytypes": ["Live"]}, {"title": "Harbour", "type": "Album"}]}
        seen = self.acoustid(lambda q: {"status": "ok", "results": [{"id": "x", "score": 0.93, "recordings": [rec]},
                                                                    {"id": "y", "score": 0.5, "recordings": [{"title": "Wrong", "artists": [{"name": "No"}]}]}]})
        self.read_library()
        sid = self.songs()["Song One"]["id"]
        self.assertEqual(self.post("ondaIdentify", {"items": json.dumps([{"id": sid}])})["status"], "failed")  # no key yet
        r = self.post("ondaIdentify", {"items": json.dumps([{"id": sid}, {"id": "nope"}]), "key": "k3y"})
        self.assertEqual((r["status"], [x["id"] for x in r["ondaRefused"]]), ("ok", ["nope"]))
        self.done("ondaIdentifying")
        self.assertEqual(self.songs()["Song One"]["ondaIdentified"],
                         {"title": "Glass Harbour", "artist": "Dune Choir feat. Ana", "album": "Harbour", "score": 0.93})
        self.assertEqual(seen[0]["client"], ["k3y"])
        self.assertEqual((seen[0]["duration"], seen[0]["fingerprint"]), (["12"], ["AQADtEmSKFqS"]))
        self.assertFalse(any("Song One" in v or ".mp3" in v for q in seen for vs in q.values() for v in vs))  # no names leave
        # The key is kept: next time it isn't needed. "Not right" forgets the answer.
        self.post("ondaIdentify", {"items": json.dumps([{"id": sid}]), "forget": "1"})
        self.assertNotIn("ondaIdentified", self.songs()["Song One"])
        self.assertEqual(self.post("ondaIdentify", {"items": json.dumps([{"id": sid}])})["status"], "ok")
        self.done("ondaIdentifying")

    def test_a_wrong_key_stops_the_round_and_says_so(self):
        self.acoustid(lambda q: {"status": "error", "error": {"code": 4, "message": "invalid API key"}})
        self.read_library()
        ids = [{"id": s["id"]} for s in self.songs().values()]
        self.post("ondaIdentify", {"items": json.dumps(ids), "key": "bad"})
        self.done("ondaIdentifying")
        st = self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]
        self.assertEqual((st["ondaIdentifyFailed"], st["ondaIdentifyProblem"]), (3, "AcoustID: invalid API key"))

    def test_nothing_known_is_kept_as_such(self):
        self.acoustid(lambda q: {"status": "ok", "results": []})
        self.read_library()
        sid = self.songs()["No Cover"]["id"]
        self.post("ondaIdentify", {"items": json.dumps([{"id": sid}]), "key": "k3y"})
        self.done("ondaIdentifying")
        self.assertEqual(self.songs()["No Cover"]["ondaIdentified"], {"none": True})

    # ---------- 0.1.11: the key's state, and a round can be stopped ----------

    def test_status_says_whether_a_key_is_kept(self):
        self.acoustid(lambda q: {"status": "ok", "results": []})
        self.read_library()
        self.assertIs(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaAcoustidKey"], False)
        self.post("ondaIdentify", {"items": json.dumps([{"id": self.songs()["No Cover"]["id"]}]), "key": "k3y"})
        self.done("ondaIdentifying")
        self.assertIs(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaAcoustidKey"], True)

    def test_stop_ends_the_round(self):
        gate = threading.Event()
        self.addCleanup(gate.set)
        self.acoustid(lambda q: (gate.wait(10), {"status": "ok", "results": []})[1])  # each lookup waits until let go
        self.read_library()
        ids = [{"id": s["id"]} for s in self.songs().values()]
        self.post("ondaIdentify", {"items": json.dumps(ids), "key": "k3y"})
        r = self.post("ondaIdentify", {"items": "[]", "stop": "1"})
        self.assertEqual((r["status"], r["scanStatus"]["ondaIdentifying"]), ("ok", 0))
        gate.set()
        self.done("ondaIdentifying")
        told = [s for s in self.songs().values() if "ondaIdentified" in s]
        self.assertLessEqual(len(told), 1)  # at most the one being told when it was stopped


if __name__ == "__main__":
    unittest.main()
