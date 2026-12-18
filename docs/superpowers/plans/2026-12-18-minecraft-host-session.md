# Host-owned Minecraft session implementation plan

> **Status note.** This is the original implementation plan for the initial WASD-only session design. The completed implementation extends `Controls` to all inputs, using 52 bytes. `FrameState` is 56 bytes and includes `tool`, `progress`, `help`, and padding. See the design spec for the current model. The checked-off task steps below are historical.

> **For agentic workers.** Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task by task. Steps use checkbox syntax (`- [ ]`) to track progress.

**Goal.** Replace `gs/minecraft.goose` mutable globals with a host-owned Goose `Session`, expose frame-step/controls/inspection exports, and rewrite the Babashka wrapper around that API.

**Architecture.** Goose structs `World`, `Renderer`, and `Play` live inside a host-owned `Session` and hold all mutable game state. Babashka allocates a `Session` buffer in a confined arena, calls `goose_init` with `--host`, and drives `mc_open`, `mc_step`, `mc_inspect`, and `mc_close` with per-frame `Controls` values. `FrameState` is returned as a flat packed layout that matches `babashka.ffi` natural alignment.

**Tech stack.** Gooselang 1.13.232, `goose build --shared --header`, `babashka.ffi`, Babashka, and `clojure.test`.

**Spec.** `docs/superpowers/specs/2026-12-18-minecraft-host-session-design.md`

## Global constraints

- No mutable top-level `var` in `gs/minecraft.goose`; `grep -n '^var ' gs/minecraft.goose` must return no lines. Top-level `let` constants may remain.
- `Controls` is exactly `struct Controls { w: bool, a: bool, s: bool, d: bool }`.
- `FrameState` layout must have `ffi/sizeof` = 48 and round-trip booleans through `:bool` fields.
- Goose packed C struct layout must match bb natural layout: keep `Pose` (6 `f32`), `FrameFlags` (4 `bool`), `FrameState` field order as in the spec, or add explicit trailing Goose `pad N` if fields change.
- Host keeps its `confined-arena` and argv memory alive from `goose_init` through `goose_exit`; closing argv memory after `goose_init` segfaults later `args()` use.
- Exports must not be called before `goose_init`; `goose_init` must run with argv `["mini_minecraft" "--host"]` so `main` returns to the host.
- `Session` owns `world: World`, `renderer: Renderer`, `play: Play`, `opened`, `running`, and `frame_limit`. `World` owns `dirty_chunks`; `Renderer` owns GPU handles and per-chunk GPU buffers; `Play` owns crafting, paused, help, drawn, timers, and progress.
- On `mc_open` failure, do not call `gfx::frame()` or `gfx::close()` for that session; a failed gfx open increments the misuse counter and breaks later gfx calls. An invalid SDL driver under `GOOSE_GFX_HEADLESS=1` is the deterministic failure test hook.
- The Clojure wrapper enforces one active session per process (`:session-active`), owner-thread-only calls (`:wrong-thread`), strict WASD controls (`:invalid-controls`), and idempotent close (`:closed-session` after close).
- Never use an em dash character; use a plain hyphen.
- Tests run from `bb/` so `../gs/libminecraft.dylib` resolves. Use `GOOSE_GFX_HEADLESS=1` for subprocess game tests to avoid opening a window.
- Rebuild tracked `gs/minecraft.h` and `gs/libminecraft.dylib` after Goose source changes; remove generated `mini_minecraft.png` after tests unless a test preserves a pre-existing file.

## Review focus

- Swapped or unaligned fields in `Controls`/`FrameState` silently return zeros instead of erroring. Each nested struct field and boolean is asserted by the round-trip tests.
- Closing twice, stepping after close, or releasing argv before `goose_exit` must fail safely or be rejected. Idempotent close and closed-session tests pin this.
- A failed `mc_open` must leave the session unopened without calling `gfx::close`. The child-process invalid-SDL-driver test pins this.
- A second active session must be rejected before gfx opens (`:session-active`), and off-thread calls must throw `:wrong-thread`. Child and future tests pin both.
- Window close and frame limit must stop advancement and keep `inspect` stable. Frame-limit and repeated-cycle tests pin this.
- Nil, key set, and boolean map inputs all map to the four `Controls` fields. Unknown keys and types throw `:invalid-controls`. All four WASD directions are tested against the initial yaw frame.

