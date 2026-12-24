# World/Player Deep Module Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace raw session/pose writes with revision-guarded world snapshots and atomic batch edits, an explicit flight mode, and a per-run main-thread executor so two bb nREPL clients can build and fly concurrently.

**Architecture:** Goose owns all world/player invariants and the world revision. `goose.minecraft.runtime` hides the native Session. `goose.minecraft.control` owns a per-run bounded main-thread executor. Stateless `goose.minecraft.world` and `goose.minecraft.player` modules expose snapshot, apply, flight, and observer functions.

**Tech Stack:** Jolt 0.8.36, Goose static/shared C output, `jolt.ffi`, `jolt.nrepl`, `bb repl --connect`.

**Spec:** `docs/superpowers/specs/2026-12-24-world-player-api-design.md`

## Global Constraints

- World dimensions: `WIDTH = 80`, `HEIGHT = 40`, `DEPTH = 80`, `VOLUME = 256000`, `MAX_LAMPS = 16`.
- Block IDs: `AIR = 0` through `LAMP = 12`; `BEDROCK = 11`, `LAMP = 12`; save version `1`.
- `MAX_EDITS_PER_APPLY = 4096`.
- Flight envelope: feet x in `[RADIUS, WIDTH-RADIUS]`, z in `[RADIUS, DEPTH-RADIUS]`, y in `[1.0, 104.0]`, pitch in `[-1.5, 1.5]`, finite yaw normalized to `[-PI, PI]`.
- Executor: queue capacity `64`, drain budget at most `8` tasks or `2 ms` per frame, owner `Thread` checked by `identical?`, errors `:no-main-loop`, `:session-closed`, `:queue-full`.
- `goose.minecraft.runtime` is the only namespace holding Session handles, pointers, arenas, or FFI bindings. No public Session accessor.
- Do not overwrite `../gs/libminecraft.dylib` while a game process has it loaded; rebuild it atomically.
- Keep `jl-minecraft` standalone: no `jolt.reload` or `filewatch` dependency.

## Review Focus

- Gameplay `edit()` bumps `World.revision`, so a snapshot taken before mining/placing fails on stale apply.
- Duplicate edits resolve last-write-wins before exact lamp counting, bedrock validation, and rollback.
- Queue shutdown, caller interruption, stale task replay, and drain budget fairness are tested directly.
- Flight save/load works above y=48, flight suspends `walk`, and `land!` restores normal physics.
- Snapshot buffer bounds, NaN/out-of-envelope pose, and >4096-edit batches fail with explicit errors.

---

### Task 1: Goose revisioned world snapshot and transactional batch apply

**Files:**
- Modify: `../gs/minecraft.goose`

**Interfaces:**
- Consumes: existing `World`, `edit`, `valid_save`, `dirty_chunks`, `find_lamps`.
- Produces:
  - `World.revision: i64`
  - internal `snapshot_blocks(w: World&, out: u8[:], out_revision: i64&) -> i64`
  - internal `apply_world_edits(w: World&, expected_revision: i64, xyz: const i32[:], blocks: const u8[:]) -> i64`
  - exports `mc_world_snapshot(s: Session&, out: u8[:], out_revision: i64&) -> i64`
  - exports `mc_world_apply(s: Session&, expected_revision: i64, xyz: const i32[:], blocks: const u8[:]) -> i64`
  - error codes `-1..-8` as specified in the spec.

- [ ] **Step 1: Add failing Goose gameplay assertions**

In `gameplay_tests(w)`, add exact contract assertions:

```goose
    // Revisioned snapshot and transactional apply.
    generate(w, 123);
    w.revision = 7;
    var snap: u8[VOLUME] = [0; VOLUME];
    var snap_rev: i64 = -1;
    assert(snapshot_blocks(w, snap, snap_rev) == VOLUME);
    assert(snap_rev == 7);
    let one_xyz: i32[3] = [10, 5, 10];
    let stone_block: u8[1] = [STONE];
    assert(apply_world_edits(w, 7, one_xyz, stone_block) == 8);
    assert(block_at(w, cell(10, 5, 10)) == STONE);
    assert(apply_world_edits(w, 7, one_xyz, stone_block) == -4);
    let floor_xyz: i32[3] = [0, 0, 0];
    let air_block: u8[1] = [AIR];
    assert(apply_world_edits(w, w.revision, floor_xyz, air_block) == -5);
    let bad_block: u8[1] = [99];
    assert(apply_world_edits(w, w.revision, one_xyz, bad_block) == -3);
    let tiny: u8[5] = [0; 5];
    var tiny_rev: i64 = -1;
    assert(snapshot_blocks(w, tiny, tiny_rev) == -1);
    let before_edit_rev = w.revision;
    edit(w, cell(19, 5, 19), COBBLE);
    assert(w.revision == before_edit_rev + 1);
```

