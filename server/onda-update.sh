#!/bin/sh
# Updates Onda Server: downloads the newest image and puts the container on it, keeping everything CasaOS (or you) set up:
# folders, ports, settings. If the new version doesn't keep running, the old one is put back.
#
#   sudo sh onda-update.sh --install   once: installs it as "onda-update" and turns on the page's "Update now" button
#   sudo onda-update                   update now (after --install; before it: sudo sh onda-update.sh)
#   sudo onda-update --uninstall       takes the button and the command away again
#
# The container is "onda-server" unless ONDA_CONTAINER says otherwise. The button: the page leaves "update-requested" in the
# server's data folder; a systemd path unit sees it and runs "onda-update --from-button", which writes back how it went.
set -eu

NAME=${ONDA_CONTAINER:-onda-server}
ROOT=${ONDA_UPDATE_ROOT:-}             # tests only: a folder that stands in for /
SOCK=${ONDA_DOCKER_SOCK:-/var/run/docker.sock}
LOCK=${ONDA_UPDATE_LOCK:-/run/onda-update.lock}
KEEP=onda-update:previous              # the old image while the update runs (see onda_server/update.py)
BIN=/usr/local/bin/onda-update
UNITS=$ROOT/etc/systemd/system

say() { printf '%s\n' "$*" >&2; }
die() { say "onda-update: $*"; exit 1; }

# Writes [1] (JSON) as the data folder's update-status.json for the page; a new file moved over the old name, so a link
# someone put there is replaced, never written through.
status() {
    [ -n "${DATA:-}" ] && [ -d "$DATA" ] || return 0
    tmp=$(mktemp "$DATA/.update-status.XXXXXX") || return 0
    if ! { printf '%s\n' "$1" > "$tmp" && chmod 644 "$tmp" && mv -fT "$tmp" "$DATA/update-status.json"; }; then rm -f "$tmp"; fi
}
failed() { status "{\"state\":\"failed\",\"at\":$(date +%s),\"message\":\"$1\"}"; die "$1"; }

[ "$(id -u)" = 0 ] || [ "${ONDA_UPDATE_TEST:-}" = 1 ] || die "Run it with sudo."
command -v docker >/dev/null 2>&1 || die "Docker isn't installed here."

find_container() {
    docker inspect "$NAME" >/dev/null 2>&1 || die "There's no container called $NAME. Set ONDA_CONTAINER to its name."
    IMAGE=$(docker inspect -f '{{.Config.Image}}' "$NAME")
    DATA=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Source}}{{end}}{{end}}' "$NAME")
}

update() {
    find_container
    exec 9>"$LOCK"
    flock -n 9 || die "An update is already running."
    status "{\"state\":\"running\",\"at\":$(date +%s),\"message\":\"Getting the newest version…\"}"
    # Keeps the old image findable once the pull moves its name; removing the tag at the end removes the image once no
    # container uses it (the old one is gone after an update, and still uses it after one that was put back).
    trap 'docker rmi "$KEEP" >/dev/null 2>&1 || true' EXIT
    docker tag "$(docker inspect -f '{{.Image}}' "$NAME")" "$KEEP" 2>/dev/null ||
        say "(Its image was already replaced, so the new one's settings are used for what the image sets.)"
    say "Getting $IMAGE…"
    docker pull -q "$IMAGE" >/dev/null || failed "Couldn't download the new version. Is the Pi online?"
    # The updater comes with the image just pulled, so it always knows that version.
    result=$(docker run --rm -u 0 --network none -v "$SOCK:/var/run/docker.sock" --entrypoint python3 "$IMAGE" \
        -m onda_server.update "$NAME" --previous "$KEEP") && ok=1 || ok=0
    result=$(printf '%s\n' "$result" | tail -n 1)
    case "$result" in
        "{"*"}") status "$result" ;;
        *) failed "The updater didn't answer. The server wasn't changed." ;;
    esac
    [ "$ok" = 1 ] || exit 1
}

install_button() {
    find_container
    [ -n "$DATA" ] || die "$NAME has no /data folder."
    case "$DATA" in *[[:space:]\\\"]*) die "The data folder's path ($DATA) has spaces or quotes; systemd can't watch it." ;; esac
    mkdir -p "$ROOT/usr/local/bin" "$UNITS"
    here=$(readlink -f "$0")
    [ "$here" = "$(readlink -f "$ROOT$BIN" 2>/dev/null || true)" ] || install -m 755 "$here" "$ROOT$BIN"
    cat > "$UNITS/onda-update.path" <<EOF
[Unit]
Description=Onda Server's "Update now" button

[Path]
PathExists=$DATA/update-requested
Unit=onda-update.service

[Install]
WantedBy=multi-user.target
EOF
    cat > "$UNITS/onda-update.service" <<EOF
[Unit]
Description=Update Onda Server
After=docker.service
Wants=docker.service

[Service]
Type=oneshot
Environment=ONDA_CONTAINER=$NAME
ExecStart=$BIN --from-button
TimeoutStartSec=30min
EOF
    systemctl daemon-reload
    systemctl enable --now onda-update.path
    tmp=$(mktemp "$DATA/.updater.XXXXXX")
    printf '{"installed":%s}\n' "$(date +%s)" > "$tmp" && chmod 644 "$tmp" && mv -fT "$tmp" "$DATA/updater.json"
    say "Installed. Update with: sudo onda-update, or the Update now button on the server page (admins)."
}

uninstall_button() {
    systemctl disable --now onda-update.path 2>/dev/null || true
    rm -f "$UNITS/onda-update.path" "$UNITS/onda-update.service"
    systemctl daemon-reload
    if docker inspect "$NAME" >/dev/null 2>&1; then
        find_container
        [ -z "$DATA" ] || rm -f "$DATA/updater.json" "$DATA/update-requested"
    fi
    rm -f "$ROOT$BIN"
    say "Removed. The server itself is untouched."
}

case "${1:-}" in
    "") update ;;
    --from-button)
        find_container
        rm -rf -- "$DATA/update-requested"  # first, so systemd doesn't start it again for the same press
        update ;;
    --install) install_button ;;
    --uninstall) uninstall_button ;;
    *) die "Use: onda-update [--install | --uninstall]" ;;
esac