---

### Task 1: Move mutable game state into Goose session structs

**Files:**
- Modify: `gs/minecraft.goose`
- Test: commands in `/tmp` or shell verification only (no new file yet)

**Interfaces:**
- Consumes: existing `Game`, `Debris`, `Cell`, `Player`, `Vertex`, `Hit`, gfx handles, and gameplay helpers.
- Produces:
  - `struct Controls { w: bool, a: bool, s: bool, d: bool }`
  - `struct Pose { x: f32, y: f32, z: f32, yaw: f32, pitch: f32, velocity: f32 }`
  - `struct FrameFlags { running: bool, grounded: bool, crafting: bool, paused: bool }`
  - `struct FrameState { frame: i64, pose: Pose, selected: i32, tool: i32, progress: f32, flags: FrameFlags }`
  - `struct World` with fields: `game: Game`, `blocks: u8[VOLUME]`, `day_time: f32`, `lamps: float4[MAX_LAMPS]`, `lamp_count: i64`, `message: u8[..100]`, `message_time: f32`, `debris: Debris[MAX_DEBRIS]`, `next_debris: i64`, `column_top: i64[WIDTH * DEPTH]`, `dirty_chunks: bool[CHUNKS_X * CHUNKS_Z]`.
  - `struct ChunkMesh { vertices: gfx::Buffer, indices: gfx::Buffer, count: i64 }` replacing the old `Mesh` struct and its `dirty` field.
  - `struct Renderer` with fields: `atlas: gfx::Texture`, `sampler: gfx::Sampler`, `world_pipeline: gfx::Pipeline`, `sky_pipeline: gfx::Pipeline`, `hud_pipeline: gfx::Pipeline`, `hud_buffer: gfx::Buffer`, `debris_buffer: gfx::Buffer`, `chunks: ChunkMesh[CHUNKS_X * CHUNKS_Z]`.
  - `struct Play` with fields: `crafting: bool`, `paused: bool`, `help: bool`, `drawn: i64`, `elapsed: f32`, `accumulator: f32`, `progress: f32`, `mining_at: Cell`, `place_delay: f32`, `wait_for_buttons: bool`.
  - `struct Session { world: World, renderer: Renderer, play: Play, opened: bool, running: bool, frame_limit: i64 }`.
  - `fn gameplay_tests(w: World&)`, `fn run_game(s: Session&, seed: u32, frames: i64)`, `fn rebuild_chunk(w: World&, r: Renderer&, cx: i64, cz: i64)`, `fn rebuild_dirty(w: World&, r: Renderer&)`, `fn hud(s: Session&, ...)`.

- [ ] **Step 1: Run baseline verification and capture the expected test output**

Run from repository root:

```sh
goose check gs/minecraft.goose
GOOSE_GFX_HEADLESS=1 goose gs/minecraft.goose -- --test
```

Expected: `goose check` exits 0; the second command prints `mini minecraft: terrain, ray, mining, crafting, placement, movement, daylight and saves passed`.

- [ ] **Step 2: Add the structs and remove mutable globals**

In `gs/minecraft.goose`:

1. Add `Controls`, `Pose`, `FrameFlags`, `FrameState`, `World`, `ChunkMesh`, `Renderer`, `Play`, and `Session` definitions exactly as listed in Interfaces.
2. Replace the old `Mesh` struct with `ChunkMesh` (no `dirty` field).
3. Delete top-level `var game`, `blocks`, `day_time`, `wasd_w`, `wasd_a`, `wasd_s`, `wasd_d`, `meshes`, `lamps`, `lamp_count`, `message`, `message_time`, `debris`, `next_debris`, and `column_top`.
4. Delete the four `mc_key_*` exports (`mc_key_w`, `mc_key_a`, `mc_key_s`, `mc_key_d`) and their `wasd_*` references.
5. Keep all top-level `let` constants and pure helpers (`f3`, `cell`, `floor_cell`, `position`, `inside`, `index`, `solid`, `hash`, `overlaps`, `drop_slot`, `valid_save`, `tile_for`, `pixel`, `make_atlas`, `atlas_uv`, `offset`, `face_visible`, `glyph`, `quad`, `rect`, `text`, `centred`).