Also assert in the test: 17 distinct LAMP edits return `-6` and leave blocks unchanged; duplicate edits to one cell resolve last-write-wins; editing a distant cell while the player is already blocked succeeds; editing a cell overlapping the player from an unblocked state returns `-7` and rolls back; array-length mismatch returns `-1`; a 4097-edit batch returns `-8`.

- [ ] **Step 2: Run the Goose test and watch it fail**

Run: `cd ../gs && GOOSE_GFX_HEADLESS=1 goose minecraft.goose -- --test`
Expected: FAIL compiling `snapshot_blocks` / `apply_world_edits` as undefined.

- [ ] **Step 3: Implement revision and the two exports**

Add `revision: i64` to `World`. Increment it in `edit()` when the block actually changes, in `restore()` after a valid restore, and once in `apply_world_edits` on success. Reset it to `0` in `generate()`.

`snapshot_blocks` must check `out.len >= VOLUME` before indexing, copy in existing index order, write `out_revision`, and return `VOLUME` or `-1`.

`apply_world_edits` must:
1. Check `xyz.len == blocks.len * 3` and count `<= 4096` first.
2. Check `expected_revision == w.revision` before any mutation.
3. Validate coordinates (`inside`) and block IDs (`<= LAMP`).
4. Normalize duplicate coordinates last-write-wins into an internal net change set.
5. Validate net final state: every `y=0` block is BEDROCK; exact LAMP block count is `<= MAX_LAMPS` (do not infer from `find_lamps`); reject only if the player was unblocked before and blocked after.
6. Apply net changes atomically, mark each changed cell's 3x3 chunk neighborhood dirty, refresh lamps once, increment revision, and return the new revision. On any error leave blocks, lamps, dirty flags, and revision unchanged.

Add thin export wrappers calling these helpers through `s.world`.

- [ ] **Step 4: Run Goose test and syntax check**

Run: `cd ../gs && goose check minecraft.goose && GOOSE_GFX_HEADLESS=1 goose minecraft.goose -- --test`
Expected: `mini minecraft: ... passed` and exit `0`.

- [ ] **Step 5: Commit**

```sh
git add ../gs/minecraft.goose
git commit -m "add revisioned world snapshot and transactional batch apply"
```

---

### Task 2: Goose flight mode and shared pose validation

**Files:**
- Modify: `../gs/minecraft.goose`

**Interfaces:**
- Consumes: `World.game.player`, `walk`, `valid_save`, `restore`, `supported`.
- Produces:
  - `World.flying: bool`
  - internal `valid_player_pose(p: const Player&) -> bool`
  - internal `set_flying_pose(w: World&, x: f32, y: f32, z: f32, yaw: f32, pitch: f32) -> i64`
  - internal `land_player(w: World&) -> i64`
  - exports `mc_player_fly(s: Session&, x,y,z,yaw,pitch: f32) -> i64`
  - exports `mc_player_land(s: Session&) -> i64`

- [ ] **Step 1: Add failing Goose flight/save assertions**

In `gameplay_tests(w)` add:

```goose
    let high = Player {
        feet: float3 { 40.5, 60.0, 40.5 },
        velocity: 0.0, yaw: 0.0, pitch: -0.2, grounded: false };
    w.game.player = high;
    assert(valid_save(w.game, w.blocks));
    var high_image = save_image(w);
    w.flying = true;
    w.game.player.feet.y = 20.0;
    assert(restore(w, high_image));
    assert(abs(w.game.player.feet.y - 60.0) < 0.001 && !w.flying);
    assert(valid_player_pose(Player { feet: float3 { 40.5, 104.0, 40.5 }, .. }));
    assert(!valid_player_pose(Player { feet: float3 { 40.5, 104.1, 40.5 }, .. }));
    assert(set_flying_pose(w, 40.5, 60.0, 40.5, 0.0, -0.2) == 0 && w.flying);
    assert(set_flying_pose(w, 40.5, 104.1, 40.5, 0.0, 0.0) == -2);
    assert(land_player(w) == 0 && !w.flying);
```

- [ ] **Step 2: Run Goose test and watch it fail**

