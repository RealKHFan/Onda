"""Starts Onda Server: settings come from the environment (see the README)."""
import os
import shutil
import signal
import sys

from . import VERSION
from .hub import Hub
from .store import Store
from .web import serve


def main():
    data = os.environ.get("ONDA_DATA", "/data")
    cache = os.environ.get("ONDA_CACHE", os.path.join(data, "cache"))
    port = int(os.environ.get("ONDA_PORT", "4747"))
    cache_gb = float(os.environ.get("ONDA_CACHE_GB", "5"))
    cli = os.environ.get("PROTON_DRIVE_CLI") or shutil.which("proton-drive") or "/usr/local/bin/proton-drive"
    store = Store(data)
    hub = Hub(store, cli, data, cache, int(cache_gb * 1024 ** 3), own_store=os.environ.get("ONDA_OWN_STORE", "1") != "0")
    server = serve(store, hub, port)
    hub.start()

    def stop(*_):
        hub.stop()
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, stop)
    print(f"Onda Server {VERSION} on port {port}" + ("" if store.has_users() else ": open it in a browser to create the admin account"),
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        stop()


if __name__ == "__main__":
    sys.exit(main())
