"""
A user's songs in their Proton Drive folders: listed by name, then filled in from each file's own tags in the background.
The details are kept here and in one index file in the user's Drive (Onda/onda-library.json), and details a file lacks
are written into it (as a new revision, so Drive keeps the old one). Songs stream while they download, then stay cached.
"""
import hashlib
import json
import os
import shutil
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from . import tags
from .proton import IMAGES, ROOT, Failed, is_audio

DRIVE_FOLDER = "Onda"
DRIVE_INDEX = "onda-library.json"
FIELDS = ("title", "artist", "album", "albumArtist", "genre", "track", "disc", "year", "duration", "bitRate")
ADOPTED = FIELDS + ("gain", "lyrics", "tagless")  # also taken from Drive's index file by a new server
LRC_MAX = 512_000
COVER_MAX = 10 * 1024 * 1024
LIST_WAITS = (1, 3, 0)  # seconds between looks at Drive's list after an upload
ACOUSTID = "https://api.acoustid.org/v2/lookup"


def song_id(owner, uid):
    return hashlib.sha1(f"{owner}\0{uid}".encode()).hexdigest()[:20]


def _write_json(path, data):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, path)


class Download:
    """A song coming from Drive: readers follow the file while it grows, then it's moved into the cache."""

    def __init__(self, size):
        self.size = size
        self.file = None
        self.error = None
        self.done = threading.Event()


