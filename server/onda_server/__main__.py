"""Starts Onda Server: settings come from the environment (see the README)."""
import os
import shutil
import signal
import sys
import threading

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
    watch(hub.problems, data)
    server = serve(store, hub, port)
    hub.start()

    def stop(*_):
        hub.stop()
        stopped(data)
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, stop)
    print(f"Onda Server {VERSION} on port {port}" + ("" if store.has_users() else ": open it in a browser to create the admin account"),
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        stop()


def watch(problems, data):
    """Notes crashes for the apps: an error no code caught (in any thread), and a start after a stop that wasn't clean."""
    marker = os.path.join(data, "running")
    if os.path.exists(marker):
        problems.note("Onda Server stopped without shutting down (a crash, a power cut or a forced restart) and started again.")
    with open(marker, "w") as f:
        f.write(VERSION)

    def in_thread(args):
        if args.exc_type is not SystemExit:
            problems.note(f"{args.exc_type.__name__} in {args.thread.name if args.thread else 'a thread'}: {args.exc_value}", error=args.exc_value)

    def in_main(kind, value, tb):
        if kind is not KeyboardInterrupt:
            problems.note(f"{kind.__name__}: {value}", error=value)
        sys.__excepthook__(kind, value, tb)

    threading.excepthook = in_thread
    sys.excepthook = in_main


def stopped(data):
    """A clean stop: the next start isn't reported as a crash."""
    try:
        os.remove(os.path.join(data, "running"))
    except OSError:
        pass


if __name__ == "__main__":
    sys.exit(main())
