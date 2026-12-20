"""Onda Server 0.1.14: each song says its file's version, and a stream never promises another size than the file it sends."""
import hashlib
import json
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
sys.path.insert(0, os.path.dirname(__file__))

from test_more import Base  # noqa: E402
from test_server import until  # noqa: E402


def uid_of_fake(rel):
    return "vol~" + hashlib.sha1(rel.encode()).hexdigest()[:16]  # the stand-in's id for a file it never renamed


class FileVersionTest(Base):
    def test_each_song_says_its_file_version_and_a_write_changes_it(self):
        self.read_library()
        s = self.songs()["Tagged Title"]
        self.assertRegex(s["ondaRev"], r"^[0-9a-f]{8}$")
        _, r = self.sub("stream", "tim", "secret pass", id=s["id"])
        self.assertEqual(r.getheader("ETag"), f'"{s["ondaRev"]}"')
        self.sub("ondaWriteTags", "tim", "secret pass", id=s["id"], title="Tagged (Edit)")
        lib = self.hub.library("tim")
        until(lambda: "Tagged (Edit)" in self.songs() and lib.stats()["writing"] == 0 and not lib.indexing, 60)
        self.assertNotEqual(self.songs()["Tagged (Edit)"]["ondaRev"], s["ondaRev"], "a new file, a new version (and a new address in the apps)")

    def test_a_file_changed_on_drive_since_the_last_look_is_sent_whole_from_then_on(self):
        self.read_library()
        lib = self.hub.library("tim")
        song = self.songs()["Tagged Title"]
        os.unlink(lib.cached(lib.get(song["id"])))  # not on the server yet
        with open(os.path.join(self.drive, "Music", "Band - Tagged.mp3"), "ab") as f:
            f.write(b"\0" * 5000)  # changed by another app since the last look: bigger now
        new = self.file("Band - Tagged.mp3")
        self.sub("stream", "tim", "secret pass", id=song["id"])  # sent as listed while it arrives (the size known then)
        until(lambda: any("wasn't the file last listed" in p["what"] for p in self.hub.problems.items), 30)
        until(lambda: not lib.scanning and not lib.indexing and lib.cached(lib.get(song["id"])), 60)
        body, r = self.sub("stream", "tim", "secret pass", id=song["id"])
        self.assertEqual((int(r.getheader("Content-Length")), body), (len(new), new), "the whole new file, its own size")
        again = self.songs()["Tagged Title"]
        self.assertEqual(again["size"], len(new))
        self.assertNotEqual(again["ondaRev"], song["ondaRev"], "the fresh look took its new version")
        self.assertTrue(re.fullmatch(r"[0-9a-f]{8}", again["ondaRev"]))


    def test_a_name_with_brackets_or_braces_gets_its_details_written(self):
        # Proton's tool read "[nZk]" in the local path as a pattern: "No paths matched", every pass, details never written.
        from test_server import mp3
        name = "SawanoHiroyuki[nZk] - INERTIA {#1 FC}.mp3"
        mp3(os.path.join(self.drive, "Music", name))
        self.sign_in_proton("tim")
        self.call("POST", "/api/folders", {"folders": ["/my-files/Music"]}, self.tim)
        until(lambda: (lambda l: l["songs"] == 4 and l["withDetails"] == 4 and not l["scanning"] and not l["indexing"])(
            self.call("GET", "/api/me", None, self.tim)[1]["library"]), 60)
        self.assertFalse([p["what"] for p in self.hub.problems.items if "No paths matched" in p["what"]])
        from onda_server import tags
        info = tags.read(os.path.join(self.drive, "Music", name))
        self.assertEqual((info["title"], info["artist"]), ("INERTIA {#1 FC}", "SawanoHiroyuki[nZk]"), "written into the file itself")
        self.assertEqual(sorted(n for n in os.listdir(os.path.join(self.drive, "Music")) if n.endswith(".mp3")),
                         ["Band - Tagged.mp3", "Plain - No Cover.mp3", name], "under its own name, no second file")

    def test_a_file_whose_missing_details_cant_be_written_keeps_what_was_read_and_isnt_fetched_again(self):
        from onda_server import proton
        real = proton.Session.upload

        def refuse(self, local_file, parent):
            raise proton.Failed("Upload refused")
        proton.Session.upload = refuse
        try:
            self.sign_in_proton("tim")
            self.call("POST", "/api/folders", {"folders": ["/my-files/Music"]}, self.tim)
            until(lambda: (lambda l: l["songs"] == 3 and not l["scanning"] and not l["indexing"])(
                self.call("GET", "/api/me", None, self.tim)[1]["library"]), 60)
        finally:
            proton.Session.upload = real
        lib = self.hub.library("tim")
        plain = next(s for s in lib.list() if s["path"].endswith("Plain - No Cover.mp3"))
        self.assertEqual(plain["title"], "No Cover", "what was read (here: its name) is kept")
        self.assertFalse(lib._needs_file(plain), "not downloaded again at every pass for the same failure")
        self.assertIn("Couldn't write the missing details into", " ".join(p["what"] for p in self.hub.problems.items))

    def test_checking_now_shows_a_rename_made_elsewhere_and_keeps_the_tools_names(self):
        os.environ["ONDA_FAKE_NAME_CACHE"] = "1"  # the stand-in lists from the names it kept, like Proton's tool
        try:
            self.read_library()
            lib = self.hub.library("tim")
            # Renamed in Proton's own app: the file keeps its id, Proton's tool here only hears of it from Drive's events.
            ids = {"Music/Plain - Renamed.mp3": uid_of_fake("Music/Plain - No Cover.mp3")}
            os.rename(os.path.join(self.drive, "Music/Plain - No Cover.mp3"), os.path.join(self.drive, "Music/Plain - Renamed.mp3"))
            json.dump(ids, open(os.path.join(self.tmp, "uids.json"), "w"))
            paths = lambda: sorted(s["path"] for s in lib.list())  # noqa: E731
            lib.scan()  # one look (the automatic one) shows what the tool kept
            self.assertIn("/my-files/Music/Plain - No Cover.mp3", paths())
            os.rename(os.path.join(self.drive, "Music/Plain - Renamed.mp3"), os.path.join(self.drive, "Music/Plain - Again.mp3"))
            ids["Music/Plain - Again.mp3"] = ids.pop("Music/Plain - Renamed.mp3")
            json.dump(ids, open(os.path.join(self.tmp, "uids.json"), "w"))
            real = os.path.join(self.hub.session("tim").base, "proton", "cache-entities.sqlite")
            open(real, "w").close()
            self.sub("startScan", "tim", "secret pass")  # you asked: the new name now, not one look later
            until(lambda: "/my-files/Music/Plain - Again.mp3" in paths() and not self.hub.scanning("tim"), 30)
            self.assertNotIn("/my-files/Music/Plain - No Cover.mp3", paths())
            self.assertTrue(os.path.exists(real), "the tool's names are kept: reading them all again takes minutes")
        finally:
            os.environ.pop("ONDA_FAKE_NAME_CACHE", None)

    def test_only_a_path_that_reads_as_a_pattern_is_changed(self):
        from onda_server.proton import literal_path
        self.assertEqual(literal_path("/cache/tim/.tag-x/Plain - Song (Remix).m4a"), "/cache/tim/.tag-x/Plain - Song (Remix).m4a")
        self.assertEqual(literal_path("/cache/tim/.tag-x/Odd ] name, ok.m4a"), "/cache/tim/.tag-x/Odd ] name, ok.m4a")
        self.assertEqual(literal_path("/c/.tag-x/Camellia - [e-].m4a"), "/c/.tag-x/Camellia - ?e-?.m4a")
        self.assertEqual(literal_path("/c/.tag-x/Why? {a,b}*.m4a"), "/c/.tag-x/Why? ?a?b??.m4a")


if __name__ == "__main__":
    unittest.main()