Run: `cd ../gs && GOOSE_GFX_HEADLESS=1 goose minecraft.goose -- --test`
Expected: FAIL mentioning missing `valid_player_pose` or `set_flying_pose`.

- [ ] **Step 3: Implement flight state, shared validator, and exports**

Add `FLY_MAX_Y: f32 = HEIGHT as f32 + 64.0` and `valid_player_pose(p)` checking finite values, horizontal bounds using `RADIUS`/`WIDTH`/`DEPTH`, `1.0 <= feet.y <= FLY_MAX_Y`, and `abs(pitch) <= 1.5`. Use it in `valid_save` and `set_flying_pose`.

Add `flying: bool` to `World` (not in `SaveHeader`). `generate` and `restore` clear it. `set_flying_pose` validates via `valid_player_pose`, normalizes yaw to `[-PI, PI]`, writes pose fields (`velocity = 0`, `grounded = false`), sets `flying = true`; return `0`, `-1` for non-finite, `-2` for out-of-envelope. `land_player` sets `flying = false`, `velocity = 0`, and derives `grounded = supported(w, feet)`. In `step_game`, skip the `walk()` position/velocity integration while `s.world.flying`; still advance elapsed time/debris and render. Export wrappers call helpers through `s.world`.

- [ ] **Step 4: Run Goose test**

Run: `cd ../gs && goose check minecraft.goose && GOOSE_GFX_HEADLESS=1 goose minecraft.goose -- --test`
Expected: passed exit `0`.

- [ ] **Step 5: Commit**

```sh
git add ../gs/minecraft.goose
git commit -m "add explicit flight mode and shared pose validation"
```

---

### Task 3: Per-run main-thread executor and hidden Session

**Files:**
- Modify: `src/goose/minecraft/control.clj`
- Modify: `src/goose/minecraft/repl.clj`
- Modify: `src/goose/minecraft/server.clj`
- Modify: `test/goose/minecraft_test.clj`

**Interfaces:**
- Consumes: `control/run!`, `goose.minecraft/open-session`, `step!`, `close-session!`.
- Produces:
  - `control/run-on-main!` with `:no-main-loop`, `:session-closed`, `:queue-full` errors.
  - no public `control/session`, `repl/session`, or `server/session`; optional `control/session-info` returns plain data only if tests need it.
  - `control/run!` executor semantics: queue cap 64, drain budget 8 tasks or 2 ms per frame, owner Thread identity, cancellation, shutdown drain.

- [ ] **Step 1: Add failing executor/lifecycle tests**

Add tests to `minecraft_test.clj`:

```clojure
(deftest run-on-main-without-loop-fails-fast
  (let [task (future
               (try (control/run-on-main! (fn [] :wrong))
                    :returned
                    (catch clojure.lang.ExceptionInfo e (ex-data e))))
        result (deref task 500 :timeout)]
    (is (= {:error :no-main-loop} result))))

(deftest main-thread-identity-not-name
  ;; Start control/run! on a future thread with fake open/step/close;
  ;; from a differently named thread submit and assert result came from owner.
  ...)

(deftest queued-task-cancelled-on-interrupt
  ;; Block fake step! on a promise; submit from future; interrupt future;
  ;; release step and assert task body did not run.
  ...)

(deftest loop-shutdown-fails-pending-tasks-and-clears-queue
  ;; Queue a task during final step; loop returns; assert task future gets
  ;; {:error :session-closed}; start a new loop and assert old task never runs.
  ...)

(deftest drain-budget-leaves-tasks-for-next-frame
  ;; Queue 20 tasks before releasing fake step!; assert first frame executes
  ;; at most 8 and remaining tasks execute on later frames.
  ...)
```

Update `repl-start-serves-nrepl-while-game-runs` to stop asserting raw `:ptr`/`:arena`; assert `(some? (goose.minecraft.repl/state))` and that `session` vars are not public.

- [ ] **Step 2: Run tests and watch them fail**

Run: `GOOSE_GFX_HEADLESS=1 jolt -A:test -e "(require 'clojure.test 'goose.minecraft-test) (clojure.test/test-vars [#'goose.minecraft-test/run-on-main-without-loop-fails-fast])"`
Expected: fails because `run-on-main!` queues and hangs, or no `:no-main-loop` error.

- [ ] **Step 3: Implement executor and remove raw Session exposure**

In `control.clj`, replace the global `main-tasks` queue with a per-run executor created inside `run!` and closed in `finally`:

