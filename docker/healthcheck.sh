#!/bin/bash
# GET /api/v1/health on the address the server listens on, without extra packages.
bind="${ONRITSU_BIND:-0.0.0.0:8080}"
port="${bind##*:}"
host="${bind%:*}"
host="${host#[}"
host="${host%]}"
case "$host" in
    0.0.0.0) host=127.0.0.1 ;;
    ::) host=::1 ;;
esac

exec 3<>"/dev/tcp/$host/$port" || exit 1
printf 'GET /api/v1/health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n' >&3
read -r -t 4 status <&3
[[ "$status" == "HTTP/1.1 200 "* ]]
