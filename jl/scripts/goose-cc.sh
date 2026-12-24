#!/bin/sh
# C compiler wrapper for `jolt build` with Goose's gfx static archives.
#
# Goose's compiled-in gfx package links its own C++/SDL archives plus platform
# frameworks. Jolt force-loads the archives named by :jolt/native, but has no
# flag for passing the package's framework/extra link options, so point
# JOLT_CC at this script when building a binary that includes Goose gfx.
# Compile and probe invocations are passed through unchanged.
set -eu

real_cc=${REAL_CC:-cc}

for arg in "$@"; do
  case "$arg" in
    -c|-E|-S|-M|-MM|-dumpmachine|-dumpversion|--version|-v|-print-*)
      exec "$real_cc" "$@" ;;
  esac
done

rsp=$(goose --gfx-link cc 2>/dev/null) || exec "$real_cc" "$@"
extra=$(awk '
  /\.a$/ { next }
  $0 == "" || $0 == "-lm" { next }
  $0 == "-framework" || $0 == "-Xlinker" {
    print
    if (getline nextline) print nextline
    next
  }
  { print }
' "$rsp")

# Word splitting is intended: the response file's options are simple tokens.
# shellcheck disable=SC2086
exec "$real_cc" "$@" $extra