- owner is `Thread/currentThread` at loop start; compare with `identical?`;
- bounded queue capacity 64; full queue throws `ex-info` `{:error :queue-full}`;
- non-owner submit creates `{:run? (atom true) :f f :result promise}`; interrupted wait sets `run?` false and removes/marks the task; drain skips false;
- no active executor throws `:no-main-loop`; closed executor throws `:session-closed`;
- `finally` marks executor closed, fails all queued tasks with `:session-closed`, and removes it from the active atom;
- `drain-main-tasks!` runs at most 8 tasks or 2 ms per frame; remaining tasks wait for the next frame.

Remove `session` public vars/aliases from `control.clj`, `repl.clj`, and `server.clj`. Keep the open Session only in the loop and runtime private state. Update existing tests that inspected `:ptr`/`:arena`.

- [ ] **Step 4: Run the Minecraft suite**

Run: `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -m goose.minecraft-test-runner`
Expected: all tests pass, `0 failures, 0 errors`.

- [ ] **Step 5: Commit**

```sh
git add src/goose/minecraft/control.clj src/goose/minecraft/repl.clj src/goose/minecraft/server.clj test/goose/minecraft_test.clj
git commit -m "add per-run main-thread executor and hide native session"
```

---

### Task 4: Runtime FFI bindings and Jolt world module

**Files:**
- Modify: `src/goose/minecraft/runtime.clj`
- Create: `src/goose/minecraft/world.clj`
- Create: `test/goose/world_test.clj`
- Modify: `test/goose/minecraft_test_runner.clj`
- Regenerate: `../gs/minecraft.h`, `../gs/libminecraft.dylib`

**Interfaces:**
- Consumes: Goose exports `mc_world_snapshot`, `mc_world_apply`; `control/run-on-main!`.
- Produces:
  - `runtime/world-snapshot` -> `[revision byte-array]` or `ex-info`
  - `runtime/world-apply! expected-revision xyz-int-array blocks-byte-array` -> new revision or `ex-info`
  - `goose.minecraft.world/snapshot`, `block-at`, `surface-y`, `region`, `apply-edits!` as specified in the spec.

- [ ] **Step 1: Rebuild the shared Goose library and header**

Ensure no game process is using `../gs/libminecraft.dylib`, then run:

```sh
cd ../gs && goose build --shared --header minecraft.h -o /tmp/libminecraft.dylib minecraft.goose
cp /tmp/libminecraft.dylib .libminecraft.dylib.new
mv .libminecraft.dylib.new libminecraft.dylib
```

Expected: header declares `mc_world_snapshot` and `mc_world_apply`.

- [ ] **Step 2: Write failing world module tests**

Create `test/goose/world_test.clj` with a `with-running-game` helper that runs `control/run!` on the test main thread and executes assertions in a helper future, ending with `(control/stop!)`. Add tests:

```clojure
(deftest snapshot-pure-helpers
  ;; snapshot returns {:revision r :blocks byte-array}; block-at OOB is nil;
  ;; surface-y OOB is nil; surface-y returns an integer >= 0 on generated terrain.
  ...)

(deftest apply-edits-validates-and-returns-new-revision
  ;; snapshot revision r; apply :stone at [10 5 10] returns r+1;
  ;; old revision r now throws {:error :stale-world};
  ;; snapshot sees :stone at 10,5,10; invalid block/y0/lamp-cap/too-many errors.
  ...)

(deftest duplicate-edits-and-lamp-cap
  ;; net-zero lamp duplicate batch returns a new revision without exceeding cap;
  ;; 17 LAMP edits throw {:error :lamp-limit} and blocks remain unchanged.
  ...)
```

Update `minecraft_test_runner.clj` to require and run `goose.world-test`.

- [ ] **Step 3: Run world tests and watch them fail**

Run: `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -e "(require 'clojure.test 'goose.world-test) (clojure.test/run-tests 'goose.world-test)"`
Expected: FAIL because `goose.minecraft.world` does not exist.

- [ ] **Step 4: Implement runtime bindings and world module**

In `runtime.clj`:

- Keep an internal `active-session` handle; `open-session` sets it and `close-session!` clears it. `world-snapshot`/`world-apply!` look it up internally and call `ensure-open!`/owner check.
- Bind `mc_world_snapshot` as `[pointer [:by-value slice-u8] pointer] :int64` and `mc_world_apply` as `[pointer :int64 [:by-value slice-i32] [:by-value slice-u8]] :int64` using the existing by-value slice descriptor pattern from `test/goose/export_abi.clj`.
- Allocate the 8-byte revision cell and slice structs in a confined arena per call; unpack snapshot bytes with `ffi/read-array`; map Goose error codes to `ex-info` with `:error` keywords.

