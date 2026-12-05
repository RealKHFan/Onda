"""Users, sign-ins and who may listen to whose library, in one SQLite file next to the server's key."""
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import threading
import time

from cryptography.fernet import Fernet

NAME = re.compile(r"^[a-z0-9][a-z0-9._-]{0,31}$")
DEFAULTS = {"folders": [], "writeTags": True}


class Refused(ValueError):
    """Something a user asked for that isn't allowed; the message is shown as is."""


def _hash(token):
    return hashlib.sha256(token.encode()).hexdigest()


class Store:
    def __init__(self, data_dir):
        os.makedirs(data_dir, exist_ok=True)
        key_file = os.path.join(data_dir, "secret.key")
        if not os.path.exists(key_file):
            with os.fdopen(os.open(key_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as f:
                f.write(Fernet.generate_key())
        with open(key_file, "rb") as f:
            # Passwords are kept encrypted, not hashed: Subsonic apps (Onda included) sign in with md5(password + salt).
            self._fernet = Fernet(f.read())
        self._db = sqlite3.connect(os.path.join(data_dir, "onda.db"), check_same_thread=False)
        self._lock = threading.Lock()
        with self._lock, self._db:
            self._db.executescript("""
                create table if not exists users(name text primary key, password blob not null, admin int not null default 0,
                    created int not null, settings text not null default '{}');
                create table if not exists tokens(hash text primary key, name text not null, device text not null,
                    created int not null, used int not null);
                create table if not exists shares(owner text not null, viewer text not null, primary key(owner, viewer));
            """)

    def close(self):
        self._db.close()

    def _q(self, sql, *args):
        with self._lock, self._db:
            return self._db.execute(sql, args).fetchall()

    # ---------- users ----------

    def has_users(self):
        return bool(self._q("select 1 from users limit 1"))

    def add_user(self, name, password, admin=False):
        name = (name or "").strip().lower()
        if not NAME.match(name):
            raise Refused("Names use a–z, 0–9, dot, dash or underscore (up to 32).")
        self._check_password(password)
        if self.user(name):
            raise Refused(f"There is already a user called {name}.")
        self._q("insert into users values(?,?,?,?,?)", name, self._fernet.encrypt(password.encode()), int(admin), int(time.time()),
                json.dumps(DEFAULTS))
        return name

    @staticmethod
    def _check_password(password):
        if not password or len(password) < 8:
            raise Refused("Passwords need at least 8 characters.")

    def user(self, name):
        rows = self._q("select name, admin, created from users where name = ?", (name or "").lower())
        return {"name": rows[0][0], "admin": bool(rows[0][1]), "created": rows[0][2]} if rows else None

    def users(self):
        return [{"name": n, "admin": bool(a), "created": c} for n, a, c in self._q("select name, admin, created from users order by name")]

    def password(self, name):
        """The password itself, for checking a Subsonic token; None for an unknown user."""
        rows = self._q("select password from users where name = ?", (name or "").lower())
        return self._fernet.decrypt(rows[0][0]).decode() if rows else None

    def check(self, name, password):
        real = self.password(name)
        # Compared in constant time, and an unknown name costs the same as a wrong password.
        return hmac.compare_digest((real or "\0").encode(), (password or "").encode()) and real is not None

    def set_password(self, name, password):
        self._check_password(password)
        self._q("update users set password = ? where name = ?", self._fernet.encrypt(password.encode()), name)
        self.drop_tokens(name)

    def _admins(self):
        return [u["name"] for u in self.users() if u["admin"]]

    def set_admin(self, name, admin):
        if not admin and self._admins() == [name]:
            raise Refused("The server needs at least one admin.")
        self._q("update users set admin = ? where name = ?", int(admin), name)

    def delete_user(self, name):
        if self._admins() == [name]:
            raise Refused("The server needs at least one admin.")
        for sql in ("delete from users where name = ?", "delete from tokens where name = ?",
                    "delete from shares where owner = ?1 or viewer = ?1"):
            self._q(sql, name)

    def settings(self, name):
        rows = self._q("select settings from users where name = ?", name)
        return dict(DEFAULTS, **json.loads(rows[0][0])) if rows else dict(DEFAULTS)

    def set_settings(self, name, **changes):
        s = self.settings(name)
        s.update(changes)
        self._q("update users set settings = ? where name = ?", json.dumps(s), name)
        return s

    # ---------- sign-ins (one token per device; only its hash is kept) ----------

    def new_token(self, name, device):
        token = secrets.token_urlsafe(32)
        now = int(time.time())
        self._q("insert into tokens values(?,?,?,?,?)", _hash(token), name, (device or "Browser")[:60], now, now)
        return token

    def token_user(self, token):
        if not token:
            return None
        h = _hash(token)
        rows = self._q("select name, used from tokens where hash = ?", h)
        if not rows:
            return None
        if time.time() - rows[0][1] > 3600:
            self._q("update tokens set used = ? where hash = ?", int(time.time()), h)
        return rows[0][0]

    def drop_token(self, token):
        self._q("delete from tokens where hash = ?", _hash(token or ""))

    def drop_tokens(self, name):
        self._q("delete from tokens where name = ?", name)

    def devices(self, name):
        return [{"id": h[:16], "device": d, "created": c, "used": u}
                for h, d, c, u in self._q("select hash, device, created, used from tokens where name = ? order by used desc", name)]

    def drop_device(self, name, device_id):
        for (h,) in self._q("select hash from tokens where name = ?", name):
            if h[:16] == device_id:
                self._q("delete from tokens where hash = ?", h)

    # ---------- shared libraries: a viewer may listen to an owner's songs ----------

    def owners_for(self, viewer):
        return [o for (o,) in self._q("select owner from shares where viewer = ? order by owner", viewer)]

    def set_listens(self, viewer, owners):
        known = {u["name"] for u in self.users()}
        self._q("delete from shares where viewer = ?", viewer)
        for o in sorted(set(owners) & known - {viewer}):
            self._q("insert into shares values(?,?)", o, viewer)
