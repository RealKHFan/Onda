"""Everyone's Proton sessions and libraries, and the background work: checks, scans and reading tags."""
import os
import shutil
import threading
import time

from .library import Cache, Library
from .problems import Problems
from .proton import Failed, Session

SCAN_EVERY = 6 * 3600
CHECK_EVERY = 30 * 60


class Hub:
    def __init__(self, store, cli, data, cache_dir, cache_bytes, own_store=True):
        self.store, self.cli, self.data, self.own_store = store, cli, data, own_store
        self.cache = Cache(cache_dir, cache_bytes)
        self._sessions, self._libraries, self._status = {}, {}, {}
        self._lock = threading.Lock()
        self._wake = threading.Event()
        self._stop = threading.Event()
        self._busy, self._wanted, self._twice = set(), set(), set()
        self._interrupt = {}
        self.problems = Problems(data)

    def session(self, name):
        with self._lock:
            s = self._sessions.get(name)
            if s is None:
                s = self._sessions[name] = Session(self.cli, os.path.join(self.data, "users", name), self.own_store)
            return s

    def library(self, name):
        with self._lock:
            lib = self._libraries.get(name)
            if lib is None:
                lib = self._libraries[name] = Library(self, name)
            return lib

    def status(self, name):
        """Proton Drive for this user: connected, signedOut, problem or unknown (not checked yet), plus a sign-in in progress."""
        st = dict(self._status.get(name) or {"proton": "unknown", "problem": None, "checked": 0})
        s = self._sessions.get(name)
        if s and s.sign_in_state == "waiting":
            st.update(proton="waiting", signInUrl=s.sign_in_url)
        return st

    def check(self, name):
        try:
            state, problem = ("connected" if self.session(name).signed_in() else "signedOut"), None
        except Failed as e:
            state, problem = "problem", str(e)
        self._status[name] = {"proton": state, "problem": problem, "checked": time.time()}
        return state

    # ---------- signing in and out ----------

    def connect(self, name):
        url = self.session(name).start_sign_in()

        def after():
            s = self.session(name)
            while s.sign_in_state == "waiting":
                time.sleep(1)
            if s.sign_in_state == "done" and self.check(name) == "connected":
                self.work(name)

        threading.Thread(target=after, daemon=True).start()
        return url

    def disconnect(self, name):
        self.session(name).sign_out()
        self._status[name] = {"proton": "signedOut", "problem": None, "checked": time.time()}

    def remove(self, name):
        with self._lock:
            s = self._sessions.pop(name, None)
            self._libraries.pop(name, None)
        if s:
            s.sign_out()
            s.stop()
        self._status.pop(name, None)
        shutil.rmtree(os.path.join(self.data, "users", name), ignore_errors=True)
        shutil.rmtree(os.path.join(self.cache.root, name), ignore_errors=True)

    # ---------- scans and tags, in the background ----------

    def work(self, name, fresh=False):
        """Scan now (stopping a tag pass in progress for it) and read tags after; [fresh]: you asked, so renames made elsewhere show."""
        if fresh:
            self._twice.add(name)
        self._wanted.add(name)
        ev = self._interrupt.get(name)
        if ev:
            ev.set()
        threading.Thread(target=self._run, args=(name,), daemon=True).start()

    def write_soon(self, name):
        """Details to write into files: a tag pass does them, without listing Drive again (one running takes them on before it ends)."""
        threading.Thread(target=self._run, args=(name, False), daemon=True).start()

    def _run(self, name, scan=True):
        with self._lock:
            if name in self._busy:
                return
            self._busy.add(name)
        try:
            lib = self.library(name)
            if not scan:
                try:
                    stop = self._interrupt[name] = threading.Event()
                    lib.index(stop)
                except Failed as e:
                    if e.signed_out:
                        self._status[name] = {"proton": "signedOut", "problem": None, "checked": time.time()}
            while name in self._wanted and self.store.user(name):
                if not self.store.settings(name)["folders"]:
                    self._wanted.discard(name)
                    break
                lib.scanning = True  # before it stops being wanted: an app asking how the scan goes never sees a gap
                self._wanted.discard(name)
                try:
                    twice = name in self._twice
                    self._twice.discard(name)
                    lib.scan(twice)
                    stop = self._interrupt[name] = threading.Event()
                    lib.index(stop)
                except Failed as e:
                    if e.signed_out:
                        self._status[name] = {"proton": "signedOut", "problem": None, "checked": time.time()}
                    else:
                        self.problems.note(f"Listing your Drive folders stopped: {e}", "scan", name)
                    break
        except Exception as e:  # noqa: BLE001 — noted for the apps; the next check starts it again
            self.problems.note(f"The background work stopped: {type(e).__name__}: {e}", "scan", name, e)
        finally:
            self.library(name).scanning = False  # nothing scans for this user now, whatever stopped the loop
            with self._lock:
                self._busy.discard(name)
                self._interrupt.pop(name, None)
                again = name in self._wanted
            if again:
                self.work(name)

    def scanning(self, name):
        """A scan asked for (by an app or the page) or running: the app waits for it, then lists the songs again."""
        return name in self._wanted or self.library(name).scanning

    def start(self):
        threading.Thread(target=self._loop, daemon=True).start()

    def stop(self):
        self._stop.set()
        self._wake.set()
        for s in list(self._sessions.values()):
            s.stop()

    def _loop(self):
        time.sleep(5)
        while not self._stop.is_set():
            try:
                self.tick()
            except Exception as e:  # noqa: BLE001 — one bad minute must not end the checks for good
                self.problems.note(f"The minute check failed: {type(e).__name__}: {e}", "server", error=e)
            self._wake.wait(60)
            self._wake.clear()

    def tick(self):
        """Once a minute: check Proton for each user when due, rescan old lists, and send a waiting Drive index."""
        for u in self.store.users():
            name = u["name"]
            st = self._status.get(name)
            if st is None or time.time() - st["checked"] > (120 if st["proton"] == "problem" else CHECK_EVERY):
                if self.check(name) != "connected":
                    continue
            if self._status[name]["proton"] == "connected":
                self.library(name).start_renames()  # renames left over (a restart, Proton signed out for a while)
                self.library(name).start_identify()
            if self._status[name]["proton"] == "connected" and self.store.settings(name)["folders"]:
                lib = self.library(name)
                if time.time() - lib.scanned > SCAN_EVERY:
                    self.work(name)
                elif lib.stats()["writing"] and name not in self._busy:
                    self.write_soon(name)  # left over (a restart, Proton signed out for a while, asked for just as a pass ended)
                elif not lib.indexing:
                    lib.send_index()