In `world.clj`:

- `WorldSnapshot` record with `:revision :x0 :y0 :z0 :width :height :depth :blocks`.
- `snapshot` calls `control/run-on-main!` around `runtime/world-snapshot`.
- `block-at` and `surface-y` are pure over the snapshot; `block-at` returns nil out of bounds; `surface-y` returns nil out of bounds, `-1` if no solid block, else highest solid y (water is not solid).
- `region` returns a sliced WorldSnapshot view with same revision.
- `apply-edits!` validates map keys, integer coordinates, block keywords, bounds, and <=4096 edits; packs `xyz` int-array and `blocks` byte-array; calls `control/run-on-main!` around `runtime/world-apply!`; returns new revision; maps errors.

- [ ] **Step 5: Run world + Minecraft tests**

Run: `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -m goose.minecraft-test-runner`
Expected: all world and existing Minecraft tests pass.

- [ ] **Step 6: Commit**

```sh
git add src/goose/minecraft/runtime.clj src/goose/minecraft/world.clj test/goose/world_test.clj test/goose/minecraft_test_runner.clj ../gs/minecraft.h ../gs/libminecraft.dylib
git commit -m "add world snapshot and revisioned batch apply module"
```

---

### Task 5: Player module and migration off raw pointers

**Files:**
- Create: `src/goose/minecraft/player.clj`
- Modify: `src/goose/minecraft/runtime.clj`
- Modify: `src/goose/minecraft/server.clj`
- Modify: `src/goose/minecraft/repl.clj`
- Modify: `drone.clj`
- Create: `test/goose/player_test.clj`
- Modify: `test/goose/minecraft_test.clj`
- Modify: `test/goose/minecraft_test_runner.clj`

**Interfaces:**
- Consumes: Goose exports `mc_player_fly`, `mc_player_land`; `control/run-on-main!`, `control/state`, `control/hold!`.
- Produces:
  - `runtime/player-fly! x y z yaw pitch` -> nil or `ex-info`
  - `runtime/player-land!` -> nil or `ex-info`
  - `goose.minecraft.player/pose`, `fly!`, `land!`
  - no raw-pointer require in `drone.clj`.

- [ ] **Step 1: Add failing player tests**

Create `test/goose/player_test.clj`:

```clojure
(deftest fly-suspends-walk-and-land-restores-physics
  ;; with running game: (player/fly! {:x 40.5 :y 60.0 :z 40.5 :yaw 0.0 :pitch -0.2})
  ;; hold :space/:w, wait several frames, assert pose stays at y≈60.0 and flying;
  ;; (player/land!), wait frames, assert pose.y decreases and grounded becomes false/true appropriately.
  ...)

(deftest fly-rejects-invalid-pose
  ;; y=105, pitch=1.6, ##NaN coordinate throw ExceptionInfo with :invalid-pose.
  ...)

(deftest public-session-accessors-are-gone
  ;; (nil? (ns-resolve 'goose.minecraft.control 'session))
  ;; (nil? (ns-resolve 'goose.minecraft.repl 'session))
  ;; (nil? (ns-resolve 'goose.minecraft.server 'session))
  ...)
```

Update `minecraft_test.clj` `repl-start-serves-nrepl-while-game-runs` to assert safe state via `repl/state` and public `player/pose` instead of Session pointers.

- [ ] **Step 2: Run player tests and watch them fail**

Run: `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -e "(require 'clojure.test 'goose.player-test) (clojure.test/run-tests 'goose.player-test)"`
Expected: FAIL because `goose.minecraft.player` does not exist.

- [ ] **Step 3: Implement player module and migrate drone**

In `runtime.clj`, bind:

```clojure
(ffi/defcfn ^:private mc-player-fly "mc_player_fly"
  [:pointer :float :float :float :float :float] :int64)
(ffi/defcfn ^:private mc-player-land "mc_player_land" [:pointer] :int64)
```

Use the private active session; map return `-1` to `:non-finite-pose`, `-2` to `:pose-out-of-bounds`, others to `:invalid-pose`, all via `ex-info` `{:error ...}`.

Create `player.clj`:

- `pose` returns latest `(:pose (control/state))`.
- `fly!` validates map has numbers `:x :y :z :yaw :pitch` (let Goose reject NaN/Inf/bounds), calls `control/run-on-main!` around `runtime/player-fly!`, returns nil; map errors to `ex-info`.
- `land!` calls `control/run-on-main!` around `runtime/player-land!`.

