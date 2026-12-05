#!/bin/sh
# Folders that CasaOS created as root become the server's; then it runs as its own user, not root.
set -e
umask 077
mkdir -p "$ONDA_DATA" "$ONDA_CACHE"
find "$ONDA_DATA" "$ONDA_CACHE" ! -user onda -exec chown onda:onda {} +
exec setpriv --reuid=onda --regid=onda --init-groups python3 -m onda_server
