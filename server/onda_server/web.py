"""
The server's HTTP side: the Subsonic API that Onda (and other Subsonic apps) use to list and stream songs, the JSON API
behind the server's own page, and that page itself.
"""
import hashlib
import hmac
import json
import mimetypes
import os
import random
import threading
import time
import urllib.parse
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from . import VERSION, tags, update
from .library import COVER_MAX
from .proton import ROOT, Failed
from .store import Refused

WEB = os.path.join(os.path.dirname(__file__), "web")
STATIC = {"/": "index.html", "/index.html": "index.html", "/app.js": "app.js", "/app.css": "app.css", "/icon.png": "icon.png"}
COOKIE = "onda"


class Limiter:
    """
    Slows down guessing a user's password from one address: after 5 different wrong ones it waits a minute, then twice as
    long each time. The same wrong one again (an app still using an old password) doesn't count, so it can't lock you out.
    """

    def __init__(self):
        self._bad, self._lock = {}, threading.Lock()

    def blocked(self, key):
        with self._lock:
            return time.time() < self._bad.get(key, (0, 0, set()))[1]

    def failed(self, key, attempt):
        with self._lock:
            n, until, seen = self._bad.get(key, (0, 0, set()))
            h = hashlib.sha256(attempt.encode()).hexdigest()
            if h not in seen:
                seen.add(h)
                n += 1
                until = time.time() + min(3600, 60 * 2 ** (n - 5)) if n >= 5 else 0
            self._bad[key] = (n, until, seen)

    def ok(self, key):
        with self._lock:
            self._bad.pop(key, None)


def file_rev(s):
    return hashlib.sha1(str(s.get("rev") or "").encode()).hexdigest()[:8]


def subsonic_song(s, owner):
    out = {"id": s["id"], "parent": owner, "isDir": False, "title": s.get("title") or s["rel"], "album": s.get("album") or "",
           "artist": s.get("artist") or "", "displayAlbumArtist": s.get("albumArtist") or s.get("artist") or "",
           "track": s.get("track") or 0, "discNumber": s.get("disc") or 0, "year": s.get("year") or 0, "genre": s.get("genre") or "",
           "size": s.get("size") or 0, "suffix": s.get("suffix") or "", "duration": s.get("duration") or 0,
           "bitRate": s.get("bitRate") or 0, "path": s["rel"], "type": "music", "ondaDriveId": s["uid"],
           # The file's version (0.1.14): the apps put it in the song's address, so a file written since never mixes with
           # the old one in their caches.
           "ondaRev": file_rev(s),
           "contentType": mimetypes.types_map.get("." + (s.get("suffix") or ""), "audio/mpeg")}
    if s.get("added"):  # 0.1.18: when this server first found the file (Subsonic "created"), the apps' Date added
        out["created"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(s["added"]))
    if s.get("cover"):
        # Named with the revision its tags were read from: a picture written into the file is a new link, so the apps' image
        # caches fetch it instead of showing the one they had. getCoverArt takes the song's id with or without it.
        out["coverArt"] = s["id"] + "-" + hashlib.sha1(str(s.get("tagged") or s["rev"]).encode()).hexdigest()[:8]
    if s.get("gain"):  # OpenSubsonic: what even loudness needs, measured once on the server
        out["replayGain"] = {"trackGain": s["gain"][0], "trackPeak": s["gain"][1]}
    if s.get("lrc") or s.get("lyrics"):
        out["ondaLyrics"] = True
    for key, field in (("coverFrom", "ondaCoverFrom"), ("identified", "ondaIdentified")):
        if s.get(key):
            out[field] = s[key]
    if s.get("tagless"):
        out["ondaTagless"] = True  # its tags don't name it: the details come from its file name
    return out


def structured_lyrics(s, text):
    """OpenSubsonic structured lyrics: timed lines from LRC, else plain lines."""
    lines = tags.lrc_lines(text)
    base = {"displayArtist": s.get("artist") or "", "displayTitle": s.get("title") or "", "lang": "xxx", "offset": 0}
    if lines:
        return dict(base, synced=True, line=[{"start": ms, "value": v} for ms, v in lines])
    return dict(base, synced=False, line=[{"value": v} for v in text.splitlines()])


