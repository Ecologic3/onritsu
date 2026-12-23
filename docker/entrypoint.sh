#!/bin/sh
# Stops with a clear message when the data folder belongs to another user, for example
# because an older image wrote it as root. Everything else is passed to onritsu-server.
set -eu

data_dir="${ONRITSU_DATA_DIR:-/data}"
music_dir="${ONRITSU_MUSIC_DIR:-}"
ids="$(id -u):$(id -g)"

mkdir -p "$data_dir" 2>/dev/null || true
if [ ! -d "$data_dir" ]; then
    blocked="$data_dir"
else
    blocked="$(find "$data_dir" -maxdepth 3 \( -type d -o -path "$data_dir/onritsu.db*" \) ! -writable -print -quit 2>/dev/null || true)"
fi

if [ -n "$blocked" ]; then
    cat >&2 <<EOF
onritsu: $blocked is not writable by user $ids.
Give the folder or volume mounted at $data_dir to that user, once, on the host:
  chown -R $ids <folder>
or start the container as the owner of the folder:
  user: "$(stat -c '%u:%g' "$blocked" 2>/dev/null || echo "uid:gid")"
EOF
    exit 1
fi

if [ -n "$music_dir" ] && [ -d "$music_dir" ] && [ ! -w "$music_dir" ]; then
    echo "onritsu: $music_dir is read-only for user $ids, uploads and tag edits will fail." >&2
fi

exec /usr/local/bin/onritsu-server "$@"
