"""Onda Server 0.1.13: problems kept for the apps' "Server problems" page, crashes noted, and writes that never bring back a
file deleted (or renamed) in Drive meanwhile."""
import hashlib
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
sys.path.insert(0, os.path.dirname(__file__))

from onda_server import __main__ as main  # noqa: E402
from onda_server.problems import KEEP, Problems  # noqa: E402
from test_more import Base  # noqa: E402
from test_server import until  # noqa: E402


class ProblemsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()

    def tearDown(self):
        import shutil
        shutil.rmtree(self.dir, ignore_errors=True)

    def test_kept_counted_and_capped(self):
        p = Problems(self.dir)
        try:
            raise ValueError("bad tag")
        except ValueError as e:
            p.note("Couldn't read a.mp3", "scan", "tim", e)
        p.note("Couldn't read a.mp3", "scan", "tim")  # the same again within the hour: counted, not a second line
        p.note("Couldn't read a.mp3", "scan", "anna")
        items = Problems(self.dir).seen_by("tim", admin=False)  # kept across a restart
        self.assertEqual([(i["user"], i["times"]) for i in items], [("tim", 2)])
        self.assertIn("ValueError: bad tag", items[0]["detail"])
        for n in range(KEEP + 5):
            p.note(f"problem {n}")
        self.assertEqual(len(p.items), KEEP)
        self.assertEqual(p.items[-1]["what"], f"problem {KEEP + 4}")

    def test_two_weeks_later_they_leave(self):
        p = Problems(self.dir)
        p.note("old", user="tim")
        p.note("newer", user="tim")
        p.items[0]["at"] -= 15 * 24 * 3600 * 1000
        self.assertEqual([i["what"] for i in p.seen_by("tim", admin=False)], ["newer"])
        p.note("another")
        self.assertEqual([i["what"] for i in Problems(self.dir).items], ["newer", "another"])

    def test_who_sees_and_clears_what(self):
        p = Problems(self.dir)
        p.note("server-wide")
        p.note("tim's", user="tim")
        p.note("anna's", user="anna")
        self.assertEqual([i["what"] for i in p.seen_by("tim", admin=False)], ["tim's", "server-wide"])
        self.assertEqual(len(p.seen_by("anna", admin=True)), 3)  # an admin sees everyone's
        p.clear("tim", admin=False)
        self.assertEqual([i["what"] for i in p.seen_by("anna", admin=True)], ["anna's", "server-wide"])
        p.clear("anna", admin=True)
        self.assertEqual(p.items, [])

    def test_a_crash_and_errors_no_code_caught_are_noted(self):
        p = Problems(self.dir)
        old_thread, old_main = threading.excepthook, sys.excepthook
        try:
            main.watch(p, self.dir)
            self.assertEqual(p.items, [])  # a first start
            t = threading.Thread(target=lambda: 1 / 0, name="indexer")
            t.start()
            t.join()
            self.assertEqual(p.items[-1]["what"], "ZeroDivisionError in indexer: division by zero")
            main.watch(Problems(self.dir), self.dir)  # started again without a clean stop
            self.assertIn("stopped without shutting down", Problems(self.dir).items[-1]["what"])
            main.stopped(self.dir)
            q = Problems(self.dir)
            count = len(q.items)
            main.watch(q, self.dir)  # after a clean stop: nothing new
            self.assertEqual(len(q.items), count)
        finally:
            threading.excepthook, sys.excepthook = old_thread, old_main


class SilentFailuresTest(Base):
    """0.1.20: failures the server used to keep to itself."""

    def failing(self, method, when):
        """Proton's session where [method] fails for the calls [when] says yes to."""
        from unittest import mock
        from onda_server.proton import Failed, Session
        real = getattr(Session, method)

        def call(self, *a, **k):
            if when(*a):
                raise Failed("Proton Drive didn't answer in time.")
            return real(self, *a, **k)
        return mock.patch.object(Session, method, call)

    def noted(self):
        return [i["what"] for i in self.hub.problems.items]

    def test_a_folder_that_cant_be_read_keeps_its_songs(self):
        self.read_library()
        lib = self.hub.library("tim")
        before = {s["id"] for s in lib.list()}
        sub = next(s["parent"] for s in lib.list() if s["parent"] not in self.hub.store.settings("tim")["folders"])
        with self.failing("list", lambda path, *_: path == sub):
            lib.scan()
        self.assertEqual({s["id"] for s in lib.list()}, before)
        self.assertTrue(any(f"The folder {sub} couldn't be read" in w for w in self.noted()), self.noted())
        # Really deleted: gone at the next look.
        import shutil
        shutil.rmtree(os.path.join(self.drive, sub[len("/my-files/"):]))
        lib.scan()
        self.assertFalse(any(s["parent"] == sub for s in lib.list()))

    def test_a_song_drive_doesnt_give_and_an_index_that_isnt_saved_are_noted(self):
        self.read_library()
        lib = self.hub.library("tim")
        s = lib.list()[0]
        with self.failing("download", lambda *_: True):
            from onda_server.library import Download
            d = Download(s["size"])
            lib._download(s, d, "k")
        self.assertIn("didn't answer", str(d.error))
        self.assertTrue(any(w.startswith(f"Couldn't get {s['rel']} from Proton Drive") for w in self.noted()), self.noted())
        lib._dirty_drive = True
        with self.failing("upload", lambda *_: True):
            lib.send_index(force=True)
        self.assertTrue(lib._dirty_drive)  # tried again later
        self.assertTrue(any("Couldn't save Onda's song list" in w for w in self.noted()), self.noted())