def make_handler(store, hub):
    limiter = Limiter()

    def problem_counts(user):
        """For the apps' badge: how many problems this user sees, and when the newest came (ms)."""
        seen = hub.problems.seen_by(user, bool((store.user(user) or {}).get("admin")))
        return {"ondaProblems": len(seen), "ondaProblemAt": seen[0]["at"] if seen else 0}

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = "OndaServer/" + VERSION

        def log_message(self, fmt, *args):
            pass  # requests carry sign-in tokens in their query: nothing is logged per request

        # ---------- plumbing ----------

        def _ip(self):
            return self.client_address[0]

        def _query(self):
            q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query, keep_blank_values=True)
            # OpenSubsonic "formPost": the same parameters in a form body (lists of renames or writes come this way).
            if self.command == "POST" and self.path.startswith("/rest/") and \
                    (self.headers.get("Content-Type") or "").startswith("application/x-www-form-urlencoded"):
                n = int(self.headers.get("Content-Length") or 0)
                if 0 < n <= 4 * 1024 * 1024:
                    q.update(urllib.parse.parse_qs(self.rfile.read(n).decode(errors="replace"), keep_blank_values=True))
                elif n:
                    self.close_connection = True  # too big: not read, so this connection can't take another request
            return {k: v[0] for k, v in q.items()}

        def _raw_body(self, limit):
            """A picture sent as the body; None (and the connection closed) when it's too big."""
            n = int(self.headers.get("Content-Length") or 0)
            if n > limit:
                self.close_connection = True
                return None
            return self.rfile.read(n) if n else b""

        @staticmethod
        def _items(q):
            """A list sent at once (items = JSON array of objects); None when none was sent."""
            if "items" not in q:
                return None
            try:
                items = json.loads(q["items"])
            except ValueError:
                return []
            return [i for i in items if isinstance(i, dict)][:5000] if isinstance(items, list) else []

        def _send(self, code, body, kind="application/json; charset=utf-8", headers=None):
            data = body if isinstance(body, bytes) else json.dumps(body, ensure_ascii=False).encode()
            self.send_response(code)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("X-Content-Type-Options", "nosniff")
            headers = dict(headers or {})
            self.send_header("Cache-Control", headers.pop("Cache-Control", "no-store"))
            for k, v in headers.items():
                self.send_header(k, v)
            if self.close_connection:
                self.send_header("Connection", "close")  # a body left unread: the client must not send more on this connection
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)

        def do_HEAD(self):
            self.do_GET()

        def do_GET(self):
            self._route()

        def do_POST(self):
            self._route()

        def do_DELETE(self):
            self._route()

        def _route(self):
            path = urllib.parse.urlsplit(self.path).path
            try:
                if path.startswith("/rest/"):
                    self._subsonic(path[6:].removesuffix(".view"))
                elif path.startswith("/api/"):
                    self._api(path[5:])
                elif path in STATIC and self.command in ("GET", "HEAD"):
                    self._static(STATIC[path])
                else:
                    self._send(404, {"error": "Not found"})
            except (BrokenPipeError, ConnectionResetError):
                pass
            except Exception as e:  # noqa: BLE001 — noted for the apps' Server problems page, then a plain answer
                hub.problems.note(f"{self.command} {path} failed: {type(e).__name__}: {e}", "web", error=e)
                self.close_connection = True  # an answer may have been half sent
                try:
                    self._send(500, {"error": "Onda Server ran into a problem; it's on the Server problems page in Onda."})
                except OSError:
                    pass

        def _static(self, name):
            with open(os.path.join(WEB, name), "rb") as f:
                data = f.read()
            kind = {"html": "text/html; charset=utf-8", "js": "text/javascript; charset=utf-8", "css": "text/css; charset=utf-8",
                    "png": "image/png"}[name.rsplit(".", 1)[1]]
            self._send(200, data, kind, {"Content-Security-Policy": "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'",
                                         "Referrer-Policy": "no-referrer"})

        # ---------- files with byte ranges ----------

        def _file(self, lib, s):
            # The file this server has, when it has it whole: its own size, not the one Drive listed (a promise of more or
            # fewer bytes than the file holds cuts the song short in the player).
            have = lib.cached(s)
            size = os.path.getsize(have) if have else s.get("size") or 0
            if not size:
                size = os.path.getsize(lib.wait_file(s))
            start, end = 0, size - 1
            rng = self.headers.get("Range", "")
            if rng.startswith("bytes="):
                a, _, b = rng[6:].split(",")[0].partition("-")
                try:
                    if a:
                        start, end = int(a), (int(b) if b else size - 1)
                    elif b:
                        start = max(0, size - int(b))
                except ValueError:
                    pass
                end = min(end, size - 1)
                if start > end:
                    return self._send(416, b"", "text/plain", {"Content-Range": f"bytes */{size}"})
            self.send_response(206 if rng else 200)
            self.send_header("Content-Type", mimetypes.types_map.get("." + s["suffix"], "application/octet-stream"))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("ETag", f'"{file_rev(s)}"')
            self.send_header("Content-Length", str(end - start + 1))
            if rng:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            if self.command == "HEAD":
                return
            try:
                for chunk in lib.chunks(s, start, end):
                    self.wfile.write(chunk)
            except Failed:
                self.close_connection = True  # the length was promised; a cut connection tells the player it failed

        # ---------- Subsonic ----------

        def _sub_ok(self, **body):
            self._send(200, {"subsonic-response": {"status": "ok", "version": "1.16.1", "type": "onda", "serverVersion": VERSION,
                                                   "openSubsonic": True, **body}})

        def _sub_err(self, code, message):
            self._send(200, {"subsonic-response": {"status": "failed", "version": "1.16.1", "type": "onda", "serverVersion": VERSION,
                                                   "openSubsonic": True, "error": {"code": code, "message": message}}})

        def _sub_user(self, q):
            name = (q.get("u") or "").lower()
            key = f"{self._ip()}|{name}"
            if limiter.blocked(key):
                return None
            real = store.password(name)
            if real is not None:
                if q.get("t") and q.get("s"):
                    good = hmac.compare_digest(hashlib.md5((real + q["s"]).encode()).hexdigest(), q["t"].lower())
                else:
                    p = q.get("p") or ""
                    if p.startswith("enc:"):
                        try:
                            p = bytes.fromhex(p[4:]).decode()
                        except ValueError:
                            p = ""
                    good = hmac.compare_digest(real.encode(), p.encode())
                if good:
                    limiter.ok(key)
                    return name
            limiter.failed(key, f"{q.get('t')}|{q.get('s')}|{q.get('p')}")
            return None

        def _subsonic(self, method):
            q = self._query()
            body = self._raw_body(COVER_MAX) if method == "ondaPutCover" and self.command == "POST" else None  # read first, always
            user = self._sub_user(q)
            if user is None:
                return self._sub_err(40, "Wrong username or password.")
            owners = [user] + store.owners_for(user)
            if method == "ping":
                return self._sub_ok()
            if method == "getLicense":
                return self._sub_ok(license={"valid": True})
            if method == "getOpenSubsonicExtensions":
                return self._sub_ok(openSubsonicExtensions=[{"name": "formPost", "versions": [1]}, {"name": "songLyrics", "versions": [1]}])
            if method == "getMusicFolders":
                return self._sub_ok(musicFolders={"musicFolder": [{"id": i + 1, "name": f"{o}'s Proton Drive"} for i, o in enumerate(owners)]})
            if method in ("search3", "getRandomSongs"):
                folder = q.get("musicFolderId")
                if folder and folder.isdigit() and 0 < int(folder) <= len(owners):
                    owners = [owners[int(folder) - 1]]
                songs = [(o, s) for o in owners for s in hub.library(o).list()]
                if method == "getRandomSongs":
                    picked = random.sample(songs, min(len(songs), max(1, min(500, int(q.get("size") or 10)))))
                    return self._sub_ok(randomSongs={"song": [subsonic_song(s, o) for o, s in picked]})
                words = (q.get("query") or "").strip().strip('"').lower().split()
                if words:
                    songs = [(o, s) for o, s in songs
                             if all(w in f"{s.get('title')} {s.get('artist')} {s.get('album')}".lower() for w in words)]
                songs.sort(key=lambda x: ((x[1].get("artist") or "").lower(), (x[1].get("album") or "").lower(), x[1].get("disc") or 0,
                                          x[1].get("track") or 0, (x[1].get("title") or "").lower(), x[1]["id"]))
                off, count = int(q.get("songOffset") or 0), min(1000, int(q.get("songCount") or 20))
                return self._sub_ok(searchResult3={"artist": [], "album": [], "song": [subsonic_song(s, o) for o, s in songs[off:off + count]]})
            if method == "getPlaylists":
                return self._sub_ok(playlists={"playlist": []})
            if method == "scrobble":
                return self._sub_ok()
            if method in ("startScan", "getScanStatus"):
                # Your own Drive folders: listed again now (new songs show by name; details follow in the background).
                if method == "startScan":
                    hub.work(user, fresh=True)  # you asked: renames made in Proton's own apps show now, not one look later
                lib = hub.library(user)
                stats = lib.stats()
                return self._sub_ok(scanStatus={"scanning": hub.scanning(user), "count": stats["songs"], "ondaIndexing": stats["indexing"],
                                                "ondaWithDetails": stats["withDetails"], "ondaProblem": stats["problem"],
                                                "ondaWriting": stats["writing"], "ondaRenaming": stats["renaming"],
                                                "ondaWritingIds": stats["writingIds"], "ondaRenamingIds": stats["renamingIds"],
                                                "ondaRenameFailed": stats["renameFailed"], "ondaWriteFailed": stats["writeFailed"],
                                                "ondaIdentifying": stats["identifying"], "ondaIdentifyFailed": stats["identifyFailed"],
                                                "ondaIdentifyProblem": stats["identifyProblem"], "ondaMeasured": stats["measured"],
                                                "ondaAcoustidKey": stats["acoustidKey"], **problem_counts(user)})
            if method == "ondaProblems":
                # The Server problems page (0.1.13): yours and the whole server's, newest first (an admin sees everyone's).
                admin = bool((store.user(user) or {}).get("admin"))
                if q.get("clear") and self.command == "POST":
                    hub.problems.clear(user, admin)
                return self._sub_ok(ondaProblems={"problem": hub.problems.seen_by(user, admin)})
            if method == "ondaPutCover":
                # A picture to write into files (0.1.7): the body is the picture; it's named by its SHA-256.
                if body is None:
                    return self._sub_err(0, "A cover can be at most 10 MB.")
                try:
                    return self._sub_ok(ondaCover=hub.library(user).put_cover(body))
                except Failed as e:
                    return self._sub_err(0, str(e))
            items = self._items(q)
            if items is not None and method in ("ondaWriteTags", "ondaRename", "ondaIdentify"):
                return self._batch(method, user, q, items)
            if method == "ondaWriteTags":
                # Write details into a file: only songs in your own Drive. Queued; the background pass writes and uploads them.
                lib = hub.library(user)
                if not lib.get(q.get("id")):
                    return self._sub_err(50, "Only songs in your own Proton Drive can be changed.")
                try:
                    lib.want_tags(q["id"], q)
                except Failed as e:
                    return self._sub_err(0, str(e))
                hub.write_soon(user)  # not a scan: hundreds of these would list your whole Drive again each time
                return self._sub_ok(scanStatus={"scanning": hub.scanning(user), "count": lib.stats()["songs"],
                                                "ondaWriting": lib.stats()["writing"]})
            if method == "ondaRename":
                # Rename files: only songs in your own Drive (not ones another user shares with you).
                lib = hub.library(user)
                if not lib.get(q.get("id")):
                    return self._sub_err(50, "Only songs in your own Proton Drive can be renamed.")
                try:
                    if q.get("queue"):  # in the background (0.1.5): the answer comes at once
                        lib.queue_rename(q["id"], q.get("name") or "")
                        return self._sub_ok(scanStatus={"ondaRenaming": lib.stats()["renaming"]})
                    return self._sub_ok(song=subsonic_song(lib.rename(q["id"], q.get("name") or ""), user))
                except Failed as e:
                    return self._sub_err(0, str(e))
            if method in ("getSong", "stream", "download", "getCoverArt", "getPlaylist", "getLyricsBySongId"):
                if method == "getCoverArt":
                    q["id"] = (q.get("id") or "").split("-", 1)[0]
                found = next(((o, hub.library(o)) for o in owners if hub.library(o).get(q.get("id"))), None)
                if found is None:
                    return self._sub_err(70, "Not found.")
                owner, lib = found
                s = lib.get(q["id"])
                if method == "getSong":
                    return self._sub_ok(song=subsonic_song(s, owner))
                if method == "getLyricsBySongId":
                    text = lib.lyrics(s)
                    return self._sub_ok(lyricsList={"structuredLyrics": [structured_lyrics(s, text)] if text else []})
                if method == "getCoverArt":
                    f = lib.cover(s)
                    if not f:
                        return self._send(404, b"", "text/plain")
                    with open(f, "rb") as fh:
                        return self._send(200, fh.read(), "image/png" if f.endswith(".png") else "image/jpeg",
                                          {"Cache-Control": "private, max-age=86400"})
                if method in ("stream", "download"):
                    try:
                        return self._file(lib, s)
                    except Failed as e:
                        return self._sub_err(0, str(e))
            return self._sub_err(0, f"{method} isn't supported by Onda Server.")

        def _batch(self, method, user, q, items):
            """A whole list at once (0.1.7): queued, answered at once; what couldn't be taken comes back in ondaRefused."""
            lib = hub.library(user)
            refused = []
            if method == "ondaIdentify":
                ids = [i.get("id") for i in items if lib.get(i.get("id"))]
                refused = [{"id": i.get("id"), "message": "Only songs in your own Proton Drive."} for i in items if not lib.get(i.get("id"))]
                if q.get("stop"):
                    lib.stop_identify()
                elif q.get("forget"):
                    lib.forget_identified(ids)
                else:
                    try:
                        lib.queue_identify(ids, (q.get("key") or "").strip()[:100] or None)
                    except Failed as e:
                        return self._sub_err(0, str(e))
                stats = lib.stats()
                return self._sub_ok(scanStatus={"ondaIdentifying": stats["identifying"]}, ondaRefused=refused)
            for it in items:
                sid = it.get("id")
                if not lib.get(sid):
                    refused.append({"id": sid, "message": "Only songs in your own Proton Drive can be changed."})
                    continue
                try:
                    if method == "ondaWriteTags":
                        lib.want_tags(sid, it)
                    else:
                        lib.queue_rename(sid, it.get("name") or "")
                except Failed as e:
                    refused.append({"id": sid, "message": str(e)})
            stats = lib.stats()
            if method == "ondaWriteTags":
                hub.write_soon(user)
                return self._sub_ok(scanStatus={"ondaWriting": stats["writing"]}, ondaRefused=refused)
            return self._sub_ok(scanStatus={"ondaRenaming": stats["renaming"]}, ondaRefused=refused)

        # ---------- the page's API ----------

        def _token(self):
            auth = self.headers.get("Authorization", "")
            if auth.startswith("Bearer "):
                return auth[7:]
            c = SimpleCookie(self.headers.get("Cookie", ""))
            return c[COOKIE].value if COOKIE in c else None

        def _body(self):
            if "application/json" not in (self.headers.get("Content-Type") or ""):
                raise Refused("Send JSON.")  # also keeps other websites from posting forms here
            n = int(self.headers.get("Content-Length") or 0)
            if n > 65536:
                raise Refused("Too much.")
            return json.loads(self.rfile.read(n) or b"{}") if n else {}

        def _signed_in(self, name, device):
            token = store.new_token(name, device)
            self._send(200, {"name": name, "token": token},
                       headers={"Set-Cookie": f"{COOKIE}={token}; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000"})

        def _api(self, path):
            try:
                body = self._body() if self.command in ("POST", "DELETE") else {}
                self._api_route(path, body)
            except Refused as e:
                self._send(400, {"error": str(e)})
            except Failed as e:
                self._send(502, {"error": str(e)})
            except (ValueError, KeyError, TypeError):
                self._send(400, {"error": "That request didn't make sense."})

        def _api_route(self, path, body):
            m = self.command
            if path == "status" and m == "GET":
                return self._send(200, {"version": VERSION, "setup": not store.has_users()})
            if path == "setup" and m == "POST":
                if store.has_users():
                    raise Refused("The server is already set up.")
                name = store.add_user(body.get("name"), body.get("password"), admin=True)
                return self._signed_in(name, body.get("device") or "Browser")
            if path == "login" and m == "POST":
                name = (body.get("name") or "").strip().lower()
                key = f"{self._ip()}|{name}"
                if limiter.blocked(key):
                    return self._send(429, {"error": "Too many tries. Wait a minute."})
                if not store.check(name, body.get("password")):
                    limiter.failed(key, body.get("password") or "")
                    return self._send(401, {"error": "Wrong name or password."})
                limiter.ok(key)
                return self._signed_in(name, body.get("device") or "Browser")
            me = store.token_user(self._token())
            if me is None:
                return self._send(401, {"error": "Sign in first."})
            user = store.user(me)
            if path == "logout" and m == "POST":
                store.drop_token(self._token())
                return self._send(200, {}, headers={"Set-Cookie": f"{COOKIE}=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"})
            if path == "me" and m == "GET":
                return self._send(200, self._me(me, user))
            if path == "me" and m == "POST":
                if "writeTags" in body:
                    store.set_settings(me, writeTags=bool(body["writeTags"]))
                if "password" in body:
                    if not store.check(me, body.get("old")):
                        raise Refused("Your current password is wrong.")
                    store.set_password(me, body["password"])
                    return self._signed_in(me, "Browser")
                return self._send(200, self._me(me, user))
            if path == "proton/connect" and m == "POST":
                return self._send(200, {"signInUrl": hub.connect(me)})
            if path == "proton/cancel" and m == "POST":
                hub.session(me).cancel_sign_in()
                return self._send(200, {})
            if path == "proton/disconnect" and m == "POST":
                hub.disconnect(me)
                return self._send(200, {})
            if path == "proton/folders" and m == "GET":
                where = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).get("path", [ROOT])[0]
                if not where.startswith(ROOT):
                    raise Refused("Folders are inside My files.")
                nodes = hub.session(me).list(where)
                return self._send(200, {"path": where, "folders": sorted((n.name for n in nodes if n.folder), key=str.lower),
                                        "songs": sum(1 for n in nodes if not n.folder)})
            if path == "folders" and m == "POST":
                folders = [f.rstrip("/") for f in body.get("folders", []) if isinstance(f, str)]
                if any(not (f == ROOT or f.startswith(ROOT + "/")) or "/../" in f + "/" for f in folders):
                    raise Refused("Folders are inside My files.")
                store.set_settings(me, folders=list(dict.fromkeys(folders)))
                hub.work(me)
                return self._send(200, self._me(me, user))
            if path == "scan" and m == "POST":
                hub.work(me, fresh=True)
                return self._send(200, {})
            if path.startswith("devices/") and m == "DELETE":
                store.drop_device(me, path[8:])
                return self._send(200, {})
            if path.startswith("users") or path == "update":
                if not user["admin"]:
                    return self._send(403, {"error": "Only an admin can do that."})
                if path == "update":
                    if m == "POST" and not update.request(hub.data):
                        raise Refused("The button isn't set up on this machine yet: run onda-update.sh --install once (see Server update).")
                    return self._send(200, {"version": VERSION, **update.page(hub.data)})
                return self._users(path, m, body, me)
            self._send(404, {"error": "Not found"})

        def _me(self, me, user):
            settings = store.settings(me)
            return {"name": me, "admin": user["admin"], "version": VERSION, "proton": hub.status(me), "folders": settings["folders"],
                    "writeTags": settings["writeTags"], "library": hub.library(me).stats(),
                    "shared": [{"owner": o, "songs": len(hub.library(o).list())} for o in store.owners_for(me)],
                    "devices": store.devices(me)}

        def _users(self, path, m, body, me):
            if path == "users" and m == "GET":
                return self._send(200, [{**u, "proton": hub.status(u["name"])["proton"], "songs": len(hub.library(u["name"]).list()),
                                         "listensTo": store.owners_for(u["name"])} for u in store.users()])
            if path == "users" and m == "POST":
                name = store.add_user(body.get("name"), body.get("password"), bool(body.get("admin")))
                store.set_listens(name, body.get("listensTo") or [])
                return self._send(200, {"name": name})
            name = urllib.parse.unquote(path[6:]).split("/")[0]
            if not store.user(name):
                return self._send(404, {"error": "No such user."})
            if path.endswith("/disconnect") and m == "POST":
                hub.disconnect(name)
                return self._send(200, {})
            if m == "POST":
                if body.get("password"):
                    store.set_password(name, body["password"])
                if "admin" in body:
                    store.set_admin(name, bool(body["admin"]))
                if "listensTo" in body:
                    store.set_listens(name, body["listensTo"])
                return self._send(200, {})
            if m == "DELETE":
                if name == me:
                    raise Refused("You can't delete yourself.")
                store.delete_user(name)
                hub.remove(name)
                return self._send(200, {})
            self._send(404, {"error": "Not found"})

    return Handler


def serve(store, hub, port):
    server = ThreadingHTTPServer(("0.0.0.0", port), make_handler(store, hub))
    server.daemon_threads = True
    return server