- [ ] **Step 3: Thread `World&`, `Renderer&`, and `Session&` through all stateful functions**

Add `w: World&` as the first parameter for functions that read/write `World` fields or call functions that do:

```text
sun_direction, daylight, horizon, advance_time, scatter, animate_debris, say,
block_at, put, dirty_all, dirty_at, find_lamps, edit, noise_value, noise,
ground_height, highest, tree, respawn, generate, eye, forward, blocked, wet,
supported, move_axis, walk, ray, pick_material, mining_seconds, mine, place,
can_craft, craft, craft_batches, save_image, restore, save_game, load_game,
sky_light, add_face, debris_vertices, next_goal, block_name, world_checksum,
gameplay_tests
```

Update body references to use `w.game`, `w.blocks`, `w.day_time`, `w.lamps`, `w.lamp_count`, `w.message`, `w.message_time`, `w.debris`, `w.next_debris`, `w.column_top`, and `w.dirty_chunks`. Update every call site to pass `w`. `dirty_all` and `dirty_at` set `w.dirty_chunks[...] = true`.

Change mesh rebuild functions to take both owners:

```text
rebuild_chunk(w: World&, r: Renderer&, cx: i64, cz: i64)
rebuild_dirty(w: World&, r: Renderer&)
```

Their bodies use `w.blocks`/`w.column_top`/`w.dirty_chunks` for world data and `r.chunks[...]` for GPU buffers and counts; after rebuilding a chunk set its `w.dirty_chunks` entry false.

`hud` takes `s: Session&` as its first parameter in addition to its existing rendering inputs, because it reads `s.world` and `s.play` state. Keep pure rendering helpers unchanged.

- [ ] **Step 4: Convert `run_game` and `main` to a local `Session`**

Change `run_game` to take `(s: Session&, seed: u32, frames: i64)`. Replace simulation references with `s.world.*`, renderer resources with `s.renderer.*`, frame/interaction locals with `s.play.*`, and lifecycle/config with `s.opened`, `s.running`, and `s.frame_limit`. Replace old `meshes` usages with `s.world.dirty_chunks` and `s.renderer.chunks`.

In `main`, create `var s: Session = Session { .. };` for the play path and `var w: World = World { .. };` for `--test`, then call `gameplay_tests(w)` and `run_game(s, seed, frames)`. Preserve the existing CLI parsing and output.

- [ ] **Step 5: Verify no mutable globals and standalone behavior**

Run from repository root:

```sh
goose check gs/minecraft.goose
test -z "$(grep -n '^var ' gs/minecraft.goose)"
GOOSE_GFX_HEADLESS=1 goose gs/minecraft.goose -- --test
GOOSE_GFX_HEADLESS=1 goose gs/minecraft.goose -- --seed 10 --frames 1
rm -f mini_minecraft.png
```

Expected: `goose check` exits 0, grep prints nothing, the test run prints the gameplay-tests passed line, and the frame run prints `drew 1 frames; saved mini_minecraft.png: true`.

- [ ] **Step 6: Commit**

```sh
git add gs/minecraft.goose
git commit -m "move minecraft game state into Goose session structs"
```

---

### Task 2: Export host-driven frame stepping and host-mode startup

**Files:**
- Modify: `gs/minecraft.goose`
- Rebuild: `gs/minecraft.h`, `gs/libminecraft.dylib`

**Interfaces:**
- Consumes: `Session`, `World`, `Renderer`, `Play`, `Controls`, `FrameState` from Task 1.
- Produces:
  - `fn init_renderer(r: Renderer&)`
  - `fn open_game(s: Session&, seed: u32, frames: i64) -> bool`
  - `fn close_game(s: Session&)`
  - `fn inspect_game(s: Session&) -> FrameState`
  - `fn step_game(s: Session&, c: Controls) -> FrameState`
  - Exports:
    - `export "mc_session_bytes" fn session_bytes() -> i64`
    - `export "mc_open" fn mc_open(s: Session&, seed: u32, frames: i64) -> bool`
    - `export "mc_step" fn mc_step(s: Session&, c: Controls) -> FrameState`
    - `export "mc_inspect" fn mc_inspect(s: Session&) -> FrameState`
    - `export "mc_close" fn mc_close(s: Session&)`

