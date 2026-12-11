"""
Updating the server (0.1.8): the updater against a stand-in Docker (its API over a Unix socket), onda-update.sh against a
stand-in docker and systemctl, and the page's Update now button.
"""
import http.client
import json
import os
import shutil
import socketserver
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from onda_server import update  # noqa: E402
from onda_server.hub import Hub  # noqa: E402
from onda_server.store import Store  # noqa: E402
from onda_server.web import serve  # noqa: E402
from test_server import FAKE  # noqa: E402

SCRIPT = os.path.join(os.path.dirname(__file__), "..", "onda-update.sh")
OLD, NEW = "sha256:" + "a" * 64, "sha256:" + "b" * 64
REF = "ghcr.io/realkhfan/onda-server:latest"
IMAGE_ENV = ["PATH=/usr/bin", "ONDA_DATA=/data", "ONDA_PORT=4747"]


def image(iid, version, env=IMAGE_ENV):
    return {"Id": iid, "Config": {"Env": list(env), "Cmd": None, "Entrypoint": ["/app/entrypoint.sh"], "WorkingDir": "/app",
                                  "Labels": {"org.opencontainers.image.version": version, "org.opencontainers.image.source": "x"},
                                  "ExposedPorts": {"4747/tcp": {}}, "Volumes": {"/data": {}, "/cache": {}}}}


def casaos_container(cid="c" * 64, network="bridge"):
    """The container as CasaOS made it from docker-compose.yml (the parts the updater looks at)."""
    return {
        "Id": cid, "Name": "/onda-server", "Image": OLD, "State": {"Running": True, "Status": "running"},
        "Config": {"Hostname": cid[:12], "Image": REF, "Env": IMAGE_ENV + ["ONDA_CACHE_GB=5", "TZ=Europe/Berlin"],
                   "Entrypoint": ["/app/entrypoint.sh"], "WorkingDir": "/app", "ExposedPorts": {"4747/tcp": {}},
                   "Volumes": {"/data": {}, "/cache": {}},
                   "Labels": {"org.opencontainers.image.version": "0.1.7", "org.opencontainers.image.source": "x",
                              "com.docker.compose.project": "onda-server", "com.docker.compose.service": "onda-server",
                              "com.docker.compose.image": OLD}},
        "HostConfig": {"Binds": ["/DATA/AppData/onda-server/data:/data:rw"], "NetworkMode": network,
                       "Mounts": [{"Type": "bind", "Source": "/DATA/AppData/onda-server/cache", "Target": "/cache"}],
                       "PortBindings": {"4747/tcp": [{"HostPort": "4747"}]}, "RestartPolicy": {"Name": "unless-stopped"}},
        "Mounts": [{"Type": "bind", "Source": "/DATA/AppData/onda-server/data", "Destination": "/data"},
                   {"Type": "bind", "Source": "/DATA/AppData/onda-server/cache", "Destination": "/cache"},
                   {"Type": "volume", "Name": "f00d", "Destination": "/extra"}],
        "NetworkSettings": {"Networks": {network: {"Aliases": [cid[:12], "onda-server"], "IPAddress": "172.17.0.2"}}},
    }


