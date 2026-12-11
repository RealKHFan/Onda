"""
Updating Onda Server, in two halves.

The page's half: an admin's "Update now" leaves a request in the data folder. onda-update on the Pi (installed with --install,
it watches for it with systemd) runs and writes back how it went; the page shows that.

The updater itself, run by onda-update from the image it has just pulled:
`python3 -m onda_server.update [container] [--previous TAG]`. It talks to Docker over its socket and puts the container on the
new image with everything else as it was (what CasaOS set up: folders, ports, settings, labels, network). If the new one
doesn't keep running, the old one is put back. TAG is the old image, tagged by onda-update before the pull: Docker's
containerd image store forgets an image by its id once its name moves on, and the old image's defaults are needed to tell
them from your own settings. onda-update removes that tag afterwards, which removes the old image once nothing uses it.
"""
import http.client
import json
import os
import socket
import sys
import time
import urllib.parse

FLAG, STATUS, BUTTON = "update-requested", "update-status.json", "updater.json"
VERSION_LABEL = "org.opencontainers.image.version"


def _small_json(path):
    try:
        with open(path, "rb") as f:
            v = json.loads(f.read(65536))
        return v if isinstance(v, dict) else None
    except (OSError, ValueError):
        return None


def page(data):
    """What the page shows: whether the button works here, whether an update was asked for, and how the last one went."""
    s = _small_json(os.path.join(data, STATUS)) or {}
    return {"button": _small_json(os.path.join(data, BUTTON)) is not None,
            "requested": os.path.lexists(os.path.join(data, FLAG)),
            "state": s["state"] if isinstance(s.get("state"), str) else None,
            "message": str(s.get("message") or "")[:300],
            "at": s["at"] if isinstance(s.get("at"), (int, float)) else None}


def request(data):
    """Asks onda-update for an update; False when it isn't installed on this machine (nothing would see the request)."""
    if _small_json(os.path.join(data, BUTTON)) is None:
        return False
    with open(os.path.join(data, FLAG), "w") as f:
        f.write(str(int(time.time())))
    return True


class DockerError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


class _Unix(http.client.HTTPConnection):
    def __init__(self, path, timeout):
        super().__init__("localhost", timeout=timeout)
        self._path = path

    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self._path)


class Docker:
    """The few calls of Docker's API the updater needs, over its Unix socket."""

    def __init__(self, sock="/var/run/docker.sock", timeout=120):
        self.sock, self.timeout = sock, timeout

    def call(self, method, path, body=None):
        conn = _Unix(self.sock, self.timeout)
        try:
            payload = None if body is None else json.dumps(body).encode()
            conn.request(method, path, payload, {"Content-Type": "application/json"} if payload is not None else {})
            r = conn.getresponse()
            raw = r.read()
        finally:
            conn.close()
        if r.status not in (200, 201, 204, 304):
            try:
                message = json.loads(raw).get("message") or raw.decode(errors="replace")
            except ValueError:
                message = raw.decode(errors="replace")
            raise DockerError(r.status, message.strip() or f"Docker answered {r.status}")
        return json.loads(raw) if raw.strip() else None


def _q(s):
    return urllib.parse.quote(s, safe="")


def _version(image):
    return ((image.get("Config") or {}).get("Labels") or {}).get(VERSION_LABEL)


DEFAULT_NETWORKS = ("default", "bridge", "host", "none")


IMAGE_OWNED = ("Cmd", "Entrypoint", "WorkingDir", "User", "StopSignal", "Healthcheck", "Shell", "OnBuild")


def recreate_body(c, image_ref, old_image_config, new_image_config=None):
    """
    The create request for [c] on [image_ref]: its own settings, minus what only came from the old image (its environment,
    command, labels, ports...), so the new image's own ones apply. Returns (body, [(network, endpoint)] to connect after).
    """
    cfg = dict(c["Config"])
    cfg["Image"] = image_ref
    if old_image_config is not None:
        img = old_image_config
        cfg["Env"] = [e for e in cfg.get("Env") or [] if e not in (img.get("Env") or [])]
        old_labels = img.get("Labels") or {}
        cfg["Labels"] = {k: v for k, v in (cfg.get("Labels") or {}).items() if old_labels.get(k) != v}
        for key in IMAGE_OWNED:
            if cfg.get(key) == img.get(key):
                cfg.pop(key, None)
    else:
        # shortcut: the old image can't be found (Docker's containerd store, after a pull by hand), so what the image set
        # is told apart by the new one: its variables, labels and command win. Enough for the CasaOS file, which sets none
        # of them; onda-update avoids this by tagging the old image before it pulls.
        img = new_image_config or {}
        names = {e.split("=", 1)[0] for e in img.get("Env") or []}
        cfg["Env"] = [e for e in cfg.get("Env") or [] if e.split("=", 1)[0] not in names]
        cfg["Labels"] = {k: v for k, v in (cfg.get("Labels") or {}).items()
                         if k not in (img.get("Labels") or {}) and not k.startswith("org.opencontainers.image.")}
        for key in IMAGE_OWNED:
            cfg.pop(key, None)
    for key in ("ExposedPorts", "Volumes"):
        kept = {k: v for k, v in (cfg.get(key) or {}).items() if k not in (img.get(key) or {})}
        cfg[key] = kept or None
    if cfg.get("Hostname") == c["Id"][:12]:  # Docker's default (the old container's id): the new one gets its own
        cfg.pop("Hostname")
    host = dict(c["HostConfig"])
    # Volumes Docker made for the image's VOLUME lines (nothing given for them): the new container keeps the same ones.
    given = {m.get("Target") for m in host.get("Mounts") or []} | {b.split(":")[1] for b in host.get("Binds") or [] if ":" in b}
    anonymous = [{"Type": "volume", "Source": m["Name"], "Target": m["Destination"]} for m in c.get("Mounts") or []
                 if m.get("Type") == "volume" and m.get("Name") and m.get("Destination") not in given]
    if anonymous:
        host["Mounts"] = (host.get("Mounts") or []) + anonymous
    mode = host.get("NetworkMode") or "default"
    networks = (c.get("NetworkSettings") or {}).get("Networks") or {}
    body = dict(cfg, HostConfig=host)
    more = []
    if mode not in DEFAULT_NETWORKS and not mode.startswith("container:"):
        def endpoint(n):
            return {"Aliases": [a for a in n.get("Aliases") or [] if a != c["Id"][:12]] or None,
                    "IPAMConfig": n.get("IPAMConfig"), "Links": n.get("Links"), "DriverOpts": n.get("DriverOpts")}
        body["NetworkingConfig"] = {"EndpointsConfig": {mode: endpoint(networks.get(mode) or {})}}
        more = [(name, endpoint(n)) for name, n in networks.items() if name != mode]
    return body, more


