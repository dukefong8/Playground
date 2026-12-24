# Expand World and Creative Flight Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Expand the finite Minecraft world to 160 x 64 x 160 and add visible creative flight controls within a `y <= 192` envelope.

**Architecture:** Goose owns all world dimensions, terrain generation, flight state, save migration, and native exports. Clojure runtime/world/player/control expose the same behavior through the existing owner-thread API, with snapshot size read from native world volume.

**Tech Stack:** Goose, C shared library FFI via `jolt.ffi`, Jolt Clojure modules, embedded nREPL, visible `jolt watch` development, final static `jolt minecraft-opt` gate.

**Spec:** `docs/superpowers/specs/2026-12-24-expand-world-flight-design.md`

## Global Constraints

- `WIDTH = 160`, `HEIGHT = 64`, `DEPTH = 160`, `VOLUME = 1638400`, `CHUNKS_X = 10`, `CHUNKS_Z = 10`, `CHUNK = 16`.
- `FLY_MAX_Y = 192.0`, `FLY_SPEED = 12.0`, `FLY_VERTICAL_SPEED = 8.0`.
- Spawn clearing center `(80, 80)` at height 19; old save offset `(40, 0, 40)`.
- Existing public API stays: `world/snapshot`, `world/apply-edits!`, `player/fly!`, `player/land!`, `control/run-on-main!`.
- Development tests use `../gs/libminecraft.dylib`; do not build `target/release/jl-minecraft` until the final gate.
- Do not overwrite `../gs/libminecraft.dylib` while a game process has it loaded; build to a temp path and move atomically.
- Keep the visible game non-headless and in daylight during development.

## Review Focus

- Old `80 x 40 x 80` GSM1/GSM2 saves load centered in the expanded world without losing edits, player pose, inventory, or clock; bad saves leave the live world unchanged.
- `player/fly!` accepts `y = 192.0` and rejects `y = 192.1`; manual flight cannot cross solid blocks or leave the envelope.
- Snapshot buffers are sized from `mc_world_volume`; OOB edits reject `x = 160`, `y = 64`, and `z = 160`.
- Adding `fly_pressed` keeps `Controls` at 52 bytes and `:f` works as a one-shot `send!` control.
- HUD/help text exposes flight controls; fog and far clip keep terrain visible from high altitude.

---

### Task 1: Expand Goose world geometry, terrain, and save migration

**Files:**
- Modify: `gs/minecraft.goose`

**Interfaces:**
- Produces: `WIDTH = 160`, `HEIGHT = 64`, `DEPTH = 160`, `VOLUME = 1638400`, `OLD_WIDTH = 80`, `OLD_HEIGHT = 40`, `OLD_DEPTH = 80`, `OLD_VOLUME = 256000`, `mc_world_volume() -> i64`.
- Produces: centered terrain/spawn generation and legacy save migration in `restore`.

- [ ] **Step 1: Add failing Goose assertions** for `VOLUME`, snapshot size, OOB `x=160/y=64/z=160`, old-save migration preserving a marked block and shifted player position.
- [ ] **Step 2: Implement dimensions, terrain scaling, centered clearing/lake/ridge/tunnel/trees/respawn, and `mc_world_volume` export.** Clamp ground height to `HEIGHT - 8`.
- [ ] **Step 3: Update save validation and `restore`** to accept current GSM2, old 80x40x80 GSM2 with clock, and old GSM1 without clock; migrate old grid into offset `(40, 0, 40)`, shift player x/z by 40, preserve header/time, reject bad data atomically.
- [ ] **Step 4: Run `cd gs && goose check minecraft.goose && GOOSE_GFX_HEADLESS=1 goose minecraft.goose -- --test`.** Expected: passes.
- [ ] **Step 5: Commit** `expand world geometry and migrate legacy saves`.

### Task 2: Add Goose creative flight controls and high-altitude visibility

**Files:**
- Modify: `gs/minecraft.goose`

**Interfaces:**
- Produces: `Controls.fly_pressed: bool` before `pad 1`, helper `toggle_flying(w: World&)`, helper `fly_step(w: World&, direction: float2, ascend: bool, descend: bool)`.
- Produces: updated `step_game` where look and slot selection work in both modes, `F`/`fly_pressed` toggles, WASD/Space/Shift fly with terrain collision and envelope clamping, HUD/help mentions flight, far plane 500, fog smoothstep(70, 260).

