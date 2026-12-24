#!/bin/sh
# Build the optimized standalone Minecraft binary with gs/minecraft.goose
# statically linked and an embedded streaming nREPL server (no hot reload).
set -eu

root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
native="$root/target/native"
release="$root/target/release"
mkdir -p "$native" "$release"

# Static archive for the Goose program. --header makes Goose omit main(), so
# the Jolt launcher owns the process entry point; the standalone C also carries
# the Goose runtime needed by the exported mc_* session functions.
goose --standalone --header "$native/minecraft.h" \
  -o "$native/minecraft.c" "$root/../gs/minecraft.goose"
cc -O2 -fPIC -c "$native/minecraft.c" -o "$native/minecraft.o"
rm -f "$native/libminecraft_goose.a"
ar rcs "$native/libminecraft_goose.a" "$native/minecraft.o"

edn_string() {
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

# Copy the gfx package's static archives beside the Goose archive and describe
# them as Jolt :jolt/native :static specs. The response file also names the
# platform frameworks, which scripts/goose-cc.sh adds at link time.
rsp=$(goose --gfx-link cc)
specs=$(printf '{:name "minecraft_goose" :static {:archive "%s"}}' \
  "$(edn_string "$native/libminecraft_goose.a")")

while IFS= read -r entry || [ -n "$entry" ]; do
  case "$entry" in
    *.a)
      base=$(basename "$entry")
      cp -f "$entry" "$native/$base"
      name=${base#lib}
      name=${name%.a}
      specs="$specs {:name \"$name\" :static {:archive \"$(edn_string "$native/$base")\"}}"
      ;;
  esac
done < "$rsp"

sdeps="{:jolt/native [$specs]}"

cd "$root"
JOLT_CC="$root/scripts/goose-cc.sh" JOLT_AOT_CACHE=0 JOLT_TRACE=0 \
  jolt -Sdeps "$sdeps" build -m goose.minecraft.server --opt \
  -o "$release/jl-minecraft"