- [ ] **Step 1: Add `inspect_game` and frame-state projection**

Implement `inspect_game(s: Session&) -> FrameState` returning:

```goose
FrameState {
    frame: s.play.drawn,
    pose: Pose {
        x: s.world.game.player.feet.x,
        y: s.world.game.player.feet.y,
        z: s.world.game.player.feet.z,
        yaw: s.world.game.player.yaw,
        pitch: s.world.game.player.pitch,
        velocity: s.world.game.player.velocity,
    },
    selected: s.world.game.selected,
    tool: s.world.game.tool,
    progress: s.play.progress,
    flags: FrameFlags {
        running: s.running,
        grounded: s.world.game.player.grounded,
        crafting: s.play.crafting,
        paused: s.play.paused,
    },
}
```

- [ ] **Step 2: Split the loop into `open_game`, `step_game`, and `close_game`**

Add `init_renderer(r: Renderer&)` for the current renderer setup (atlas, sampler, pipelines, HUD buffer, debris buffer, chunks zeroed). It has no access to `World` or `Play`.

`open_game(s, seed, frames)` resets `World`, `Renderer`, `Play`, `opened`, `running`, and `frame_limit` fields, sets `s.frame_limit = frames`, then attempts `gfx::open("Goose: mini Minecraft", 1280, 800, gfx::WINDOW_RESIZABLE)`. On failure it prints the stderr `gfx: ...` line and returns false with `s.opened = false` and `s.running = false`. On success it calls `init_renderer(s.renderer)`, initializes `s.play.paused = !gfx::focused()`, `s.play.help = true`, `s.running = true`, `s.opened = true`, calls `generate(s.world, seed)`, and returns true.

`step_game(s, c)` returns `inspect_game(s)` immediately if `!s.opened || !s.running`. Otherwise call `if !gfx::frame() { s.running = false; return inspect_game(s); }` at the top and execute the existing frame body using `s.world`, `s.renderer`, `s.play`, and `c`. Increment `s.play.drawn`. If `s.frame_limit > 0 && s.play.drawn == s.frame_limit`, save the screenshot, print the existing `drew ... frames; saved mini_minecraft.png: ...` line, and set `s.running = false`. Return `inspect_game(s)`.

Use `gfx::key_down(...) || c.w`, `|| c.s`, `|| c.d`, and `|| c.a` for WASD directions. All other input remains hardware `gfx` input.

`close_game(s)` checks `s.opened`, calls `gfx::close()`, and sets `s.opened = false`, `s.running = false`. It must be safe to call twice and must not call `gfx::close()` when open failed.

- [ ] **Step 3: Add exports and host-mode `main`**

Add `session_bytes()` with a one-element local `Session` array:

```goose
export "mc_session_bytes" fn session_bytes() -> i64 {
    let one: Session[1] = [Session { .. }];
    return bytes_of(one).len;
}
```

Add the four export wrappers calling `open_game`, `step_game`, `inspect_game`, and `close_game`.

At the start of `main`, after `let argv = args();`, add:

```goose
if argv.len > 1 && argv[1] == "--host" { return; }
```

Keep the standalone CLI path working: `--test` runs `gameplay_tests`. Play mode opens the session, loops `while s.running { ignore step_game(s, Controls { .. }); }`, and calls `close_game(s)`.

- [ ] **Step 4: Build the shared library and header**

Run from repository root:

```sh
goose check gs/minecraft.goose
goose build --shared --header gs/minecraft.h -o gs/libminecraft.dylib gs/minecraft.goose
grep -E 'mc_(session_bytes|open|step|inspect|close)' gs/minecraft.h
```

Expected: `goose check` and the build exit 0. The header declares all five exports and has `struct FrameState_g` with fields in the spec order. Header `FrameState_g` size must be 48 when inspected by the bb layout in Task 3.

