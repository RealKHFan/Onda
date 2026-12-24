"""What went wrong on the server, kept for the apps' Problems page: the newest 200 of the last two weeks, in <data>/problems.json."""
import json
import os
import threading
import time
import traceback

KEEP = 200
MAX_AGE = 14 * 24 * 3600  # seconds
SAME_WITHIN = 3600  # the same problem again within an hour counts up instead of adding a line


class Problems:
    def __init__(self, data):
        self.path = os.path.join(data, "problems.json")
        self._lock = threading.Lock()
        try:
            with open(self.path, encoding="utf-8") as f:
                self.items = [i for i in json.load(f).get("items", []) if isinstance(i, dict)][-KEEP:]
        except (OSError, ValueError, AttributeError):
            self.items = []

    def note(self, what, where="server", user=None, error=None):
        """Keeps a problem: [what] in plain words, [where] it happened (scan, rename, write, identify, web, server), whose library
        ([user], None for the whole server) and the [error]'s traceback when there is one."""
        detail = "".join(traceback.format_exception(type(error), error, error.__traceback__))[-4000:] if error is not None else ""
        now = int(time.time() * 1000)
        what = str(what)[:500]
        with self._lock:
            last = next((i for i in reversed(self.items) if i["where"] == where and i["user"] == user and i["what"] == what), None)
            if last is not None and now - last["at"] < SAME_WITHIN * 1000:
                last.update(at=now, times=last.get("times", 1) + 1, detail=detail or last.get("detail", ""))
            else:
                self.items.append({"at": now, "where": where, "what": what, "user": user, "detail": detail, "times": 1})
                del self.items[:-KEEP]
            self._drop_old(now)
            self._save()
        print(f"Problem ({where}{', ' + user if user else ''}): {what}", flush=True)  # also in the container's log

    def seen_by(self, user, admin):
        """Newest first: yours and the whole server's; an admin sees everyone's."""
        with self._lock:
            self._drop_old(int(time.time() * 1000))
            seen = [dict(i) for i in reversed(self.items) if admin or i["user"] in (None, user)]
        return sorted(seen, key=lambda i: i["at"], reverse=True)  # one seen again moves up

    def clear(self, user, admin):
        """Clears what [user] sees: their own and, for an admin, everything."""
        with self._lock:
            self.items = [i for i in self.items if not (admin or i["user"] == user)]
            self._save()

    def _drop_old(self, now):
        self.items = [i for i in self.items if i["at"] > now - MAX_AGE * 1000]

    def _save(self):
        tmp = self.path + ".tmp"
        try:
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump({"items": self.items}, f)
            os.replace(tmp, self.path)
        except OSError:
            pass  # a full or read-only disk: the list still shows until a restart