- [ ] **Step 1: Add failing Goose assertions** for toggle on/off, flight movement in all axes, envelope clamping, collision stopping at a stone wall, and `FLY_MAX_Y` pose bounds.
- [ ] **Step 2: Implement flight helpers and control field.** Keep `set_flying_pose` and `land_player` semantics; manual flight uses `move_axis` when not blocked and direct clamped movement when already blocked.
- [ ] **Step 3: Refactor `step_game`** so look/mouse/arrows/wheel/slots are outside the walk-only branch, fix step loop to call `fly_step` or `walk`, update help/HUD, far plane, fog.
- [ ] **Step 4: Run `cd gs && goose check minecraft.goose && GOOSE_GFX_HEADLESS=1 goose minecraft.goose -- --test`.** Expected: passes.
- [ ] **Step 5: Commit** `add creative flight controls and high-altitude view`.

### Task 3: Update shared dynamic library, runtime volume, and world module

**Files:**
- Modify: `jl/src/goose/minecraft/runtime.clj`
- Modify: `jl/src/goose/minecraft/world.clj`
- Modify: `jl/test/goose/world_test.clj`

**Interfaces:**
- Consumes: `mc_world_volume` and regenerated `gs/minecraft.h` / `gs/libminecraft.dylib`.
- Produces: `runtime` private `mc_world_volume` binding; `world-snapshot` allocates/reads native volume; `world/width 160`, `world/height 64`, `world/depth 160`, `world/volume 1638400`.

- [ ] **Step 1: Rebuild shared Goose library atomically in the worktree** with `goose build --shared --header ../gs/minecraft.h -o /tmp/libminecraft-world-flight.dylib ../gs/minecraft.goose` then move into `../gs/libminecraft.dylib`.
- [ ] **Step 2: Update world tests** for new dimensions, snapshot byte length `1638400`, valid coordinates at edge (`159,63,159`, `x=159`, `y=63`), OOB `160`/`64`, and edit validation at new bounds.
- [ ] **Step 3: Implement runtime volume binding and world constants.** Remove hard-coded `256000` from `runtime.clj`.
- [ ] **Step 4: Run `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -m goose.minecraft-test-runner`.** Expected: all world tests pass (other suites may still need Task 4 updates).
- [ ] **Step 5: Commit** `size world snapshots from native volume`.

### Task 4: Wire flight controls through Clojure, tests, drone, and docs

**Files:**
- Modify: `jl/src/goose/minecraft.clj`
- Modify: `jl/src/goose/minecraft/runtime.clj` controls layout only
- Modify: `jl/test/goose/minecraft_test.clj`
- Modify: `jl/test/goose/player_test.clj`
- Modify: `jl/drone.clj`
- Modify: `jl/README.md`

**Interfaces:**
- Produces: `default-controls` includes `:fly-pressed false`; pressed tokens `:f` and `:fly` map to `:fly-pressed`; controls layout remains 52 bytes.
- Produces: `drone` tower at `(80.5, 80.5)`; player invalid pose uses `y = 193.0`; valid flight at `y = 192.0`.

- [ ] **Step 1: Add failing Clojure assertions** for `normalize-controls` `:f` token and `:fly-pressed` default, layout size 52, and a headless session using `{:pressed #{:f}}`, holding Space and W, mouse look, and landing with `{:pressed #{:f}}`.
- [ ] **Step 2: Update `runtime.clj` controls layout, `goose.minecraft.clj` default/pressed maps, player/world tests, drone center, numeric test expectations.**
- [ ] **Step 3: Run `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -m goose.minecraft-test-runner`.** Expected: `0 failures, 0 errors`.
- [ ] **Step 4: Update README** dimensions, flight controls, `y <= 192` envelope, save migration, and measured test counts after the run.
- [ ] **Step 5: Commit** `wire flight controls and document expanded world`.

## Final gate (parent owns)

- Merge delegate branch, rebuild main shared dynlib, restart visible non-headless watch in daylight and demo the expanded world plus two clients.
- Run full headless suite, `jolt opt`, `jolt test`, then one final `JOLT_AOT_CACHE=0 jolt minecraft-opt` build and static E2E.
