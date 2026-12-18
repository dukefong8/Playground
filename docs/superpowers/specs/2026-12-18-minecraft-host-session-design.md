# Host-owned Minecraft session and frame-step export design

## Goal

Move the Goose block-world game (`gs/minecraft.goose`) off mutable top-level state and expose a host-driven frame API to Babashka.

Babashka owns the session memory, passes per-frame controls as a Goose value, and steps the game one frame at a time. Controls cover movement, look, mouse/pointer/wheel, slots, buttons, and actions. Babashka reads a typed `FrameState` snapshot back as a Clojure map. There are no mutable global `var`s for controls or session state.

## Systems traced

| System | Contract | Owner |
|---|---|---|
| Gameplay/world simulation | Player, blocks, time, lamps, debris, derived column heights, messages, and dirty-chunk markers | `World` inside Goose |
| GPU renderer and mesh cache | Textures, samplers, pipelines, vertex/index buffers, and per-chunk GPU buffers | `Renderer` inside Goose |
| Interactive frame loop | Play/pause/crafting mode, timers, mining progress, menu state, frame counter | `Play` inside Goose |
| Goose session boundary | Open/close/running state, frame limit, controls input, frame snapshot | `Session` inside Goose |
| Host resource lifecycle | Session memory, argv memory, library handle, arena lifetime, thread affinity, active-session exclusion | Babashka `Session` record |
| Build and regression gates | Shared library/header regeneration, export ABI tests, standalone CLI, gameplay tests | `bb.edn` tasks and test suites |

`gs/minecraft.goose` keeps immutable top-level `let` constants only. Every mutable value lives in the structures above.

## Prototype findings

The probes used the local `goose` compiler and `babashka.ffi`.

### 1. Host-owned `Session` reference works

- An exported Goose function with a `Session&` parameter takes a C pointer.
- `babashka.ffi` binds the parameter as `:pointer` and can pass a pointer from `(ffi/alloc arena byte-count)`.
- A probe with a 256,068-byte session struct persisted state across calls and returned expected checksums.
- The host implements `mc_session_bytes` with `bytes_of([Session { .. }]).len` because `bytes_of` does not accept a plain struct. It returned 256,068 bytes in about 20 us.
- A session-sized allocation in a confined arena took about 9 us.
- Exports cannot be called before `goose_init`; `goose_init` returns once `main` returns and then exports are callable.

### 2. Packed header layout versus bb natural layout

- Generated headers wrap structs in `#pragma pack(push, 1)`; `babashka.ffi` layouts use natural alignment.
- A struct `{ flag: bool, count: i64, ratio: f32, ok: bool }` passed with a natural bb layout returned all zero fields. Mismatched field offsets fail silently.
- `:bool` in a bb layout is one byte, accepts Clojure booleans on the way in, and returns Clojure booleans on the way out.
- Field order and any trailing Goose `pad N` must make the packed C size equal the natural bb layout size.
- Verified the initial 4-bool `Controls` prototype is 4 bytes in both layouts and accepts a struct map directly. The final `Controls` extends this to 52 bytes with float look/pointer fields, a slot, and action/button booleans.
- Verified the initial 48-byte `FrameState` probe round-trips frame number, nested pose, selection, tool, progress, and nested boolean flags. The final 56-byte layout adds the `help` flag and trailing padding. See Data model for the final layout.

### 3. Host startup must return from Goose `main`

- Exports are refused until `goose_init` runs; the host must call `goose_init` before `mc_session_bytes` or any other export.
- If `main` blocks in the game loop, the owner thread never returns to bb to call controls or inspection.
- A probe with `main` checking `argv[1] == "--host"` and returning immediately let bb call exports normally; standalone `main` behavior is unchanged when `--host` is absent.
- `os.args()` retains the host-provided argv memory after `goose_init` returns. Freeing the argv arena immediately after `goose_init` caused a later export that read args to segfault. The session arena must remain alive until `goose_exit`.
- Calling `goose_init(0, null)` yields an empty `args()` slice; an explicit `--host` flag is more reliable and self-documenting.

### 4. gfx frame and close lifecycle

- `gfx::open_headless` works without a window, reports `focused() == true`, and `gfx::frame()` advances frames.
- `gfx::quit()` makes the next `gfx::frame()` return false.
- Repeated open/frame/close cycles with a created vertex buffer succeeded three times; `gfx::open_count()` incremented and `gfx::misuse_count()` stayed zero.
- `gfx::close()` releases remaining GPU objects. A session close guard is still needed to make double close safe.
- Failed `gfx::open_headless`, for example with negative dimensions, returns false but increments the gfx misuse counter and breaks later gfx calls. Do not call `gfx::frame()` or `gfx::close()` after a failed open. Treat open failure as terminal for that process instance.

### 5. Per-frame crossing cost