Update `drone.clj` to require `goose.minecraft.control` and `goose.minecraft.player`, remove `jolt.ffi` and offset constants, call `(player/fly! {:x ... :y ... :z ... :yaw ... :pitch ...})` each frame, and finish with `player/fly!` saved pose then `(player/land!)`. Add `goose.minecraft.world` and `goose.minecraft.player` requires to `server.clj` so they are included in built binaries.

- [ ] **Step 4: Run all Minecraft tests**

Run: `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -m goose.minecraft-test-runner`
Expected: all tests pass, including player tests and updated nREPL tests.

- [ ] **Step 5: Commit**

```sh
git add src/goose/minecraft/player.clj src/goose/minecraft/runtime.clj src/goose/minecraft/server.clj src/goose/minecraft/repl.clj drone.clj test/goose/player_test.clj test/goose/minecraft_test.clj test/goose/minecraft_test_runner.clj
git commit -m "add player flight module and remove raw session access"
```

---

### Task 6: Static binary, concurrent E2E, and documentation

**Files:**
- Modify: `test/goose/minecraft_test.clj`
- Modify: `scripts/build_minecraft_opt.sh` only if build closure requires additions
- Modify: `README.md`
- Modify: `deps.edn` only if test task needs new namespace or docs; existing `minecraft-opt` task stays.

**Interfaces:**
- Consumes: `goose.minecraft.world`, `goose.minecraft.player`, `goose.minecraft.server`, `jolt.repl` embedded nREPL.
- Produces: verified concurrent builder+flyer flow in built static binary, updated README.

- [ ] **Step 1: Add concurrent nREPL integration test**

Add a test to `minecraft_test.clj` that starts `server/start!` on the main thread with `:frames 30000 :pause-on-blur? false :nrepl-port 0 :nrepl-port-file port-file`, then from two helper connections/futures:
- connection A evals `(require '[goose.minecraft.player :as player])` and repeatedly `(player/fly! {:x 40.5 :y 60.0 :z 40.5 :yaw 0.0 :pitch -0.2})`;
- connection B evals `(require '[goose.minecraft.world :as world])`, takes `(def snap (world/snapshot))`, applies a small stone edit with `(world/apply-edits! (:revision snap) [{:x 12 :y 6 :z 12 :block :stone}])`, then verifies new snapshot has `:stone` there and old snapshot revision now fails with `:stale-world`.
- assert both evals completed, frame loop still running during checks, and final state frame count is 30000.

Run: `GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -e "(require 'clojure.test 'goose.minecraft-test) (clojure.test/test-vars [#'goose.minecraft-test/concurrent-builder-and-flyer])"`
Expected: passes.

- [ ] **Step 2: Build the standalone optimized binary**

Run: `jolt minecraft-opt`
Expected: exits 0, writes `target/release/jl-minecraft`.

- [ ] **Step 3: Run static binary E2E with two bb clients**

Run from `/tmp/mc-world-e2e` with `GOOSE_GFX_HEADLESS=1 ../path/target/release/jl-minecraft --seed 10 --frames 60000`:
- `bb repl --connect -e "(require '[goose.minecraft.world :as world])"` works in built binary.
- `bb repl --connect -e "(require '[goose.minecraft.player :as player])"` works in built binary.
- Stream one eval applying a stone edit using a snapshot revision; verify a second snapshot sees the block.
- Stream one eval calling `player/fly!`; verify state pose y≈60.
- Check `.nrepl-port` is removed after `stop!` and binary exits 0.
- Check built binary has no `libminecraft.dylib` dependency and no `goose.minecraft.repl`/filewatch/reload namespace compiled (same `strings`/`otool` checks used for the previous binary).

- [ ] **Step 4: Run full verification gates**

Run:
```sh
GOOSE_GFX_HEADLESS=1 JOLT_AOT_CACHE=0 jolt -A:test -m goose.minecraft-test-runner
jolt opt
jolt test
```
Expected: `0 failures, 0 errors` for all three. Update `README.md` test counts and add a short World/Player module section with `world/snapshot`, `world/apply-edits!`, `player/fly!`, and `player/land!` examples.

- [ ] **Step 5: Commit**

```sh
git add test/goose/minecraft_test.clj README.md scripts/build_minecraft_opt.sh deps.edn
git commit -m "verify concurrent world generation and flight in static binary"
```
