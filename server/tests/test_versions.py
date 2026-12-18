"""Onda Server 0.1.14: each song says its file's version, and a stream never promises another size than the file it sends."""
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
sys.path.insert(0, os.path.dirname(__file__))

from test_more import Base  # noqa: E402
from test_server import until  # noqa: E402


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


if __name__ == "__main__":
    unittest.main()