class ServerProblemsTest(Base):
    def post_sub(self, method, **params):
        q = urllib.parse.urlencode(dict(u="tim", t=hashlib.md5(("secret pass" + "s4lt").encode()).hexdigest(), s="s4lt", v="1.16.1",
                                        c="Onda", f="json", **params))
        return self.call("POST", f"/rest/{method}?{q}")[1]["subsonic-response"]

    def test_the_apps_get_the_list_and_a_count(self):
        self.hub.problems.note("Couldn't rename X.mp3: taken", "rename", "tim")
        self.hub.problems.note("someone else's", "rename", "anna")
        st = self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]
        self.assertEqual(st["ondaProblems"], 2)  # tim is the admin (the first user): sees anna's too
        self.assertGreater(st["ondaProblemAt"], 0)
        listed = self.sub("ondaProblems", "tim", "secret pass")[0]["ondaProblems"]["problem"]
        self.assertEqual([i["what"] for i in listed], ["someone else's", "Couldn't rename X.mp3: taken"])
        self.assertEqual(self.post_sub("ondaProblems", clear="1")["ondaProblems"]["problem"], [])
        self.assertEqual(self.sub("getScanStatus", "tim", "secret pass")[0]["scanStatus"]["ondaProblems"], 0)

    def test_a_request_that_breaks_is_noted_and_answered(self):
        real = self.hub.library

        def broken(name):
            raise RuntimeError("index file damaged")
        self.hub.library = broken
        try:
            status, body, _ = self.call("GET", "/rest/getScanStatus?" + urllib.parse.urlencode(dict(
                u="tim", t=hashlib.md5(b"secret passs4lt").hexdigest(), s="s4lt", f="json")))
        finally:
            self.hub.library = real
        self.assertEqual(status, 500)
        what = self.hub.problems.items[-1]
        self.assertEqual((what["where"], what["what"]), ("web", "GET /rest/getScanStatus failed: RuntimeError: index file damaged"))
        self.assertIn("Traceback", what["detail"])

    def test_the_minute_check_goes_on_after_a_failure(self):
        calls = []

        def tick():
            calls.append(1)
            if len(calls) == 1:
                raise OSError("disk full")
            self.hub._stop.set()
        self.hub.tick = tick
        self.hub._wake.set()
        loop = threading.Thread(target=self.hub._loop)
        real_sleep = time.sleep
        time.sleep = lambda s: None  # skip the loop's first 5 s
        try:
            loop.start()
            until(lambda: len(calls) >= 1)
            self.hub._wake.set()
            loop.join(10)
        finally:
            time.sleep = real_sleep
        self.assertEqual(len(calls), 2, "the loop went on")
        self.assertIn("The minute check failed: OSError: disk full", [i["what"] for i in self.hub.problems.items])

    # ---------- writes and Drive changes made elsewhere ----------

    def test_a_write_never_brings_back_a_file_deleted_in_drive(self):
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Tagged Title"]["id"]
        with lib._renames:  # the write waits here, like one queued behind others
            self.sub("ondaWriteTags", "tim", "secret pass", id=sid, title="Tagged (Edit)")
            until(lambda: lib.indexing)
            os.unlink(os.path.join(self.drive, "Music", "Band - Tagged.mp3"))  # you delete it in Drive (a duplicate)
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        self.assertNotIn("Band - Tagged.mp3", os.listdir(os.path.join(self.drive, "Music")), "it stays deleted")
        self.assertIn("isn't in Drive any more", self.hub.problems.items[-1]["what"])

    def test_a_write_goes_into_a_file_renamed_elsewhere(self):
        self.read_library()
        lib = self.hub.library("tim")
        sid = self.songs()["Tagged Title"]["id"]
        music = os.path.join(self.drive, "Music")
        with lib._renames:
            self.sub("ondaWriteTags", "tim", "secret pass", id=sid, title="Tagged (Edit)")
            until(lambda: lib.indexing)
            # Renamed by another app (Proton's own, or this PC's): Drive keeps the file's id.
            ids_file = os.path.join(self.tmp, "uids.json")
            ids = json.load(open(ids_file)) if os.path.exists(ids_file) else {}
            ids["Music/The Band - Tagged.mp3"] = lib.get(sid)["uid"]
            with open(ids_file, "w") as f:
                json.dump(ids, f)
            os.rename(os.path.join(music, "Band - Tagged.mp3"), os.path.join(music, "The Band - Tagged.mp3"))
        until(lambda: lib.stats()["writing"] == 0 and not lib.indexing, 60)
        names = sorted(n for n in os.listdir(music) if n.endswith(".mp3"))
        self.assertEqual(names, ["Plain - No Cover.mp3", "The Band - Tagged.mp3"], "one file, under its new name")
        from onda_server import tags
        self.assertEqual(tags.read(os.path.join(music, "The Band - Tagged.mp3"))["title"], "Tagged (Edit)")


if __name__ == "__main__":
    unittest.main()