- [ ] **Step 5: Smoke-test host exports directly from bb**

Run from `bb/` with a temporary inline script that loads `../gs/libminecraft.dylib`, builds argv `["mini_minecraft" "--host"]` in a confined arena, calls `goose_init`, calls `mc_session_bytes`, allocates the session buffer, opens a seed 10 / frames 3 session, steps once with `{:w true :a false :s false :d false}`, and verifies the returned `FrameState` map has `:frame 1`, `:flags {:running true ...}`, and numeric `:pose`. Keep the arena open through `mc_close` and `goose_exit`.

Expected: the process exits 0 with the expected map values and no gfx misuse or panic.

- [ ] **Step 6: Commit**

```sh
git add gs/minecraft.goose gs/minecraft.h gs/libminecraft.dylib
git commit -m "export host-driven minecraft frame stepping"
```

---

### Task 3: Rewrite the Babashka session wrapper and core tests

**Files:**
- Modify: `bb/src/goose/minecraft.clj`
- Modify: `bb/bb.edn`
- Create: `bb/test/goose/minecraft_test.clj`

**Interfaces:**
- Consumes: exports from Task 2 and `../gs/libminecraft.dylib`.
- Produces:
  - `(defrecord Session [arena ptr thread closed?])`
  - `(defn open-session [{:keys [seed frames]}] -> Session)`
  - `(defn step! [session controls] -> FrameState map)`
  - `(defn inspect [session] -> FrameState map)`
  - `(defn close-session! [session] -> nil)`
  - `(defn validate [opts] -> {:ok ...} | {:error ...})` unchanged
  - `(defn start [{:keys [seed frames]}] -> nil)`
  - `(defn -main [& args])` unchanged CLI behavior
  - Private `controls-layout`, `frame-layout`, `active-session` atom, `normalize-controls`
  - `bb.edn` tasks: `minecraft-lib`, `minecraft-test`

- [ ] **Step 1: Add `minecraft-lib` and `minecraft-test` tasks to `bb/bb.edn`**

Use the existing `goose-test` task style:

```clojure
minecraft-lib (shell "goose" "build" "--shared"
                     "--header" "../gs/minecraft.h"
                     "../gs/minecraft.goose")
minecraft-test (do
                 (shell "bb" "minecraft-lib")
                 (shell "bb" "-cp" "test:src:."
                         "-e" "(require 'clojure.test 'goose.minecraft-test) (let [{:keys [fail error]} (clojure.test/run-tests 'goose.minecraft-test)] (System/exit (if (pos? (+ fail error)) 1 0)))"))
```

- [ ] **Step 2: Write the failing core tests in `bb/test/goose/minecraft_test.clj`**

Create tests with these names and assertions:

- `validate-opts`: assert default play opts seed 2026 frames -1, explicit seed/frames accepted, negative seed, zero frames, and over-max values return error maps.
- `layout-sizes`: assert `(ffi/sizeof @#'mc/controls-layout)` is 4 and `(ffi/sizeof @#'mc/frame-layout)` is 48.
- `inspect-does-not-advance`: open `{:seed 10 :frames 30}`, assert `inspect` twice is identical and `:frame` is 0, `:flags` has `:running true`; close in `finally`.
- `step-returns-frame-map`: open seed 10 frames 30, call `(step! s nil)` and assert `:frame` is 1, `:flags :running` true, `:pose` has keys `:x :y :z :yaw :pitch :velocity`, `:selected` and `:tool` are integers; close in `finally`.
- `controls-accept-nil-set-and-map`: verify `(step! s nil)`, `(step! s #{:w})`, `(step! s {:w true :a false :s false :d false})` all advance by one frame and return valid state; close in `finally`.
- `invalid-controls-rejected`: on an open session, assert `#{:x}`, `{:w 1}`, and `42` each throw `ExceptionInfo` with `{:error :invalid-controls}` and leave `:frame` at 0; close in `finally`.
- `second-open-rejected`: while one session is open, assert a second `open-session` throws `{:error :session-active}`; close the first, open a new one successfully, then close.
- `wrong-thread-rejected`: open on the test thread; run `step!` and `inspect` in a future that captures `(ex-data e)` and delivers it to a promise; assert both results are `{:error :wrong-thread}`; close on the owner thread.
- `closed-session-is-rejected`: open, call `close-session!` twice, assert `inspect` and `step!` throw `ExceptionInfo` with `(= :closed-session (:error (ex-data ...)))`.

