#!/usr/bin/env python3
"""A stand-in for Proton's proton-drive tool in tests: "My files" is the folder in ONDA_FAKE_DRIVE; output mimics the tool's JSON."""
import hashlib
import json
import re
import glob
import os
import shutil
import sys
import time

ROOT = os.environ["ONDA_FAKE_DRIVE"]
SESSION = os.path.join(os.environ.get("PROTON_DRIVE_CACHE_DIR", "/tmp"), "fake-session")
SLOW = float(os.environ.get("ONDA_FAKE_SLOW", "0"))


def local(path):
    if path != "/my-files" and not path.startswith("/my-files/"):
        fail("Invalid path")
    return os.path.join(ROOT, path[len("/my-files/"):]) if path != "/my-files" else ROOT


def fail(message, code=1):
    print(message, file=sys.stderr)
    sys.exit(code)


UIDS = os.path.join(os.path.dirname(ROOT), "uids.json")  # like Drive, a renamed file keeps its id


def uids():
    try:
        with open(UIDS) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def uid_of(rel):
    return uids().get(rel) or "vol~" + hashlib.sha1(rel.encode()).hexdigest()[:16]


def node(path, name):
    full = os.path.join(path, name)
    rel = os.path.relpath(full, ROOT)
    o = {"uid": uid_of(rel), "name": {"ok": True, "value": name},
         "type": "folder" if os.path.isdir(full) else "file"}
    if not os.path.isdir(full):
        with open(full, "rb") as f:
            data = f.read()
        o["activeRevision"] = {"uid": "rev~" + hashlib.sha1(data).hexdigest()[:12], "claimedSize": len(data),
                               "claimedDigests": {"sha1": hashlib.sha1(data).hexdigest(), "sha1Verified": True}}
    return o


# With ONDA_FAKE_NAME_CACHE, like the real tool: names it has seen are kept (its entities cache) and listed from there; a rename made
# elsewhere reaches it through Drive's events, which it takes in while a list runs (here: after printing, the late case). Its own
# renames it knows at once.
NAMES = os.path.join(os.path.dirname(SESSION), "fake-names.json")


def kept_names():
    if not os.environ.get("ONDA_FAKE_NAME_CACHE"):
        return None
    try:
        with open(NAMES) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def keep_names(names):
    if names is not None:
        with open(NAMES, "w") as f:
            json.dump(names, f)


def main(args):
    args = [a for a in args if a not in ("--json", "-j")]
    if args[:2] == ["auth", "login"]:
        if os.environ.get("ONDA_FAKE_NO_LINK"):
            fail("Unable to connect. Is the computer able to access the url?")
        print(json.dumps({"signInUrl": "https://account.proton.me/desktop/login?app=drive#payload=fake"}), flush=True)
        approve = os.path.join(os.path.dirname(ROOT), "approve")
        for _ in range(600):
            if os.path.exists(approve):
                os.makedirs(os.path.dirname(SESSION), exist_ok=True)
                open(SESSION, "w").close()
                print(json.dumps({"loggedIn": True}))
                return
            time.sleep(0.1)
        fail("Timed out")
    if args[:2] == ["auth", "logout"]:
        if os.path.exists(SESSION):
            os.unlink(SESSION)
        return
    if not os.path.exists(SESSION):
        fail("You need to login first")
    cmd, rest = args[1], args[2:]
    if cmd == "list":
        path = local(rest[0])
        if not os.path.isdir(path):
            fail(f"Node not found: {rest[0]}")
        names = kept_names()
        nodes = [node(path, n) for n in sorted(os.listdir(path))]
        shown = [dict(o, name={"ok": True, "value": names.get(o["uid"], o["name"]["value"])}) if names is not None else o for o in nodes]
        print("[" + ",".join(json.dumps(o) for o in shown) + "]")
        if names is not None:
            keep_names({**names, **{o["uid"]: o["name"]["value"] for o in nodes}})  # the events arrive: next list has them
    elif cmd == "download":
        src, dest = local(rest[0]), rest[1]
        if not os.path.isfile(src):
            fail(f"Node not found: {rest[0]}")
        broken = os.environ.get("ONDA_FAKE_FAIL")
        target = os.path.join(dest, os.path.basename(src))
        with open(src, "rb") as f, open(target, "wb") as out:
            while True:
                chunk = f.read(4096)
                if not chunk:
                    break
                out.write(chunk)
                out.flush()
                time.sleep(SLOW)
                if broken and broken in src and f.tell() > 8192:
                    out.close()
                    os.unlink(target)  # like the tool: a failed download leaves nothing
                    fail("Download failed: the file didn't match its checksum")
    elif cmd == "upload":
        src, parent = rest[0], local(rest[1])
        if re.search(r"[*?\[{]", src):  # like the real tool: a local path that looks like a pattern is one
            found = sorted(glob.glob(src))
            if not found:
                fail(f"No paths matched: {src}")
            src = found[0]
        if not os.path.isdir(parent):
            fail(f"Node not found: {rest[1]}")
        shutil.copyfile(src, os.path.join(parent, os.path.basename(src)))
        with open(os.path.join(os.path.dirname(ROOT), "uploads.log"), "a") as log:
            log.write(rest[1] + "/" + os.path.basename(src) + "\n")
    elif cmd == "rename":
        src = local(rest[0])
        if not os.path.exists(src):
            fail(f"Node not found: {rest[0]}")
        target = os.path.join(os.path.dirname(src), rest[1])
        # Strict about names differing only in case (as a case-insensitive drive would be), so Onda's way around it is tested.
        if any(n.lower() == rest[1].lower() for n in os.listdir(os.path.dirname(src))):
            fail("A file or folder with that name already exists")
        old, new = os.path.relpath(src, ROOT), os.path.relpath(target, ROOT)
        ids = uids()
        ids[new] = ids.pop(old, None) or uid_of(old)
        os.rename(src, target)
        with open(UIDS, "w") as f:
            json.dump(ids, f)
        names = kept_names()
        if names is not None:
            names[ids[new]] = rest[1]
            keep_names(names)
        with open(os.path.join(os.path.dirname(ROOT), "renames.log"), "a") as log:
            log.write(f"{rest[0]} -> {rest[1]}\n")
    elif cmd == "create-folder":
        target = os.path.join(local(rest[0]), rest[1])
        if os.path.exists(target):
            fail("A file or folder with that name already exists")
        os.mkdir(target)
    else:
        fail(f"Unknown command {cmd}")


if __name__ == "__main__":
    main(sys.argv[1:])