class FakeDocker:
    """Docker's API as far as the updater uses it, over a Unix socket, keeping what was asked for."""

    def __init__(self, folder):
        self.sock = os.path.join(folder, "docker.sock")
        self.containers = {}  # id -> inspect
        self.images = {OLD: image(OLD, "0.1.7"), NEW: image(NEW, "0.1.8")}
        self.tags = {REF: NEW, "onda-update:previous": OLD}  # onda-update tagged the old image before pulling
        self.calls, self.created, self.connected = [], [], []
        self.new_one_dies = False
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def address_string(self):
                return "docker"

            def reply(self, status, body=None):
                raw = b"" if body is None else json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def handle_any(self):
                n = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(n)) if n else None
                url = urllib.parse.urlsplit(self.path)
                q = dict(urllib.parse.parse_qsl(url.query))
                parts = [urllib.parse.unquote(p) for p in url.path.strip("/").split("/")]
                fake.calls.append((self.command, url.path, q))
                status, out = fake.answer(self.command, parts, q, body)
                self.reply(status, out)

            do_GET = do_POST = do_DELETE = handle_any

        class Server(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
            daemon_threads = True

        self.server = Server(self.sock, Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def find(self, key):
        for c in self.containers.values():
            if c["Id"] == key or c["Name"] == "/" + key:
                return c
        return None

    def answer(self, method, parts, q, body):
        if parts[0] == "images" and method == "GET":
            # Like Docker's containerd image store: an image whose name moved on can't be found by its id any more.
            iid = self.tags.get(parts[1]) or (parts[1] if parts[1] in self.tags.values() else None)
            img = self.images.get(iid)
            return (200, img) if img else (404, {"message": f"No such image: {parts[1]}"})
        if parts[0] == "images":
            return 500, {"message": "the updater leaves images to onda-update"}
        if parts[0] == "networks":
            self.connected.append((parts[1], body))
            return 200, None
        if parts[:2] == ["containers", "create"]:
            if self.find(q["name"]):
                return 409, {"message": "name in use"}
            cid = "d" * 64
            self.created.append(body)
            self.containers[cid] = {"Id": cid, "Name": "/" + q["name"], "Image": self.tags.get(body["Image"]),
                                    "State": {"Running": False, "Status": "created"}, "Config": body, "HostConfig": body["HostConfig"]}
            return 201, {"Id": cid}
        c = self.find(parts[1])
        if c is None:
            return 404, {"message": "No such container"}
        action = parts[2] if len(parts) > 2 else None
        if method == "GET":
            return 200, c
        if method == "DELETE":
            del self.containers[c["Id"]]
            return 204, None
        if action == "rename":
            c["Name"] = "/" + q["name"]
        elif action == "stop":
            c["State"] = {"Running": False, "Status": "exited", "ExitCode": 0}
        elif action == "start":
            dies = self.new_one_dies and c["Image"] == NEW
            c["State"] = {"Running": not dies, "Status": "exited" if dies else "running", "ExitCode": 1 if dies else 0}
        return 204, None


class UpdaterTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.docker = FakeDocker(self.tmp)
        self.api = update.Docker(self.docker.sock, timeout=10)
        self.logged = []

    def tearDown(self):
        self.docker.close()
        shutil.rmtree(self.tmp, ignore_errors=True)  # the server's threads may still be finishing a file in it

    def run_update(self, previous="onda-update:previous"):
        return update.update(self.api, "onda-server", settle=0.2, previous=previous, log=self.logged.append)

    def test_the_container_moves_to_the_new_image_with_everything_casaos_set_up(self):
        self.docker.containers["c" * 64] = casaos_container()
        res = self.run_update()
        self.assertEqual(res["state"], "updated")
        self.assertEqual(res["message"], "Updated from 0.1.7 to 0.1.8.")
        new = self.docker.find("onda-server")
        self.assertEqual(new["Image"], NEW)
        self.assertTrue(new["State"]["Running"])
        self.assertEqual(len(self.docker.containers), 1, "the old container is gone")
        body = self.docker.created[0]
        self.assertEqual(body["Image"], REF)
        self.assertEqual(body["Env"], ["ONDA_CACHE_GB=5", "TZ=Europe/Berlin"], "the image's own variables come from the new image")
        self.assertEqual(body["Labels"], {"com.docker.compose.project": "onda-server", "com.docker.compose.service": "onda-server",
                                          "com.docker.compose.image": NEW},
                         "CasaOS still knows it as its app, now on the new image; the old image's labels don't stick")
        for key in ("Hostname", "Entrypoint", "WorkingDir"):
            self.assertNotIn(key, body)
        self.assertIsNone(body["ExposedPorts"])
        host = body["HostConfig"]
        self.assertEqual(host["Binds"], ["/DATA/AppData/onda-server/data:/data:rw"], "same data folder")
        self.assertEqual(host["PortBindings"], {"4747/tcp": [{"HostPort": "4747"}]})
        self.assertEqual(host["RestartPolicy"], {"Name": "unless-stopped"})
        self.assertIn({"Type": "volume", "Source": "f00d", "Target": "/extra"}, host["Mounts"], "a volume Docker made is kept")
        self.assertEqual(len(host["Mounts"]), 2)
        self.assertNotIn("NetworkingConfig", body, "the default bridge needs nothing")
        order = [(m, p.split("/")[-1]) for m, p, _ in self.docker.calls if m != "GET"]
        self.assertEqual(order[:4], [("POST", "rename"), ("POST", "stop"), ("POST", "create"), ("POST", "start")],
                         "set aside and stopped (so it saves its lists) before the new one starts")
        self.assertTrue(any(m == "DELETE" and "/containers/" in p and q.get("v") == "false" for m, p, q in self.docker.calls),
                        "removing the old container keeps its volumes")

    def test_without_the_old_images_tag_it_still_updates(self):
        self.docker.containers["c" * 64] = casaos_container()
        del self.docker.tags["onda-update:previous"]
        res = self.run_update(previous=None)
        self.assertEqual((res["state"], res["message"]), ("updated", "Updated to 0.1.8."), "the old version is unknown then")
        self.assertEqual(self.docker.find("onda-server")["Image"], NEW)
        body = self.docker.created[0]
        self.assertEqual(body["Env"], ["ONDA_CACHE_GB=5", "TZ=Europe/Berlin"], "the new image's variables win")
        self.assertNotIn("org.opencontainers.image.version", body["Labels"], "no stale version label")
        self.assertIn("com.docker.compose.project", body["Labels"])
        for key in ("Entrypoint", "WorkingDir", "Hostname"):
            self.assertNotIn(key, body)
        self.assertEqual(body["HostConfig"]["Binds"], ["/DATA/AppData/onda-server/data:/data:rw"])

    def test_a_tag_on_another_image_isnt_taken_for_the_old_one(self):
        self.docker.containers["c" * 64] = casaos_container()
        self.docker.tags["onda-update:previous"] = NEW
        self.assertEqual(self.run_update()["message"], "Updated to 0.1.8.")

    def test_nothing_changes_when_it_is_already_the_newest(self):
        c = casaos_container()
        c["Image"] = NEW
        self.docker.containers[c["Id"]] = c
        self.docker.tags["onda-update:previous"] = NEW
        res = self.run_update()
        self.assertEqual((res["state"], res["message"]), ("current", "Already the newest version (0.1.8)."))
        self.assertEqual([m for m, _, _ in self.docker.calls], ["GET"] * 3)

    def test_a_new_version_that_stops_at_once_gives_way_to_the_old_one(self):
        self.docker.containers["c" * 64] = casaos_container()
        self.docker.new_one_dies = True
        res = self.run_update()
        self.assertEqual(res["state"], "failed")
        self.assertIn("the old one runs again", res["message"])
        back = self.docker.find("onda-server")
        self.assertEqual((back["Id"], back["Image"]), ("c" * 64, OLD))
        self.assertTrue(back["State"]["Running"])
        self.assertEqual(len(self.docker.containers), 1, "the broken new one is removed")

    def test_its_own_networks_come_along(self):
        c = casaos_container(network="onda_net")
        c["NetworkSettings"]["Networks"]["proxy"] = {"Aliases": ["onda"], "IPAMConfig": {"IPv4Address": "10.5.0.9"}}
        self.docker.containers[c["Id"]] = c
        self.assertEqual(self.run_update()["state"], "updated")
        nets = self.docker.created[0]["NetworkingConfig"]["EndpointsConfig"]
        self.assertEqual(list(nets), ["onda_net"])
        self.assertEqual(nets["onda_net"]["Aliases"], ["onda-server"], "its old id isn't an alias of the new one")
        self.assertEqual(self.docker.connected, [("proxy", {"Container": "d" * 64, "EndpointConfig": {
            "Aliases": ["onda"], "IPAMConfig": {"IPv4Address": "10.5.0.9"}, "Links": None, "DriverOpts": None}})])

    def test_a_stopped_server_is_updated_but_not_started(self):
        c = casaos_container()
        c["State"] = {"Running": False, "Status": "exited"}
        self.docker.containers[c["Id"]] = c
        self.assertEqual(self.run_update()["state"], "updated")
        self.assertFalse(self.docker.find("onda-server")["State"]["Running"])
        self.assertNotIn("start", [p.split("/")[-1] for _, p, _ in self.docker.calls])

    def test_main_prints_one_line_of_json(self):
        env = dict(os.environ, ONDA_DOCKER_SOCK=self.docker.sock, PYTHONPATH=os.path.join(os.path.dirname(__file__), ".."))
        r = subprocess.run([sys.executable, "-m", "onda_server.update", "nobody", "--previous", "onda-update:previous"], env=env,
                           capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 1)
        res = json.loads(r.stdout.strip().splitlines()[-1])
        self.assertEqual((res["state"], res["message"]), ("failed", "There's no container called nobody."))


class ScriptTest(unittest.TestCase):
    """onda-update.sh with a stand-in docker (and systemctl): what it runs, and what it leaves for the page."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.bin = os.path.join(self.tmp, "bin")
        self.data = os.path.join(self.tmp, "AppData", "onda-server", "data")
        self.root = os.path.join(self.tmp, "root")
        self.log = os.path.join(self.tmp, "calls")
        os.makedirs(self.bin)
        os.makedirs(self.data)
        self.result = '{"state":"updated","message":"Updated from 0.1.7 to 0.1.8.","at":1}'
        self.stub("docker", """
import json, os, sys
a = sys.argv[1:]
with open(os.environ["STUB_LOG"], "a") as f:
    f.write(json.dumps(["docker"] + a) + "\\n")
if a[0] == "inspect":
    if a[-1] != "onda-server":
        sys.exit(1)
    if "-f" in a:
        print(os.environ["STUB_DATA"] if ".Mounts" in a[2] else "ghcr.io/realkhfan/onda-server:latest" if ".Config.Image" in a[2]
              else "sha256:old")
elif a[0] == "pull":
    sys.exit(int(os.environ.get("STUB_PULL_FAILS", "0")))
elif a[0] == "run":
    print("progress that isn't the answer")
    print(os.environ["STUB_RESULT"])
    sys.exit(int(os.environ.get("STUB_RUN_EXIT", "0")))
""")
        self.stub("systemctl", """
import json, os, sys
with open(os.environ["STUB_LOG"], "a") as f:
    f.write(json.dumps(["systemctl"] + sys.argv[1:]) + "\\n")
""")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)  # the server's threads may still be finishing a file in it

    def stub(self, name, code):
        path = os.path.join(self.bin, name)
        with open(path, "w") as f:
            f.write(f"#!{sys.executable}\n{code}")
        os.chmod(path, 0o755)

    def run_script(self, *args, **env):
        e = dict(os.environ, PATH=self.bin + os.pathsep + os.environ["PATH"], STUB_LOG=self.log, STUB_DATA=self.data,
                 STUB_RESULT=self.result, ONDA_UPDATE_TEST="1", ONDA_UPDATE_ROOT=self.root,
                 ONDA_UPDATE_LOCK=os.path.join(self.tmp, "lock"), **env)
        return subprocess.run(["sh", SCRIPT, *args], env=e, capture_output=True, text=True, timeout=60)

    def calls(self):
        with open(self.log) as f:
            return [json.loads(line) for line in f]

    def status(self):
        with open(os.path.join(self.data, "update-status.json")) as f:
            return json.load(f)

    def test_an_update_pulls_then_runs_the_new_images_updater_and_tells_the_page(self):
        r = self.run_script()
        self.assertEqual(r.returncode, 0, r.stderr)
        run = next(c for c in self.calls() if c[1] == "run")
        self.assertIn(["docker", "pull", "-q", "ghcr.io/realkhfan/onda-server:latest"], self.calls())
        self.assertLess(self.calls().index(["docker", "pull", "-q", "ghcr.io/realkhfan/onda-server:latest"]), self.calls().index(run))
        self.assertEqual(run[run.index("--network") + 1], "none", "the updater needs no network, only Docker's socket")
        self.assertIn("/var/run/docker.sock:/var/run/docker.sock", run)
        self.assertEqual(run[-5:], ["-m", "onda_server.update", "onda-server", "--previous", "onda-update:previous"])
        calls = self.calls()
        tag = calls.index(["docker", "tag", "sha256:old", "onda-update:previous"])
        self.assertLess(tag, calls.index(["docker", "pull", "-q", "ghcr.io/realkhfan/onda-server:latest"]), "the old image is kept findable first")
        self.assertEqual(calls[-1], ["docker", "rmi", "onda-update:previous"], "and let go of at the end")
        self.assertEqual(self.status()["message"], "Updated from 0.1.7 to 0.1.8.")
        self.assertEqual(stat.S_IMODE(os.stat(os.path.join(self.data, "update-status.json")).st_mode), 0o644)

    def test_the_button_is_answered_and_its_request_cleared(self):
        open(os.path.join(self.data, "update-requested"), "w").close()
        r = self.run_script("--from-button")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.data, "update-requested")))
        self.assertEqual(self.status()["state"], "updated")

    def test_failures_reach_the_page(self):
        r = self.run_script(STUB_PULL_FAILS="1")
        self.assertEqual(r.returncode, 1)
        self.assertEqual(self.status(), {"state": "failed", "at": self.status()["at"], "message": "Couldn't download the new version. Is the Pi online?"})
        self.assertEqual(self.calls()[-1], ["docker", "rmi", "onda-update:previous"], "let go of after a failure too")
        self.result = "Traceback (most recent call last): no JSON"
        self.assertEqual(self.run_script().returncode, 1)
        self.assertEqual(self.status()["message"], "The updater didn't answer. The server wasn't changed.")
        self.result = '{"state":"failed","message":"The new version didn\'t start, so the old one runs again: x","at":2}'
        self.assertEqual(self.run_script(STUB_RUN_EXIT="1").returncode, 1)
        self.assertEqual(self.status()["at"], 2)
        self.assertNotEqual(self.run_script(ONDA_CONTAINER="other").returncode, 0)

    def test_a_link_put_where_the_status_goes_is_replaced_not_written_through(self):
        target = os.path.join(self.tmp, "elsewhere")
        with open(target, "w") as f:
            f.write("keep")
        os.symlink(target, os.path.join(self.data, "update-status.json"))
        self.assertEqual(self.run_script().returncode, 0)
        with open(target) as f:
            self.assertEqual(f.read(), "keep")
        self.assertFalse(os.path.islink(os.path.join(self.data, "update-status.json")))

    def test_install_sets_up_the_button_and_uninstall_takes_it_away(self):
        r = self.run_script("--install")
        self.assertEqual(r.returncode, 0, r.stderr)
        with open(os.path.join(self.root, "usr/local/bin/onda-update")) as f, open(SCRIPT) as g:
            self.assertEqual(f.read(), g.read())
        with open(os.path.join(self.root, "etc/systemd/system/onda-update.path")) as f:
            self.assertIn(f"PathExists={self.data}/update-requested", f.read())
        with open(os.path.join(self.root, "etc/systemd/system/onda-update.service")) as f:
            unit = f.read()
        self.assertIn("ExecStart=/usr/local/bin/onda-update --from-button", unit)
        self.assertIn("Environment=ONDA_CONTAINER=onda-server", unit)
        self.assertIn(["systemctl", "enable", "--now", "onda-update.path"], self.calls())
        self.assertTrue(update.page(self.data)["button"], "the page now offers Update now")
        r = self.run_script("--uninstall")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.root, "etc/systemd/system/onda-update.path")))
        self.assertFalse(os.path.exists(os.path.join(self.root, "usr/local/bin/onda-update")))
        self.assertFalse(update.page(self.data)["button"])

    def test_a_data_folder_systemd_cant_watch_is_refused(self):
        self.data = os.path.join(self.tmp, "App Data")
        os.makedirs(self.data)
        r = self.run_script("--install")
        self.assertEqual(r.returncode, 1)
        self.assertIn("spaces", r.stderr)


class ButtonTest(unittest.TestCase):
    """The page's Update now: admins only, and only once onda-update can see the request."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.data = os.path.join(self.tmp, "data")
        store = Store(self.data)
        self.hub = Hub(store, FAKE, self.data, os.path.join(self.data, "cache"), 10 * 1024 ** 2, own_store=False)
        self.server = serve(store, self.hub, 0)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.port = self.server.server_address[1]
        self.tim = self.call("POST", "/api/setup", {"name": "tim", "password": "secret pass"})[1]["token"]
        self.call("POST", "/api/users", {"name": "anna", "password": "secret pass"}, self.tim)
        self.anna = self.call("POST", "/api/login", {"name": "anna", "password": "secret pass"})[1]["token"]

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.hub.stop()
        self.hub.store.close()
        shutil.rmtree(self.tmp, ignore_errors=True)  # the server's threads may still be finishing a file in it

    def call(self, method, path, body=None, token=None):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        h = {"Content-Type": "application/json"} if body is not None else {}
        if token:
            h["Authorization"] = "Bearer " + token
        c.request(method, path, json.dumps(body) if body is not None else None, h)
        r = c.getresponse()
        data = json.loads(r.read() or b"{}")
        c.close()
        return r.status, data

    def test_update_now(self):
        self.assertEqual(self.call("GET", "/api/update", None, self.anna)[0], 403)
        self.assertEqual(self.call("POST", "/api/update", {}, self.anna)[0], 403)
        status, u = self.call("GET", "/api/update", None, self.tim)
        self.assertEqual((status, u["button"], u["requested"], u["state"]), (200, False, False, None))
        status, r = self.call("POST", "/api/update", {}, self.tim)
        self.assertEqual(status, 400)
        self.assertIn("onda-update.sh --install", r["error"])
        self.assertFalse(os.path.exists(os.path.join(self.data, "update-requested")), "nothing would pick it up")
        with open(os.path.join(self.data, "updater.json"), "w") as f:
            f.write('{"installed": 1}')
        status, u = self.call("POST", "/api/update", {}, self.tim)
        self.assertEqual((status, u["requested"]), (200, True))
        self.assertTrue(os.path.exists(os.path.join(self.data, "update-requested")))
        self.assertEqual(self.call("POST", "/api/update", None, self.tim)[0], 400, "posts need JSON (no cross-site forms)")
        os.remove(os.path.join(self.data, "update-requested"))
        with open(os.path.join(self.data, "update-status.json"), "w") as f:
            f.write('{"state": "current", "at": 5, "message": "Already the newest version (0.1.8).", "extra": "<b>"}')
        u = self.call("GET", "/api/update", None, self.tim)[1]
        self.assertEqual(u, {"version": update_version(), "button": True, "requested": False, "state": "current",
                             "message": "Already the newest version (0.1.8).", "at": 5})
        with open(os.path.join(self.data, "update-status.json"), "w") as f:
            f.write("not json")
        self.assertIsNone(self.call("GET", "/api/update", None, self.tim)[1]["state"])


def update_version():
    from onda_server import VERSION
    return VERSION


if __name__ == "__main__":
    unittest.main()
