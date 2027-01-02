#!/usr/bin/env bash
# One cycle of `make dev`: build the server with aihc, swap it in when the
# build succeeds, and run the test suites. entr (`-r`) runs this script on
# startup and restarts it on every change.
#
# The server runs in its own session (`setsid`) with its pid in
# build/server.pid, so an edit that breaks the build leaves the previous server
# up until a later build succeeds.
set -uo pipefail

cd "$(dirname "$0")/.."
mkdir -p build/candidate

stop_server() {
  if [[ -s build/server.pid ]]; then
    local pid
    pid=$(<build/server.pid)
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 50); do
      kill -0 "$pid" 2>/dev/null || break
      sleep 0.02
    done
    kill -KILL "$pid" 2>/dev/null || true
    rm -f build/server.pid
  fi
}

if ! aihc build . --executable Main -o build/candidate --dependency-optimization 0 > build/build.log 2>&1; then
  cp build/build.log ghcid.txt
  cat build/build.log >&2
  exit 1
fi
: > ghcid.txt

stop_server
mv build/candidate/Main build/Main
setsid bash -c 'echo $$ > build/server.pid; exec build/Main' > build/server.log 2>&1 < /dev/null &

# Give the listener a moment to fail fast (for example on a missing PGPASSWORD
# or an unreachable PostgreSQL).
for _ in $(seq 1 100); do
  [[ -s build/server.pid ]] && break
  sleep 0.01
done
server_pid=$(<build/server.pid)
sleep 0.2
if ! kill -0 "$server_pid" 2>/dev/null; then
  echo "server exited during startup:" >&2
  cat build/server.log >&2
  rm -f build/server.pid
  exit 1
fi
printf 'server: http://localhost:8000 (pid %s, log build/server.log)\n' "$server_pid"

# The suites build and run in-process against PostgreSQL, independent of the
# server. A test failure leaves the server up so the page stays usable.
aihc test . --test-suite test -O0 --dependency-optimization 0 || true
