#!/usr/bin/env bash
# Starts an image once and checks what a user would notice first.
# Usage: docker/smoke-test.sh <image> [expected version]
set -euo pipefail

image="$1"
version="${2:-}"
name="onritsu-smoke-$$"
volume="$name-data"
trap 'docker rm -f "$name" >/dev/null 2>&1 || true; docker volume rm -f "$volume" >/dev/null 2>&1 || true' EXIT

fail() {
    echo "FAIL: $1" >&2
    docker logs "$name" >&2 2>/dev/null || true
    exit 1
}

echo "- starts as a normal user and becomes healthy"
docker run -d --name "$name" -v "$volume:/data" --health-interval=2s "$image" >/dev/null
for _ in $(seq 30); do
    state="$(docker inspect -f '{{.State.Health.Status}}' "$name")"
    [ "$state" = healthy ] && break
    sleep 1
done
[ "$state" = healthy ] || fail "health is $state"
[ "$(docker exec "$name" id -u)" = 1000 ] || fail "not running as uid 1000"

if [ -n "$version" ]; then
    echo "- reports version $version"
    health="$(docker exec "$name" bash -c \
        'exec 3<>/dev/tcp/127.0.0.1/8080; printf "GET /api/v1/health HTTP/1.0\r\n\r\n" >&3; cat <&3')"
    grep -qF "\"version\":\"$version\"" <<<"$health" || fail "wrong version: $health"
fi

echo "- runs commands on the database of a running server"
output="$(docker exec "$name" onritsu-server reset-password nobody 2>&1 || true)"
grep -q "this server has no accounts yet" <<<"$output" || fail "no answer from the database: $output"
docker rm -f "$name" >/dev/null

echo "- passes subcommands to the server"
output="$(docker run --rm "$image" migrate-legacy 2>&1 || true)"
grep -q "onritsu-server migrate-legacy <legacy_music.db>" <<<"$output" || fail "no usage text: $output"

echo "- refuses a data folder written by root"
docker run --rm --user 0:0 -v "$volume:/data" --entrypoint chown "$image" -R 0:0 /data
if output="$(docker run --rm --name "$name" -v "$volume:/data" "$image" 2>&1)"; then
    fail "started on a data folder it cannot write"
fi
grep -q "is not writable by user 1000:1000" <<<"$output" || fail "unclear message: $output"

echo "- still runs as root when asked to"
docker run -d --name "$name" --user 0:0 -v "$volume:/data" "$image" >/dev/null
sleep 2
docker exec "$name" /usr/local/lib/onritsu/healthcheck.sh || fail "does not run as root"

echo "Image $image is fine"
