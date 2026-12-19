"""
One user's Proton Drive, through Proton's official command-line tool (proton-drive). The user signs in on Proton's own
page in a browser; the server never sees a Proton password. The tool keeps each user's sign-in in that user's own
password store (its documented "pass" option: encrypted with a GnuPG key of that user's), so users never share a session.
"""
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time

ROOT = "/my-files"
AUDIO = {"mp3", "m4a", "aac", "flac", "ogg", "oga", "opus", "wav", "wma", "aif", "aiff", "alac", "ape", "wv", "mka", "webm"}
IMAGES = ("cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "folder.jpeg", "folder.png", "front.jpg", "front.png")


def literal_path(local_file):
    """
    Proton's tool reads a local path with * ? [ or { in it as a pattern (to upload many files at once), so a song named
    "SawanoHiroyuki[nZk] - INERTIA.m4a" matched nothing ("No paths matched") and its details were never written. Each such
    character (and , ] }) becomes ?, which matches exactly one character: in Onda's own folder of one file, only that file,
    which the tool then uploads under its real name.
    """
    return re.sub(r"[*?\[\]{},]", "?", local_file) if re.search(r"[*?\[{]", local_file) else local_file


class Failed(Exception):
    """The tool failed; [signed_out] when it asks to sign in first; [stop_all]: the rest of a queue would fail the same way."""

    def __init__(self, message, signed_out=False, stop_all=False):
        super().__init__(message)
        self.signed_out, self.stop_all = signed_out, stop_all


class Node:
    __slots__ = ("uid", "name", "folder", "size", "rev", "sha1")

    def __init__(self, uid, name, folder, size=0, rev="", sha1=""):
        self.uid, self.name, self.folder, self.size, self.rev, self.sha1 = uid, name, folder, size, rev, sha1


def parse_list(text):
    """A folder's entries from the tool's JSON list; a name it couldn't read, with a slash, or in the trash is left out."""
    start, end = text.find("["), text.rfind("]")
    if start < 0 or end < start:
        return []
    out = []
    for o in json.loads(text[start:end + 1]):
        if not isinstance(o, dict):
            continue
        name = o.get("name") or {}
        name = name.get("value") if isinstance(name, dict) and name.get("ok") else None
        if not name or "/" in name or not o.get("uid") or o.get("trashTime"):
            continue
        rev = o.get("activeRevision") or {}
        out.append(Node(o["uid"], name, o.get("type") == "folder", int(rev.get("claimedSize") or 0), rev.get("uid") or "",
                        (rev.get("claimedDigests") or {}).get("sha1") or ""))
    return out


def is_audio(name):
    return name.rsplit(".", 1)[-1].lower() in AUDIO if "." in name else False


class Session:
    def __init__(self, cli, base, own_store=True):
        self.cli, self.base, self.own_store = cli, base, own_store
        self.home = os.path.join(base, "home")
        self._lock = threading.Lock()
        self._ready = False
        self.sign_in_url = None
        self.sign_in_state = "idle"  # idle, waiting, done, failed
        self._sign_in = None

    def forget_names(self):
        """
        Proton's tool keeps the names of the files it has seen and only learns of a rename made elsewhere (Proton's own apps, your
        PC) from Drive's events, so a list can show a file under its old name. Its names are dropped (never its keys: those are a
        separate file) and read again from Drive at the next list.
        """
        for end in ("", "-wal", "-shm"):
            try:
                os.remove(os.path.join(self.base, "proton", "cache-entities.sqlite" + end))
            except OSError:
                pass

    # ---------- the user's own password store ----------

    def _start(self):
        with self._lock:
            if self._ready or not self.own_store:
                return
            for d in (self.home, os.path.join(self.base, "gnupg")):
                os.makedirs(d, mode=0o700, exist_ok=True)
            if not os.path.exists(os.path.join(self.base, "pass", ".gpg-id")):
                env = self._env()
                gpg = ["gpg", "--batch", "--quiet"]
                subprocess.run(gpg + ["--passphrase", "", "--quick-gen-key", "Onda Server", "default", "default", "never"], env=env,
                               check=True, capture_output=True)
                keys = subprocess.run(gpg + ["--list-keys", "--with-colons"], env=env, check=True, capture_output=True, text=True).stdout
                fpr = next(l.split(":")[9] for l in keys.splitlines() if l.startswith("fpr:"))
                subprocess.run(["pass", "init", fpr], env=env, check=True, capture_output=True)
            self._ready = True

    def stop(self):
        self.cancel_sign_in()
        if self.own_store and os.path.isdir(os.path.join(self.base, "gnupg")):
            subprocess.run(["gpgconf", "--kill", "gpg-agent"], env=self._env(), capture_output=True)

    def _env(self):
        env = {"PATH": os.environ.get("PATH", "/usr/local/bin:/usr/bin:/bin"), "HOME": self.home, "LANG": "C.UTF-8",
               "GNUPGHOME": os.path.join(self.base, "gnupg"), "PASSWORD_STORE_DIR": os.path.join(self.base, "pass"),
               "PROTON_DRIVE_CREDENTIALS_STORE": "pass", "PROTON_DRIVE_CACHE_DIR": os.path.join(self.base, "proton"),
               "PROTON_DRIVE_LOG_LEVEL": "WARNING"}
        for k, v in os.environ.items():
            if k in ("HTTPS_PROXY", "NODE_EXTRA_CA_CERTS", "SSL_CERT_FILE") or k.startswith("ONDA_FAKE_"):
                env[k] = v
        return env

    # ---------- running the tool ----------

    def popen(self, *args, stderr=subprocess.PIPE):
        self._start()
        return subprocess.Popen([self.cli, *args, "--json"], env=self._env(), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=stderr)

    @staticmethod
    def failure(err, code):
        said = next((l.strip() for l in reversed(err.decode(errors="replace").splitlines()) if l.strip()), "")
        said = said or f"The Proton Drive tool stopped ({code})."
        return Failed(said, signed_out="login first" in said.lower() or "not logged in" in said.lower())

    def run(self, *args, timeout=120):
        p = self.popen(*args)
        try:
            out, err = p.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            p.kill()
            p.communicate()
            raise Failed("Proton Drive didn't answer in time.")
        if p.returncode != 0:
            raise self.failure(err, p.returncode)
        return out.decode(errors="replace")

    def list(self, path):
        return parse_list(self.run("filesystem", "list", path))

    def signed_in(self):
        """True or False; raises Failed when Drive can't be reached for another reason."""
        try:
            self.run("filesystem", "list", ROOT, timeout=60)
            return True
        except Failed as e:
            if e.signed_out:
                return False
            raise

    def download(self, path, folder):
        """Starts downloading [path] into [folder]; the file grows there while the tool runs (it writes in order). See [finish]."""
        self._start()
        err = tempfile.TemporaryFile()  # read at the end: a pipe nobody reads during the download could fill up and stall it
        p = subprocess.Popen([self.cli, "filesystem", "download", path, folder, "--file-conflict-strategy", "remove", "--json"],
                             env=self._env(), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=err)
        p.errfile = err
        return p

    def finish(self, p, timeout=None):
        """Waits for a [download]; raises Failed with what the tool said when it failed."""
        try:
            p.wait(timeout)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()
        p.errfile.seek(0)
        err = p.errfile.read()
        p.errfile.close()
        if p.returncode != 0:
            raise self.failure(err, p.returncode)

    def upload(self, local_file, parent):
        """Uploads a changed song as a new revision of the one with the same name (Drive keeps the old one)."""
        self.run("filesystem", "upload", literal_path(local_file), parent, "--file-conflict-strategy", "create-new-revision",
                 "--skip-thumbnails", timeout=900)

    def rename(self, path, name):
        """Renames a file or folder in place (Drive keeps its id); a name differing only in case goes through a temporary one."""
        if name.lower() == path.rsplit("/", 1)[-1].lower():
            temp = f".onda-{int(time.time() * 1000)}-{name}"
            self.run("filesystem", "rename", path, temp)
            path = path.rsplit("/", 1)[0] + "/" + temp
        self.run("filesystem", "rename", path, name)

    def make_folder(self, parent, name):
        try:
            self.run("filesystem", "create-folder", parent, name)
        except Failed as e:
            if e.signed_out or not any(n.folder and n.name == name for n in self.list(parent)):
                raise

    # ---------- signing in on Proton's page ----------

    def start_sign_in(self):
        """Starts the tool's browser sign-in; returns Proton's sign-in link for the user to open."""
        self.cancel_sign_in()
        p = self.popen("auth", "login", stderr=subprocess.DEVNULL)
        self._sign_in, self.sign_in_url, self.sign_in_state = p, None, "waiting"
        got = threading.Event()

        def watch():
            try:
                for line in p.stdout:
                    try:
                        url = json.loads(line).get("signInUrl")
                    except (ValueError, AttributeError):
                        continue
                    if url and url.startswith("https://"):
                        self.sign_in_url = url
                        got.set()
                try:
                    code = p.wait(timeout=900)
                except subprocess.TimeoutExpired:
                    p.kill()
                    code = -1
                if self._sign_in is p:
                    self.sign_in_state = "done" if code == 0 else "failed"
                    self.sign_in_url = None
            finally:
                p.stdout.close()
                got.set()

        threading.Thread(target=watch, daemon=True).start()
        got.wait(60)
        if not self.sign_in_url:
            self.cancel_sign_in()
            raise Failed("Proton Drive didn't give a sign-in link. Check the server's internet connection.")
        return self.sign_in_url

    def cancel_sign_in(self):
        p, self._sign_in = self._sign_in, None
        if p and p.poll() is None:
            p.kill()
        self.sign_in_url = None
        if self.sign_in_state == "waiting":
            self.sign_in_state = "idle"

    def sign_out(self):
        self.cancel_sign_in()
        try:
            self.run("auth", "logout", timeout=60)
        except Failed:
            pass  # already signed out
        shutil.rmtree(os.path.join(self.base, "proton"), ignore_errors=True)