class Library:
    def __init__(self, hub, owner):
        self.hub, self.owner = hub, owner
        self.dir = os.path.join(hub.data, "users", owner)
        self.cache_dir = os.path.join(hub.cache.root, owner)
        self.covers = os.path.join(self.dir, "covers")
        for d in (self.dir, self.cache_dir, self.covers):
            os.makedirs(d, exist_ok=True)
        self.index_file = os.path.join(self.dir, "library.json")
        self.uploads = os.path.join(self.dir, "uploads")
        os.makedirs(self.uploads, exist_ok=True)
        self.songs, self.images, self.lrcs, self.scanned = {}, {}, {}, 0
        try:
            with open(self.index_file, encoding="utf-8") as f:
                saved = json.load(f)
            self.songs = {s["id"]: s for s in saved.get("songs", [])}
            self.images, self.lrcs, self.scanned = saved.get("images", {}), saved.get("lrcs", {}), saved.get("scanned", 0)
        except (OSError, ValueError):
            pass
        self.scanning = self.indexing = False
        self.problem = None
        self._lock = threading.RLock()
        self._work = threading.Lock()  # one scan or index pass at a time
        self._downloads = {}
        self._dirty_drive = False
        self._drive_sent = 0
        self._renames = threading.Lock()  # a rename, or a scan's listing: never both at once (a scan would bring the old name back)
        self._renamer = None
        self.rename_failed = 0
        self.write_failed = 0
        self.identify_failed = 0
        self.identify_problem = None
        self._identifier = None

    # ---------- the list ----------

    def save(self):
        with self._lock:
            _write_json(self.index_file, {"songs": list(self.songs.values()), "images": self.images, "lrcs": self.lrcs, "scanned": self.scanned})

    def list(self):
        with self._lock:
            return list(self.songs.values())

    def get(self, sid):
        return self.songs.get(sid)

    # ---------- problems, for the apps' Server problems page ----------

    def _note(self, what, where, error=None):
        self.hub.problems.note(what, where, self.owner, error)

    def _signed_out(self, e):
        self.problem = str(e)
        self._note(f"Proton Drive needs you to sign in again (on the server page): {e}", "proton")

    def _name_of(self, sid):
        s = self.songs.get(sid)
        return s["path"] if s else sid

    def stats(self):
        with self._lock:
            songs = list(self.songs.values())
        return {"songs": len(songs), "withDetails": sum(1 for s in songs if s.get("tagged") == s["rev"]), "scanned": self.scanned,
                "scanning": self.scanning, "indexing": self.indexing, "problem": self.problem, "writing": sum(1 for s in songs if s.get("want")),
                "renaming": sum(1 for s in songs if s.get("renameTo")), "renameFailed": self.rename_failed, "writeFailed": self.write_failed,
                # 0.1.17: which ones are still queued, so the apps show each one leave as it's done
                "writingIds": [s["id"] for s in songs if s.get("want")], "renamingIds": [s["id"] for s in songs if s.get("renameTo")],
                "identifying": sum(1 for s in songs if s.get("identify")), "identifyFailed": self.identify_failed,
                "identifyProblem": self.identify_problem, "acoustidKey": bool(self.hub.store.settings(self.owner).get("acoustidKey")),
                "measured": sum(1 for s in songs if "gain" in s)}

    def want_tags(self, sid, wanted):
        """Details to write into the song's file (title, artist, album); the background pass writes them and uploads a new revision."""
        s = self.songs.get(sid)
        if s is None:
            raise Failed("That song isn't in your library.")
        clean = {}
        for k in ("title", "artist", "album"):
            v = wanted.get(k)
            if isinstance(v, str) and v.strip():
                if len(v) > 500 or "\0" in v:
                    raise Failed("That's not a detail a file can hold.")
                clean[k] = v.strip()
        cover = wanted.get("cover")
        if isinstance(cover, str) and cover:
            if not self._upload_file(cover):
                raise Failed("Send the picture first (ondaPutCover).")
            from_ = wanted.get("coverFrom")
            clean["cover"] = cover
            clean["coverFrom"] = from_[:2000] if isinstance(from_, str) else cover
        if not clean:
            raise Failed("Nothing to write.")
        with self._lock:
            if not any(x.get("want") for x in self.songs.values()):
                self.write_failed = 0  # a new round of writes
            s["want"] = clean
        return s  # saved by the pass that writes it: hundreds of saves of the whole index would slow the app down

    # ---------- pictures you send to be written into files ----------

    def put_cover(self, data):
        """Keeps a picture sent to be written into files (JPEG or PNG, at most 10 MB); its name is its SHA-256."""
        if not data or len(data) > COVER_MAX:
            raise Failed("A cover can be at most 10 MB.")
        if data[:3] == b"\xff\xd8\xff":
            ext = "jpg"
        elif data[:8] == b"\x89PNG\r\n\x1a\n":
            ext = "png"
        else:
            raise Failed("Only JPEG and PNG pictures can go into files.")
        h = hashlib.sha256(data).hexdigest()
        f = os.path.join(self.uploads, f"{h}.{ext}")
        if not os.path.exists(f):
            with open(f + ".tmp", "wb") as fh:
                fh.write(data)
            os.replace(f + ".tmp", f)
        return h

    def _upload_file(self, h):
        if not (len(h) == 64 and all(c in "0123456789abcdef" for c in h)):
            return None
        return next((os.path.join(self.uploads, f"{h}.{e}") for e in ("jpg", "png") if os.path.exists(os.path.join(self.uploads, f"{h}.{e}"))), None)

    def _tidy_uploads(self):
        """Pictures no write waits for any more go (a new write sends its picture again)."""
        with self._lock:
            used = {(s.get("want") or {}).get("cover") for s in self.songs.values()}
        for n in os.listdir(self.uploads):
            if n.split(".")[0] not in used and time.time() - os.path.getmtime(os.path.join(self.uploads, n)) > 3600:
                os.unlink(os.path.join(self.uploads, n))

    def _new(self, uid, path, rel, parent, node):
        s = {"id": song_id(self.owner, uid), "uid": uid, "path": path, "rel": rel, "parent": parent, "size": node.size, "rev": node.rev,
             "suffix": rel.rsplit(".", 1)[-1].lower(), "genre": None, "disc": 0, "year": 0, "duration": 0, "bitRate": 0, "cover": False,
             "tagged": "", "added": int(time.time())}
        s.update(tags.from_names(rel))
        return s

    def scan(self, twice=False):
        """
        Walks the chosen folders (by name only, nothing is downloaded) and updates the list. Proton's tool lists from the names it
        kept and takes in Drive's changes (renames made elsewhere) while it lists, so a rename can show one look late; [twice]
        (you asked) looks once just for that, then for real. Never by dropping its names: reading them all again takes minutes.
        """
        session = self.hub.session(self.owner)
        folders = self.hub.store.settings(self.owner)["folders"]
        found, images, lrcs = {}, {}, {}
        unread = {}  # folder -> why

        def walk(root, path, depth):
            if depth > 12 or len(found) >= 50_000:
                return
            try:
                nodes = session.list(path)
            except Failed as e:
                if e.signed_out or path == root:
                    raise
                unread[path] = str(e)  # its songs stay as they were: they aren't gone, only not listed this time
                return
            for n in sorted(nodes, key=lambda n: n.name.lower()):
                p = f"{path}/{n.name}"
                if n.folder:
                    walk(root, p, depth + 1)
                elif is_audio(n.name):
                    found.setdefault(n.uid, (n, p, p[len(root) + 1:], path))
                elif n.name.lower() in IMAGES:
                    images.setdefault(path, p)
                elif n.name.lower().endswith(".lrc"):
                    lrcs[p[:-4].lower()] = [p, n.rev]  # lyrics for the song with the same name

        with self._work, self._renames:
            self.scanning, self.problem = True, None
            try:
                for f in folders:
                    walk(f, f, 0)
                if twice:
                    found.clear(); images.clear(); lrcs.clear(); unread.clear()  # noqa: E702
                    for f in folders:
                        walk(f, f, 0)
                adopted = self._from_drive() if not self.songs and found else {}
                with self._lock:
                    old = self.songs
                    new = {}
                    for uid, (n, p, rel, parent) in found.items():
                        sid = song_id(self.owner, uid)
                        s = dict(old[sid]) if sid in old else self._new(uid, p, rel, parent, n)
                        if sid not in old and uid in adopted and adopted[uid].get("rev") == n.rev:
                            s.update({k: adopted[uid][k] for k in ADOPTED if k in adopted[uid]})
                            s["cover"] = bool(adopted[uid].get("cover"))
                            s["tagged"] = n.rev
                        if sid in old and old[sid]["rev"] != n.rev:
                            s.pop("gain", None)  # changed in Drive by something else: measured again
                        s.update(path=p, rel=rel, parent=parent, size=n.size, rev=n.rev)
                        new[sid] = s
                    for sid in old.keys() - new.keys():
                        if any(old[sid]["path"].startswith(p + "/") for p in unread) and old[sid]["uid"] not in found:
                            new[sid] = old[sid]
                        else:
                            self._forget(old[sid])
                    changed = new != old
                    self.songs, self.images, self.lrcs, self.scanned = new, images, lrcs, int(time.time())
                    self._dirty_drive |= changed
                self.save()
                for p, why in unread.items():
                    self._note(f"The folder {p} couldn't be read, so new songs in it are missing: {why}", "scan")
            except Failed as e:
                if e.signed_out:
                    self._signed_out(e)
                else:
                    self.problem = str(e)
                raise
            finally:
                self.scanning = False

    def _forget(self, s):
        for f in (self._cover_file(s), self._cached_name(s)):
            if f and os.path.exists(f):
                os.unlink(f)

    def _checked(self, sid, name):
        s = self.songs.get(sid)
        if s is None:
            raise Failed("That song isn't in your library.")
        name = name.strip()
        if (not name or "/" in name or "\\" in name or "\0" in name or name.startswith((".", "-")) or len(name.encode()) > 255
                or name.rsplit(".", 1)[-1].lower() != s["suffix"] or not is_audio(name)):
            raise Failed("That isn't a name this song's file can have.")
        return s, name

    def rename(self, sid, name):
        """Gives the song's file in Drive a new name (same folder, same kind of file) now; its id and details stay."""
        s, name = self._checked(sid, name)
        with self._renames:
            self._rename(s, name)
        self.save()
        return s

    def _rename(self, s, name):
        if name == s["path"].rsplit("/", 1)[-1]:
            return
        self.hub.session(self.owner).rename(s["path"], name)
        with self._lock:
            s["path"] = s["parent"] + "/" + name
            s["rel"] = (s["rel"].rsplit("/", 1)[0] + "/" + name) if "/" in s["rel"] else name
            if s.get("tagged") != s["rev"]:
                s.update(tags.from_names(s["rel"]))  # not read from the file yet: the new name tells the details
            self._dirty_drive = True

    def queue_rename(self, sid, name):
        """A rename to do in the background (each takes Proton's tool a few seconds): the app doesn't have to wait for hundreds."""
        s, name = self._checked(sid, name)
        with self._lock:
            if not any(x.get("renameTo") for x in self.songs.values()):
                self.rename_failed = 0  # a new round of renames
            s["renameTo"] = name
        self.start_renames()  # it saves the queue after its first rename: hundreds of saves of the whole index would slow the app down
        return s

    def start_renames(self):
        """Works through the queued renames, one at a time, unless that's running already (also after the server restarts)."""
        with self._lock:
            if (self._renamer and self._renamer.is_alive()) or not any(s.get("renameTo") for s in self.songs.values()):
                return
            self._renamer = threading.Thread(target=self._rename_queue, daemon=True)
            self._renamer.start()

    def _rename_queue(self):
        done = 0
        while True:
            with self._lock:
                sid = next((x["id"] for x in self.songs.values() if x.get("renameTo")), None)
            if sid is None:
                break
            try:
                with self._renames:
                    s = self.songs.get(sid)  # looked up again: a scan in between replaces the index with copies
                    if s and s.get("renameTo"):
                        self._rename(s, s["renameTo"])
            except Failed as e:
                if e.signed_out:
                    self._signed_out(e)
                    break  # kept for when Proton is connected again
                self.rename_failed += 1  # taken, gone, refused: left as it was
                self._note(f"Couldn't rename {self._name_of(sid)}: {e}", "rename")
            except Exception as e:  # anything else would stop the queue on this song for good
                self.rename_failed += 1
                self._note(f"Couldn't rename {self._name_of(sid)}: {type(e).__name__}: {e}", "rename", e)
            with self._lock:
                s = self.songs.get(sid)
                if s:
                    s.pop("renameTo", None)
            done += 1
            if done % 20 == 1:
                self.save()
        self.save()

    # ---------- files: cached, or streamed while they download ----------

    def _cached_name(self, s):
        return os.path.join(self.cache_dir, f"{s['id']}-{hashlib.sha1(s['rev'].encode()).hexdigest()[:8]}.{s['suffix']}")

    def cached(self, s):
        f = self._cached_name(s)
        if os.path.isfile(f) and os.path.getsize(f) > 0:
            os.utime(f)  # the cache keeps what was used last
            return f
        return None

    def busy(self):
        return bool(self._downloads)

    def fetch(self, s):
        """The cached file's path, or a [Download] in progress (started now if needed)."""
        f = self.cached(s)
        if f:
            return f
        key = s["id"] + s["rev"]
        with self._lock:
            d = self._downloads.get(key)
            if d:
                return d
            d = self._downloads[key] = Download(s["size"])
        threading.Thread(target=self._download, args=(s, d, key), daemon=True).start()
        return d

    def _download(self, s, d, key):
        tmp = tempfile.mkdtemp(prefix=".dl-", dir=self.cache_dir)
        try:
            session = self.hub.session(self.owner)
            p = session.download(s["path"], tmp)
            while p.poll() is None:
                if d.file is None:
                    d.file = next((os.path.join(tmp, n) for n in os.listdir(tmp) if os.path.isfile(os.path.join(tmp, n))), None)
                time.sleep(0.05)
            session.finish(p)
            got = next((os.path.join(tmp, n) for n in os.listdir(tmp) if os.path.isfile(os.path.join(tmp, n))), None)
            if not got or os.path.getsize(got) == 0:
                d.error = Failed(f"Proton Drive sent nothing for {s['rel']}.")
            else:
                d.file = got
                d.size = os.path.getsize(got)
                os.replace(got, self._cached_name(s))
                if s.get("size") and d.size != s["size"]:
                    # Drive sent another file than the last look listed (changed elsewhere since): its real size from now on,
                    # and a fresh look so its version and details follow.
                    self._note(f"{s['rel']} on Drive wasn't the file last listed ({s['size']} bytes, now {d.size}); reading your Drive again",
                               "scan")
                    with self._lock:
                        s["size"] = d.size
                    self.hub.work(self.owner)
        except Exception as e:  # noqa: BLE001 — any failure ends this download for its listeners
            d.error = e if isinstance(e, Failed) else Failed(str(e))
        finally:
            if d.error is not None and d.error.signed_out:
                self._signed_out(d.error)
            elif d.error is not None:
                self._note(f"Couldn't get {s['rel']} from Proton Drive: {d.error}", "fetch")
            d.done.set()
            with self._lock:
                self._downloads.pop(key, None)
            shutil.rmtree(tmp, ignore_errors=True)
            self.hub.cache.trim()

    def wait_file(self, s, timeout=900):
        """The whole file (downloaded now if needed)."""
        got = self.fetch(s)
        if isinstance(got, str):
            return got
        if not got.done.wait(timeout):
            raise Failed("Proton Drive took too long.")
        if got.error:
            raise got.error
        f = self.cached(s)
        if not f:
            raise Failed("The song isn't in the cache any more.")
        return f

    def chunks(self, s, start, end):
        """Bytes [start]..[end] of the song as they arrive: from the cache, or following the download while it runs."""
        got = self.fetch(s)
        d = None if isinstance(got, str) else got
        f, pos, idle = None, start, 0.0
        try:
            while pos <= end:
                if f is None:
                    path = got if d is None else (self.cached(s) if d.done.is_set() and not d.error else d.file)
                    if d is not None and d.error:
                        raise d.error
                    try:
                        f = open(path, "rb") if path else None
                    except FileNotFoundError:
                        f = None  # just moved into the cache
                    if f is None:
                        if idle > 120:
                            raise Failed("Proton Drive didn't start sending the song.")
                        time.sleep(0.05)
                        idle += 0.05
                        continue
                    f.seek(pos)
                data = f.read(min(65536, end + 1 - pos))
                if not data and d is not None and d.done.is_set():
                    if d.error:
                        raise d.error
                    data = f.read(min(65536, end + 1 - pos))  # the last bytes written just before it finished
                    if not data:
                        return
                if data:
                    yield data
                    pos += len(data)
                    idle = 0.0
                elif d is None:
                    return
                else:
                    if idle > 120:
                        raise Failed("Proton Drive stopped sending the song.")
                    time.sleep(0.05)
                    idle += 0.05
        finally:
            if f:
                f.close()

    # ---------- details from the files themselves ----------

    def _cover_file(self, s):
        for ext in ("jpg", "png"):
            f = os.path.join(self.covers, f"{s['id']}.{ext}")
            if os.path.exists(f):
                return f
        return None

    def cover(self, s):
        """The song's cover file here, or None (one the list knows of but isn't here yet comes with the next index pass)."""
        return self._cover_file(s)

    def _read_tags(self, s, path):
        info = tags.read(path)
        if not info["duration"]:  # some files only ffprobe can time (or mutagen can't read them at all)
            info["duration"] = tags.length(path)
        names = tags.from_names(s["rel"])
        with self._lock:
            for k in FIELDS:
                v = info.get(k)
                s[k] = v if v else (names.get(k) if k in names else s.get(k))
            if info["cover"]:
                data, mime = info["cover"]
                old = self._cover_file(s)
                if old:
                    os.unlink(old)
                with open(os.path.join(self.covers, f"{s['id']}.{'png' if mime == 'image/png' else 'jpg'}"), "wb") as f:
                    f.write(data)
            s["cover"] = bool(info["cover"])
            # What the file itself holds: lyrics, and whether its tags name the song at all (else only its file name does).
            if info["lyrics"]:
                s["lyrics"] = info["lyrics"]
            else:
                s.pop("lyrics", None)
            s["tagless"] = not (info["title"] and info["artist"])
            if s.get("duration"):
                s.pop("lengthTried", None)
            else:
                s["lengthTried"] = s["rev"]  # not tried again until the file changes
            if info["gain"]:
                s["gain"] = info["gain"]  # measured by a tagger already
        return info

    def _folder_cover(self, parent):
        p = self.images.get(parent)
        if not p:
            return None
        f = os.path.join(self.covers, "folder-" + hashlib.sha1(p.encode()).hexdigest()[:12])
        if not os.path.exists(f):
            tmp = tempfile.mkdtemp(prefix=".img-", dir=self.cache_dir)
            try:
                session = self.hub.session(self.owner)
                try:
                    session.finish(session.download(p, tmp), timeout=300)
                except Failed:
                    return None
                got = next((os.path.join(tmp, n) for n in os.listdir(tmp)), None)
                if not got:
                    return None
                os.replace(got, f)
            finally:
                shutil.rmtree(tmp, ignore_errors=True)
        with open(f, "rb") as fh:
            data = fh.read()
        return data, "image/png" if data[:4] == b"\x89PNG" else "image/jpeg"

    def _write_missing(self, s, path, info, want=None, missing=True):
        """Writes what the file lacks ([missing]) and the details you asked for ([want]) into a copy, and uploads it as the song's new revision."""
        # Renames wait meanwhile: the copy is uploaded under the file's name, and an old name would make a second file instead.
        with self._renames:
            self._write_into(s, path, info, want, missing)

    def _write_into(self, s, path, info, want, missing):
        add = tags.missing(info, tags.from_names(s["rel"]), self._folder_cover(s["parent"])) if missing else {}
        want = want or {}
        add.update({k: want[k] for k in ("title", "artist", "album") if want.get(k) and want[k] != info.get(k)})
        picture = self._upload_file(want["cover"]) if want.get("cover") else None
        if picture:
            with open(picture, "rb") as fh:
                data = fh.read()
            if not info.get("cover") or info["cover"][0] != data:
                add["cover"] = (data, "image/png" if picture.endswith(".png") else "image/jpeg")
        if not add:
            return
        session = self.hub.session(self.owner)
        tmp = tempfile.mkdtemp(prefix=".tag-", dir=self.cache_dir)
        try:
            copy = os.path.join(tmp, s["path"].rsplit("/", 1)[-1])
            shutil.copyfile(path, copy)
            try:
                tags.write(copy, add)
            except tags.Unwritable as e:
                if not want:
                    return  # only missing details: a kind of file without them stays as it is, nothing to tell
                raise Failed(str(e)) from e
            except Exception as e:  # noqa: BLE001 — whatever mutagen trips over: the file stays as it is, and you see why
                raise Failed(f"its tags can't be written ({type(e).__name__}: {e})") from e
            # The file as Drive has it now: deleted since (a duplicate you removed) or renamed by someone else, an upload under the
            # name we know would make a new file, bringing the deleted one back or adding a second one.
            here = next((n for n in session.list(s["parent"]) if n.uid == s["uid"]), None)
            if here is None:
                raise Failed("it isn't in Drive any more (deleted or moved)")
            if here.name != os.path.basename(copy):
                moved = os.path.join(tmp, here.name)
                os.replace(copy, moved)
                copy = moved
            session.upload(copy, s["parent"])
            for wait in LIST_WAITS:  # Drive's list may be a moment behind the upload
                node = next((n for n in session.list(s["parent"]) if n.uid == s["uid"]), None)
                if node is not None and node.rev != s["rev"]:
                    break
                time.sleep(wait)
            else:
                if not want:
                    return  # nothing changed on Drive (same content), keep what we have
                raise Failed("Proton Drive took the upload but still lists the old version of the file")
            old = self._cached_name(s)
            with self._lock:
                s["rev"], s["size"] = node.rev, node.size or os.path.getsize(copy)
            os.replace(copy, self._cached_name(s))
            if os.path.exists(old):
                os.unlink(old)
            self._read_tags(s, self._cached_name(s))
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def index(self, stop=None):
        """Reads the tags of every song not read yet (one at a time, pausing while someone streams), then updates the Drive index."""
        with self._work:
            self.indexing = True
            try:
                done, tried = 0, set()
                for sid in self._to_index(tried):
                    if stop is not None and stop.is_set():
                        break
                    tried.add(sid)
                    waited = 0
                    while self.busy() and waited < 300:
                        time.sleep(1)
                        waited += 1
                    s = self.songs.get(sid)
                    if s is None:
                        continue
                    want = s.get("want")
                    step = "read"
                    try:
                        if self._needs_file(s):
                            path = self.wait_file(s)
                            info = self._read_tags(s, path)
                            if "gain" not in s:  # even loudness: measured once while the file is here anyway
                                gain = tags.loudness(path)
                                with self._lock:
                                    s["gain"] = gain  # None: couldn't be measured (not tried again)
                            missing = self.hub.store.settings(self.owner).get("writeTags", True)
                            if missing or want:
                                step = "write"
                                self._write_missing(s, path, info, want, missing)
                        self._lyrics_file(s)
                    except Failed as e:
                        if e.signed_out:
                            self._signed_out(e)
                            raise  # what you asked to write stays for when Proton is connected again
                        if want:
                            self.write_failed += 1  # the app shows it again: it can be asked for once more
                            with self._lock:
                                s.pop("want", None)
                            self._note(f"Couldn't write your details into {s['path']}: {e}", "write")
                        elif step == "write":
                            # Read fine, only the missing details couldn't go into the file: kept as read, not downloaded again
                            # at every pass for the same failure (tried again when the file changes).
                            self._note(f"Couldn't write the missing details into {s['path']}: {e}", "write")
                            with self._lock:
                                s["tagged"] = s["rev"]
                                self._dirty_drive = True
                        else:
                            self._note(f"Couldn't read {s['path']}: {e}", "scan")
                        continue  # read again next time
                    with self._lock:
                        if want and want.get("coverFrom"):
                            s["coverFrom"] = want["coverFrom"]  # the apps see which cover the file holds now
                        s.pop("want", None)  # written (or already so)
                        s["tagged"] = s["rev"]
                        self._dirty_drive = True
                    done += 1
                    if done % 10 == 1:
                        self.save()
                self.save()
                self._tidy_uploads()
                self.send_index()
            finally:
                self.indexing = False

    def _to_index(self, tried):
        """
        Songs to read or write, asked for again after each round. What you ask to write goes before the rest of the round (a long
        pass, such as measuring every song once, doesn't keep it waiting) and is done in this pass.
        """
        while True:
            todo = [s for s in self.list() if s["id"] not in tried and (self._needs_file(s) or self._lrc_changed(s))]
            if not todo:
                return
            # Songs not read yet (new, changed, no length) before those that only wait to be measured, so a new song gets its
            # details in minutes, not after a pass over the whole library.
            todo = [s["id"] for s in sorted(todo, key=lambda s: 0 if self._unread(s) else 1)]
            for sid in todo:
                while True:
                    with self._lock:
                        wanted = next((x["id"] for x in self.songs.values() if x.get("want") and x["id"] not in tried), None)
                    if wanted is None:
                        break
                    yield wanted
                if sid not in tried:
                    yield sid

    def _needs_file(self, s):
        return self._unread(s) or (s.get("cover") and not self._cover_file(s)) or "gain" not in s

    def _unread(self, s):
        return s.get("tagged") != s["rev"] or bool(s.get("want")) or (not s.get("duration") and s.get("lengthTried") != s["rev"])

    def _lrc_of(self, s):
        return self.lrcs.get(s["path"].rsplit(".", 1)[0].lower())

    def _lrc_changed(self, s):
        lrc = self._lrc_of(s)
        return (lrc and s.get("lrcRev") != lrc[1]) or (not lrc and "lrc" in s)

    def _lyrics_file(self, s):
        """An .lrc file next to the song (same name) holds its lyrics: kept here, taken again when it changes."""
        lrc = self._lrc_of(s)
        if not lrc:
            with self._lock:
                s.pop("lrc", None)
                s.pop("lrcRev", None)
            return
        if s.get("lrcRev") == lrc[1]:
            return
        session = self.hub.session(self.owner)
        tmp = tempfile.mkdtemp(prefix=".lrc-", dir=self.cache_dir)
        try:
            session.finish(session.download(lrc[0], tmp), timeout=120)
            got = next((os.path.join(tmp, n) for n in os.listdir(tmp)), None)
            if not got:
                return
            with open(got, "rb") as fh:
                text = fh.read(LRC_MAX).decode("utf-8", errors="replace").lstrip("\ufeff")
            with self._lock:
                s["lrc"], s["lrcRev"] = text[:tags.LYRICS_MAX], lrc[1]
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def lyrics(self, s):
        """The song's own lyrics: its .lrc file first, then what's kept in the file; None when it has none."""
        return s.get("lrc") or s.get("lyrics")

    # ---------- telling songs by their sound (AcoustID) ----------

    def queue_identify(self, sids, key=None):
        if key:
            self.hub.store.set_settings(self.owner, acoustidKey=key)
        if not self.hub.store.settings(self.owner).get("acoustidKey"):
            raise Failed("Add your AcoustID key in Onda first.")
        with self._lock:
            if not any(x.get("identify") for x in self.songs.values()):
                self.identify_failed, self.identify_problem = 0, None  # a new round
            n = 0
            for sid in sids:
                s = self.songs.get(sid)
                if s is not None:
                    s["identify"] = 1
                    n += 1
        self.start_identify()
        return n

    def stop_identify(self):
        """Ends the round: the songs not told yet stay as they are (the one being told now still gets its answer)."""
        with self._lock:
            for s in self.songs.values():
                s.pop("identify", None)

    def forget_identified(self, sids):
        with self._lock:
            for sid in sids:
                s = self.songs.get(sid)
                if s is not None:
                    s.pop("identified", None)
        self.save()

    def start_identify(self):
        with self._lock:
            if (self._identifier and self._identifier.is_alive()) or not any(s.get("identify") for s in self.songs.values()):
                return
            self._identifier = threading.Thread(target=self._identify_queue, daemon=True)
            self._identifier.start()

    def _identify_queue(self):
        key = self.hub.store.settings(self.owner).get("acoustidKey")
        done = 0
        while True:
            with self._lock:
                sid = next((x["id"] for x in self.songs.values() if x.get("identify")), None)
            if sid is None:
                break
            s = self.songs.get(sid)
            try:
                found = self._identify(self.wait_file(s), key)
                with self._lock:
                    s["identified"] = found or {"none": True}
            except Failed as e:
                if e.signed_out:
                    self._signed_out(e)
                    break  # kept for when Proton is connected again
                if e.stop_all:  # no key that works, or no fpcalc: the rest would fail the same way
                    self._note(f"Identify by sound stopped: {e}", "identify")
                    with self._lock:
                        left = [x for x in self.songs.values() if x.get("identify")]
                        for x in left:
                            x.pop("identify", None)
                    self.identify_failed += len(left)
                    self.identify_problem = str(e)
                    break
                self.identify_failed += 1
            except Exception as e:  # noqa: BLE001 — one song that can't be told stays as it is; the queue goes on
                self.identify_failed += 1
                self._note(f"Couldn't identify {s['path'] if s else sid}: {type(e).__name__}: {e}", "identify", e)
            with self._lock:
                x = self.songs.get(sid)
                if x is not None:
                    x.pop("identify", None)
            done += 1
            if done % 20 == 1:
                self.save()
            time.sleep(float(os.environ.get("ONDA_ACOUSTID_PAUSE", "0.4")))  # AcoustID takes at most 3 lookups a second
        self.save()

    def _identify(self, path, key):
        """The song AcoustID knows this recording as (title, artist, album, score), or None. Only a fingerprint and the length are sent."""
        import subprocess
        try:
            r = subprocess.run([os.environ.get("ONDA_FPCALC", "fpcalc"), "-json", path], capture_output=True, timeout=180, stdin=subprocess.DEVNULL)
        except OSError:
            raise Failed("fpcalc (Chromaprint) isn't installed on the server.", stop_all=True)
        except subprocess.TimeoutExpired:
            raise Failed("Fingerprinting took too long.")
        try:
            fp = json.loads(r.stdout.decode(errors="replace"))
            duration, fingerprint = int(fp["duration"]), fp["fingerprint"]
        except (ValueError, KeyError, TypeError):
            raise Failed("This file couldn't be fingerprinted.")
        body = urllib.parse.urlencode({"client": key, "meta": "recordings releasegroups compress", "duration": duration,
                                       "fingerprint": fingerprint, "format": "json"}).encode()
        req = urllib.request.Request(os.environ.get("ONDA_ACOUSTID_URL", ACOUSTID), data=body, method="POST",
                                     headers={"Content-Type": "application/x-www-form-urlencoded",
                                              "User-Agent": "OndaServer (https://github.com/RealKHFan/Onda)"})
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                res = json.loads(resp.read(2_000_000).decode(errors="replace"))
        except urllib.error.HTTPError as e:
            try:
                res = json.loads(e.read(100_000).decode(errors="replace"))
            except ValueError:
                raise Failed(f"AcoustID answered {e.code}.")
        except (OSError, ValueError):
            raise Failed("AcoustID can't be reached.")
        if res.get("status") != "ok":
            err = res.get("error") or {}
            raise Failed("AcoustID: " + str(err.get("message") or "refused"), stop_all=err.get("code") in (4, 5, 6))  # bad key
        best = None
        for result in res.get("results") or []:
            score = float(result.get("score") or 0)
            if score < 0.8 or (best and score <= best["score"]):
                continue
            for rec in result.get("recordings") or []:
                artists = rec.get("artists") or []
                if not rec.get("title") or not artists:
                    continue
                groups = rec.get("releasegroups") or []
                group = next((g for g in groups if g.get("type") == "Album" and not g.get("secondarytypes")), None) or \
                    next((g for g in groups if not g.get("secondarytypes")), None) or (groups[0] if groups else {})
                best = {"title": rec["title"], "artist": "".join(a.get("name", "") + (a.get("joinphrase") or "") for a in artists).strip(),
                        "album": group.get("title") or "", "score": round(score, 3)}
                break
        return best

    # ---------- the index file in the user's Drive ----------

    def send_index(self, force=False):
        """Puts the details in Onda/onda-library.json on Drive (at most every 30 minutes unless [force])."""
        if not self._dirty_drive or (not force and time.time() - self._drive_sent < 1800):
            return
        with self._lock:
            songs = [{"uid": s["uid"], "rev": s["rev"], "path": s["path"], "cover": s.get("cover", False), **{k: s.get(k) for k in FIELDS},
                      **{k: s[k] for k in ADOPTED[len(FIELDS):] if k in s}}
                     for s in self.songs.values() if s.get("tagged") == s["rev"]]
            self._dirty_drive = False
        session = self.hub.session(self.owner)
        tmp = tempfile.mkdtemp(prefix=".idx-", dir=self.cache_dir)
        try:
            _write_json(os.path.join(tmp, DRIVE_INDEX), {"app": "Onda", "version": 1, "updated": int(time.time()), "songs": songs})
            session.make_folder(ROOT, DRIVE_FOLDER)
            session.upload(os.path.join(tmp, DRIVE_INDEX), f"{ROOT}/{DRIVE_FOLDER}")
            self._drive_sent = time.time()
        except Failed as e:
            self._dirty_drive = True
            self._note(f"Couldn't save Onda's song list ({DRIVE_INDEX}) to your Drive; it's tried again later: {e}", "write")
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def _from_drive(self):
        """The details kept in Drive's index file (uid -> details), so a new server doesn't read every song again."""
        session = self.hub.session(self.owner)
        tmp = tempfile.mkdtemp(prefix=".idx-", dir=self.cache_dir)
        try:
            session.finish(session.download(f"{ROOT}/{DRIVE_FOLDER}/{DRIVE_INDEX}", tmp), timeout=300)
            f = os.path.join(tmp, DRIVE_INDEX)
            if not os.path.isfile(f):
                return {}
            with open(f, encoding="utf-8") as fh:
                data = json.load(fh)
            return {e["uid"]: e for e in data.get("songs", []) if isinstance(e, dict) and e.get("uid")}
        except (OSError, ValueError, Failed):
            return {}
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


class Cache:
    """Downloaded songs, all users together, kept under [limit] bytes; the least recently played go first."""

    def __init__(self, root, limit):
        self.root, self.limit = root, limit
        os.makedirs(root, exist_ok=True)
        self._lock = threading.Lock()

    def trim(self):
        with self._lock:
            files = []
            for d in os.listdir(self.root):
                full = os.path.join(self.root, d)
                if not os.path.isdir(full):
                    continue
                for n in os.listdir(full):
                    f = os.path.join(full, n)
                    if not n.startswith(".") and os.path.isfile(f):
                        st = os.stat(f)
                        files.append((st.st_mtime, st.st_size, f))
            total = sum(f[1] for f in files)
            for mtime, size, f in sorted(files):
                if total <= self.limit:
                    break
                if time.time() - mtime < 600:
                    continue  # probably playing right now
                try:
                    os.unlink(f)
                    total -= size
                except OSError:
                    pass