def _settle(docker, cid, seconds):
    """Raises unless the new container is still running after [seconds] (it would stop or restart at once if broken)."""
    end = time.time() + seconds
    while True:
        st = docker.call("GET", f"/containers/{cid}/json")
        state = st.get("State") or {}
        if not state.get("Running") or state.get("Restarting") or st.get("RestartCount"):
            raise DockerError(0, f"it stopped ({state.get('Status') or 'not running'}, exit code {state.get('ExitCode')})")
        if time.time() >= end:
            return
        time.sleep(min(1.0, max(0.05, end - time.time())))


def _result(state, message, before=None, after=None):
    return {"state": state, "message": message, "at": int(time.time()), "from": before, "to": after}


def update(docker, name="onda-server", settle=10, previous=None, log=lambda m: print(m, file=sys.stderr, flush=True)):
    try:
        c = docker.call("GET", f"/containers/{_q(name)}/json")
    except DockerError as e:
        if e.status == 404:
            return _result("failed", f"There's no container called {name}.")
        raise
    ref = c["Config"]["Image"]
    new = docker.call("GET", f"/images/{_q(ref)}/json")
    old = None
    for key in ([previous] if previous else []) + [c["Image"]]:
        try:
            found = docker.call("GET", f"/images/{_q(key)}/json")
        except DockerError:
            continue
        if found.get("Id") == c["Image"]:  # only the image the container runs on
            old = found
            break
    before, after = _version(old or {}), _version(new)
    if new["Id"] == c["Image"]:
        return _result("current", f"Already the newest version{f' ({after})' if after else ''}.", before, after)
    body, more = recreate_body(c, ref, (old.get("Config") or {}) if old else None, new.get("Config"))
    if "com.docker.compose.image" in body["Labels"]:  # Compose (and CasaOS) tell what an app runs by this label
        body["Labels"]["com.docker.compose.image"] = new["Id"]
    running = bool((c.get("State") or {}).get("Running"))
    aside = f"{name}-before-update-{int(time.time())}"
    log(f"Putting {name} on the new image{f' ({after})' if after else ''}…")
    docker.call("POST", f"/containers/{c['Id']}/rename?name={_q(aside)}")
    made = None
    try:
        if running:
            docker.call("POST", f"/containers/{c['Id']}/stop?t=30")  # Onda Server saves its lists when told to stop
        made = docker.call("POST", f"/containers/create?name={_q(name)}", body)["Id"]
        for net, endpoint in more:
            docker.call("POST", f"/networks/{_q(net)}/connect", {"Container": made, "EndpointConfig": endpoint})
        if running:
            docker.call("POST", f"/containers/{made}/start")
            _settle(docker, made, settle)
    except (DockerError, OSError, KeyError, TypeError) as e:
        log(f"The new version didn't start ({e}); putting the old one back.")
        for step in ((lambda: docker.call("DELETE", f"/containers/{made}?force=true")) if made else None,
                     lambda: docker.call("POST", f"/containers/{c['Id']}/rename?name={_q(name)}"),
                     (lambda: docker.call("POST", f"/containers/{c['Id']}/start")) if running else None):
            if step:
                try:
                    step()
                except (DockerError, OSError) as again:
                    log(f"Couldn't fully put it back: {again}")
        return _result("failed", f"The new version didn't start, so the old one runs again: {e}", before, after)
    docker.call("DELETE", f"/containers/{c['Id']}?v=false")  # its volumes stay: the new container uses them
    if before and after:
        message = f"Updated from {before} to {after}."
    else:
        message = f"Updated{f' to {after}' if after else ''}."
    return _result("updated", message, before, after)


def main(argv):
    args = argv[1:]
    previous = None
    if "--previous" in args:
        i = args.index("--previous")
        previous = args[i + 1] if i + 1 < len(args) else None
        del args[i:i + 2]
    name = args[0] if args else "onda-server"
    try:
        res = update(Docker(os.environ.get("ONDA_DOCKER_SOCK", "/var/run/docker.sock")), name, previous=previous)
    except (DockerError, OSError, KeyError, TypeError, ValueError) as e:
        res = _result("failed", f"Couldn't update: {e}")
    print(json.dumps(res), flush=True)
    print(res["message"], file=sys.stderr, flush=True)
    return 1 if res["state"] == "failed" else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