- A bb loop of 200,000 calls passing a `Session&` pointer and a `Controls` map and returning a `FrameState` map took 329 ms on this machine during the initial 48-byte probe: about 1.65 us per step.
- Struct crossing and map conversion are negligible against a 16.6 ms frame budget.

## Ownership shapes considered

### Shape A: Session aggregates three owned components (selected)

`Session` owns `world: World`, `renderer: Renderer`, and `play: Play`, plus session lifecycle and configuration (`opened`, `running`, `frame_limit`).

- `World` owns all simulation and persistence state, including `dirty_chunks` flags because world mutations produce them.
- `Renderer` owns all GPU handles and per-chunk GPU buffers; it never owns block data or dirty flags.
- `Play` owns the interactive loop's mode, timers, and progress state.
- `Session` is the only owner of open/running state and frame limit.
- World-only functions take `World&`; renderer update functions take `(World&, Renderer&)`; frame/HUD/export functions take `Session&`.

This gives each state one owner, keeps world-only helpers independent of GPU handles, and lets dirty-chunk state be tested without a GPU. Callers pass only the components the function needs.

### Shape B: single World with GPU mesh buffers and UI fields (rejected)

The earlier shape put `meshes: Mesh[]` with GPU `gfx::Buffer` fields and UI flags in one `World`, and put the remaining flags/timers in `View`.

- It forced world-only mutations to carry GPU ownership and mixed UI state with simulation state.
- Rebuilding a chunk needed both block data and GPU buffers, so the boundary between simulation and renderer was implicit.
- It simplified signatures but violated one-owner-per-state and made headless gameplay tests harder.

Shape B is rejected. The implementation uses Shape A.

### Shape C: whole-session pass by value (rejected)

Passing or returning the ~256 KB `Session` by value every frame avoids host pointer allocation but copies the block grid every frame and makes the packed C ABI much harder to describe. Rejected in favor of the host-owned `Session&` pointer.

## Data model

All state fields previously held in top-level `var`s live in plain Goose structs. Fixed-size arrays stay inline; no root struct or pool is required.

```goose
struct Controls {
    look_dx: f32, look_dy: f32, wheel: f32, pointer_x: f32, pointer_y: f32,
    slot: i32,
    w: bool, a: bool, s: bool, d: bool,
    jump: bool, run: bool, sneak: bool,
    look_left: bool, look_right: bool, look_up: bool, look_down: bool,
    e_down: bool, e_pressed: bool,
    help_pressed: bool, pause_pressed: bool, craft_pressed: bool,
    save_pressed: bool, load_pressed: bool, screenshot_pressed: bool,
    pointer_active: bool,
    mouse_left_down: bool, mouse_left_pressed: bool,
    mouse_right_down: bool, mouse_right_pressed: bool,
    mouse_middle_down: bool, mouse_middle_pressed: bool,
    pad 2,
}

struct Pose { x: f32, y: f32, z: f32, yaw: f32, pitch: f32, velocity: f32 }
struct FrameFlags { running: bool, grounded: bool, crafting: bool, paused: bool, help: bool }
struct FrameState {
    frame: i64,
    pose: Pose,
    selected: i32,
    tool: i32,
    progress: f32,
    flags: FrameFlags,
    pad 7,
}

struct World {
    game: SaveHeader,
    blocks: u8[VOLUME],
    day_time: f32,
    lamps: float4[MAX_LAMPS],
    lamp_count: i64,
    message: u8[..100],
    message_time: f32,
    debris: Debris[MAX_DEBRIS],
    next_debris: i64,
    column_top: i64[WIDTH * DEPTH],
    dirty_chunks: bool[CHUNKS_X * CHUNKS_Z],
}

struct ChunkMesh {
    vertices: gfx::Buffer,
    indices: gfx::Buffer,
    count: i64,
}

struct Renderer {
    atlas: gfx::Texture,
    sampler: gfx::Sampler,
    world_pipeline: gfx::Pipeline,
    sky_pipeline: gfx::Pipeline,
    hud_pipeline: gfx::Pipeline,
    hud_buffer: gfx::Buffer,
    debris_buffer: gfx::Buffer,
    chunks: ChunkMesh[CHUNKS_X * CHUNKS_Z],
}

struct Play {
    crafting: bool,
    paused: bool,
    help: bool,
    drawn: i64,
    elapsed: f32,
    accumulator: f32,
    progress: f32,
    mining_at: Cell,
    place_delay: f32,
    wait_for_buttons: bool,
}

struct Session {
    world: World,
    renderer: Renderer,
    play: Play,
    opened: bool,
    running: bool,
    frame_limit: i64,
    pause_on_blur: bool,
}
```

`dirty_chunks` replaces the `dirty` field on the old `Mesh` struct. The old `meshes` global becomes `renderer.chunks`.