Run `bb minecraft-test`. Expected: compilation or test errors because the new wrapper functions do not exist yet.

- [ ] **Step 3: Implement layout, library binding, and session wrapper**

In `bb/src/goose/minecraft.clj`:

1. Define the packed-compatible layouts:

```clojure
(def ^:private controls-layout
  [:struct [[:w :bool] [:a :bool] [:s :bool] [:d :bool]]])

(def ^:private pose-layout
  [:struct [[:x :float] [:y :float] [:z :float] [:yaw :float] [:pitch :float] [:velocity :float]]])

(def ^:private frame-flags-layout
  [:struct [[:running :bool] [:grounded :bool] [:crafting :bool] [:paused :bool]]])

(def ^:private frame-layout
  [:struct [[:frame :int64]
            [:pose pose-layout]
            [:selected :int32]
            [:tool :int32]
            [:progress :float]
            [:flags frame-flags-layout]]])
```

2. Keep lazy `library` delay for `ffi/load-library` with `:mac "../gs/libminecraft.dylib"` and `:linux "../gs/libminecraft.so"`. Add private `api` delay binding:
   - `:goose-init` `ffi/cfn lib "goose_init" [:int :pointer] :void`
   - `:goose-exit` `ffi/cfn lib "goose_exit" [] :void`
   - `:session-bytes` `ffi/cfn lib "mc_session_bytes" [] :int64`
   - `:open` `ffi/cfn lib "mc_open" [:pointer :uint32 :int64] :bool`
   - `:step` `ffi/cfn lib "mc_step" [:pointer controls-layout] frame-layout`
   - `:inspect` `ffi/cfn lib "mc_inspect" [:pointer] frame-layout`
   - `:close` `ffi/cfn lib "mc_close" [:pointer] :void`

3. Add `(def ^:private active-session (atom false))` and keep the `c-argv` helper. `open-session` validates opts first, claims `active-session` with `compare-and-set! false true` or throws `{:error :session-active}`, then derefs `api` and creates one `confined-arena`. Build argv `["mini_minecraft" "--host"]` in that arena, call `goose-init` with `(count argv)` and its pointer, query `:session-bytes`, allocate `(ffi/alloc arena n)`, and call `:open` with seed and frames. If `:open` returns false, throw `(ex-info "game open failed" {:error :open-failed})` without calling `mc_close`. On success return `(->Session arena ptr (Thread/currentThread) (atom false))`. Wrap the whole sequence so any thrown exception calls `goose-exit`, closes the arena, and resets `active-session` to false before rethrowing.

4. Implement `ensure-open!` to check the closed atom first and throw `{:error :closed-session}`, then compare the stored thread to `(Thread/currentThread)` and throw `{:error :wrong-thread}`.

5. Implement `normalize-controls` strictly:
   - nil returns `{:w false :a false :s false :d false}`.
   - A map must use only `#{:w :a :s :d}` keys with boolean values; omitted keys are false.
   - A set or sequence must contain only `#{:w :a :s :d}`; the result maps membership to booleans.
   - Any other input or unknown keys and values throw `ex-info` with `{:error :invalid-controls :controls controls}`.

6. Implement `step!` and `inspect` after `ensure-open!`. Pass normalized controls to `:step` and the pointer to `:inspect`.

7. Implement idempotent `close-session!`. If already closed, return nil. Otherwise call `ensure-open!`, compare-and-set the closed atom from false to true, call `:close`, then `goose-exit`, close the arena, and reset `active-session` to false in nested `finally` blocks.

8. Reimplement `start` as validate, `open-session`, loop while `(get-in (step! s nil) [:flags :running])`, and `close-session!` in `finally`. Keep `-main` CLI parsing and exit handling.

- [ ] **Step 4: Run core tests**

Run from `bb/`:

```sh
bb minecraft-test
```

