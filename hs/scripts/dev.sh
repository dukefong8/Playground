#!/usr/bin/env bash
# One cycle of `make dev`: build the server with aihc, restart it, and run the
# test suites. entr (`-r`) runs this script on startup and restarts it on every
# change.
set -uo pipefail

cd "$(dirname "$0")/.."
mkdir -p build

server_pid=
cleanup() {
  if [[ -n "$server_pid" ]] && kill -0 "$server_pid" 2>/dev/null; then
    kill "$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
  fi
}
trap cleanup EXIT
trap 'exit 0' INT TERM

if ! aihc build . --executable Main -o build --dependency-optimization 0 > build/build.log 2>&1; then
  cp build/build.log ghcid.txt
  cat build/build.log >&2
  exit 1
fi
: > ghcid.txt

build/Main > build/server.log 2>&1 &
server_pid=$!

# Give the listener a moment to fail fast (for example on a missing PGPASSWORD
# or an unreachable PostgreSQL).
sleep 0.2
if ! kill -0 "$server_pid" 2>/dev/null; then
  echo "server exited during startup:" >&2
  cat build/server.log >&2
  exit 1
fi
printf 'server: http://localhost:8000 (pid %s, log build/server.log)\n' "$server_pid"

# The suites build and run in-process against PostgreSQL, independent of the
# server. A test failure leaves the server up so the page stays usable.
aihc test . --test-suite test -O0 --dependency-optimization 0 || true

wait "$server_pid"