`pause_on_blur` is session configuration. When true, which is the standalone CLI default, focus loss pauses the simulation as before. When false, focus loss is ignored; only an explicit pause action stops the simulation, so host-driven controls continue working while the window is unfocused. In either mode, a focused playing session restores relative mouse capture after a focus loss that released it.

## Session lifecycle

- `mc_open` starts from a zeroed host allocation, resets all `Session` fields, attempts `gfx::open`, and only sets `opened = true` after renderer initialization succeeds. On failure it returns false with `opened = false` and `running = false`; it prints the existing gfx error line and does not call `gfx::close`.
- `mc_step` on a closed/unopened session returns `mc_inspect` unchanged and does not call gfx.
- `mc_step` while running calls `gfx::frame()` first. A false result sets `running = false` and returns the snapshot. After the frame body increments `drawn`, reaching `frame_limit > 0` saves the screenshot, prints the existing completion line, sets `running = false`, and returns the snapshot.
- `mc_inspect` is a pure read of `world` and `play` into `FrameState`.
- `mc_close` calls `gfx::close` only when `opened` is true, then sets `opened = false` and `running = false`. Repeated calls are safe no-ops.

## Exported functions

```goose
export "mc_session_bytes" fn session_bytes() -> i64
export "mc_open" fn mc_open(s: Session&, seed: u32, frames: i64, pause_on_blur: bool) -> bool
export "mc_step" fn mc_step(s: Session&, c: Controls) -> FrameState
export "mc_inspect" fn mc_inspect(s: Session&) -> FrameState
export "mc_close" fn mc_close(s: Session&)
```

`mc_step` combines passed `Controls` with physical keyboard/mouse input using logical OR and applies injected edges, mouse deltas, wheel steps, slots, and pointer coordinates when active. `mc_inspect` returns the current snapshot without advancing the game.

## Babashka API

`bb/src/goose/minecraft.clj` exposes:

- `validate` unchanged.
- `open-session [opts]` returning a `Session` record that owns one confined arena for argv and the native session buffer, plus the session pointer, the owner thread, and a closed flag. `:pause-on-blur?` defaults to true; false keeps the simulation and per-frame controls active when the window is unfocused.
- `step! [session controls]` returning a Clojure `FrameState` map.
- `inspect [session]` returning a Clojure `FrameState` map.
- `close-session! [session]` idempotently calling `mc_close`, `goose_exit`, and closing the arena.
- `start [opts]` preserved as an open/loop/close blocking wrapper.
- `-main` preserved for standalone CLI.

`step!` accepts nil, a set/sequence of held key tokens (`:w :a :s :d :space :shift :ctrl :left :right :up :down :e`), or a controls map with optional `:held`, `:pressed` (including `:h :escape :c :f5 :f9 :f12 :e` and slots `1`-`8`), and `:mouse` groups (`:active?`, `:x`, `:y`, `:dx`, `:dy`, `:wheel`, and button maps with `:down`/`:pressed`) or direct canonical fields. Unknown tokens/keys or malformed control values throw `ex-info` with `{:error :invalid-controls}`. `:frames -1` (or omitting frames) plays until the window closes.

`bb/src/goose/minecraft/repl.clj` runs the game loop on the main thread with an nREPL server thread, exposes `state`, `session`, `running?`, `watching?`, `hold!`, `send!`, `run-on-main!`, `watch!`, and `reload!`, and leaves `goose.minecraft.runtime` and `goose.minecraft.repl` out of clj-reload so a session survives wrapper reloads.

The wrapper enforces three host invariants with clear exceptions instead of letting native code abort:

- One active session per process (`:session-active`); the active lock is released on close or any failed open (including library-load failure).
- Calls must run on the thread that opened the session (`:wrong-thread`).
- Calls on a closed or failed session throw `{:error :closed-session}`; close is idempotent.

## Refinement log

- Split the earlier `World`/`View` shape into `World`, `Renderer`, and `Play` so GPU handles, simulation state, and interactive state each have one owner.
- Moved render invalidations to `World.dirty_chunks`; `Renderer.chunks` contains only GPU buffers and counts.
- Moved `opened`, `running`, and `frame_limit` to `Session`; renderer and play state no longer own session lifecycle.
- Added Clojure wrapper process guards for single active session, owner thread, and strict control-shape validation.
- Extended `Controls` and the Clojure normalization layer to all player inputs, including movement modifiers, arrow look, mouse/pointer/wheel, slots, mouse buttons, and action keys.
- Added `pause_on_blur` session configuration and focus-gain mouse recapture for host-driven play.
- Added main-thread nREPL control, persistent/one-shot input injection, file-watch hot reload, and strict CLI numeric flag validation.

## Non-goals

- Window embedding or a new headless CLI flag unless needed by tests; tests may set `GOOSE_GFX_HEADLESS=1`.
- Changing game mechanics, save format, rendering behavior, or refactoring unrelated bb namespaces.