Expected: all tests pass, no gfx misuse, no window left open.

- [ ] **Step 5: Commit**

```sh
git add bb/src/goose/minecraft.clj bb/bb.edn bb/test/goose/minecraft_test.clj
git commit -m "drive minecraft from Clojure with a host-owned session"
```

---

### Task 4: Movement, lifecycle, standalone CLI, and regression verification

**Files:**
- Modify: `bb/test/goose/minecraft_test.clj`
- Rebuild if changed: `gs/minecraft.h`, `gs/libminecraft.dylib`

**Interfaces:**
- Consumes: wrapper API from Task 3 and exported game from Task 2.
- Produces: integration tests and verified end-to-end behavior.

- [ ] **Step 1: Add failing integration tests**

Add to `bb/test/goose/minecraft_test.clj`:

- `wasd-moves-in-expected-direction`: for each of `#{:w}`, `#{:s}`, `#{:a}`, `#{:d}`, open a seed 10 frames 60 session, read initial pose, call `step!` 12 times with that key, read final pose, and assert horizontal delta magnitude > 0.2 and sign against initial yaw:
  - W: `dx * sin(yaw) + dz * -cos(yaw) > 0`
  - S: same `< 0`
  - D: `dx * cos(yaw) + dz * sin(yaw) > 0`
  - A: same `< 0`
  Close each session in `finally`.
- `frame-limit-stops-and-freezes-inspect`: open `{:seed 10 :frames 2}`, step twice, assert `:flags :running` is false and `:frame` is 2; call `inspect` and a third `step!` and assert both equal the second result and frame remains 2; close.
- `repeated-open-close-works`: open, step once with nil, inspect, close; repeat twice and assert each cycle starts at `:frame 0` and returns a valid state.
- `standalone-cli-runs-headless`: using `babashka.process`, run `bb -m goose.minecraft --seed 10 --frames 1` from `bb/` with `GOOSE_GFX_HEADLESS=1`, capture stdout/stderr/exit, preserve and delete any `mini_minecraft.png`, assert exit 0 and output contains `drew 1 frames; saved mini_minecraft.png: true`.
- `failed-open-is-clean`: spawn a child `bb -e` from `bb/` with env `GOOSE_GFX_HEADLESS=1` and `SDL_VIDEO_DRIVER=invalid_driver_test`, attempt `(open-session {:seed 1 :frames 2})`, catch the exception, print `(:error (ex-data e))`, and exit. Assert the child prints `:open-failed` and exits 0 without calling `mc_close` or gfx frame.

Run `bb minecraft-test`. Expected: tests fail if any of the controls, stop, lifecycle, open-failure, or CLI behavior is not yet implemented.

- [ ] **Step 2: Fix any failing behavior in Goose or wrapper**

Use failures to correct frame-limit tracking, `step!`/`inspect` closed and thread checks, open-failure cleanup, or CLI error handling. Keep exports and Clojure signatures unchanged.

- [ ] **Step 3: Run full verification**

Run from repository root and `bb/`:

```sh
goose check gs/minecraft.goose
test -z "$(grep -n '^var ' gs/minecraft.goose)"
goose build --shared --header gs/minecraft.h -o gs/libminecraft.dylib gs/minecraft.goose
cd bb && bb minecraft-test && bb goose-test
cd .. && clj-kondo --lint bb/src/goose/minecraft.clj bb/test/goose/minecraft_test.clj
```

Expected: `goose check`, grep, build, both test tasks, and clj-kondo succeed with 0 failures and 0 warnings. `bb goose-test` stays green as the export ABI regression.

- [ ] **Step 4: Measure frame-step overhead and inspect results**

Run a bb measurement script that opens a session and times 1000 `inspect` calls and 1000 `step!` calls, then records the per-call nanoseconds. Expected: inspect and step wrapper overhead stays in the microsecond range, consistent with the 1.65 us/step probe. Report the observed numbers.

- [ ] **Step 5: Commit**

```sh
git add bb/test/goose/minecraft_test.clj gs/minecraft.h gs/libminecraft.dylib
git commit -m "verify minecraft frame-step controls and lifecycle"
```
