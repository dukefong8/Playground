# World/Player Deep Module Design

## Intent

Let one `bb repl --connect` client generate scenic world content (buildings,
lakes, etc.) while another client flies the player, without exposing native
session memory, without bypassing Goose invariants, and without letting either
client's work stall or replay into another frame/session.

## Ownership and module seams

- Goose owns `World.blocks`, `World.revision`, lamps, dirty chunks, `Game`
  player pose, and flight override state.
- The main game thread is the only mutator of Goose state.
- `goose.minecraft.runtime` is the only module that sees the native Session
  handle, arena, pointers, or FFI bindings.
- `goose.minecraft.control` owns a per-run main-thread executor.
- `goose.minecraft.world`, `goose.minecraft.player`, and optional
  `goose.minecraft.scenic` are stateless client-facing modules.

## Goose world exports

`World` gains `revision: i64` (bumped by `edit()`, batch apply, and restore) and
`flying: bool` (not serialized). Add:

```goose
export "mc_world_snapshot" fn mc_world_snapshot(
    s: Session&, out: u8[:], out_revision: i64&) -> i64

export "mc_world_apply" fn mc_world_apply(
    s: Session&,
    expected_revision: i64,
    xyz: const i32[:],
    blocks: const u8[:]) -> i64
```

`mc_world_snapshot` validates `out.len >= VOLUME`, copies all blocks in
`(y * DEPTH + z) * WIDTH + x` order, writes the current revision, and returns
`VOLUME` or `-1`.

`mc_world_apply` returns the new revision or:

- `-1` malformed array shapes
- `-2` coordinate out of bounds
- `-3` invalid block ID
- `-4` stale revision
- `-5` bedrock floor violation (`y = 0` must remain BEDROCK)
- `-6` exact final lamp count exceeds 16
- `-7` batch newly blocks the player
- `-8` batch exceeds `MAX_EDITS_PER_APPLY = 4096`

Apply semantics: validate shape/revision/bounds/block IDs; resolve duplicate
coordinates last-write-wins; validate final net state (bedrock, exact lamp
count, newly blocked player); apply net changes atomically; mark 3x3 chunk
neighborhood dirty; refresh lamps once; bump revision once on success. No
partial mutation or revision bump on error.

## Goose player exports

```goose
export "mc_player_fly" fn mc_player_fly(
    s: Session&, x: f32, y: f32, z: f32, yaw: f32, pitch: f32) -> i64

export "mc_player_land" fn mc_player_land(s: Session&) -> i64
```

`mc_player_fly` validates finite values, horizontal bounds, `y <= 104`
(`HEIGHT + 64`), pitch in `[-1.5, 1.5]`, normalizes yaw, sets `World.flying`.
While flying, `step_game` suspends `walk()` movement/gravity/collision
integration for the externally controlled pose. `mc_player_land` clears
`World.flying`, leaves pose in place, and lets normal walk physics derive
grounded/velocity. `valid_save` and `mc_player_fly` share one
`valid_player_pose` predicate; the save altitude envelope is 104 so saves
during flight reload. `restore()` clears `flying` and keeps existing respawn
behavior when the loaded pose is blocked.

## Jolt control executor

Replace the process-global unbounded queue with a per-run executor created by
`control/run!` and closed in its `finally`.

- Queue capacity 64; synchronous `run-on-main!` on the owner thread runs inline,
  otherwise enqueues and waits.
- Owner check uses `identical?` against the loop's Thread, never thread name.
- No active loop, closed loop, or full queue throws `ex-info` with
  `:no-main-loop`, `:session-closed`, or `:queue-full`.
- Interrupted caller marks its task cancelled; drainer skips cancelled tasks.
- Loop shutdown fails all queued tasks with `:session-closed` and discards the
  queue; a new run gets a new queue so stale closures cannot replay.
- Each frame drains at most 8 tasks or 2 ms, then runs `step_game`, leaving
  remaining tasks for the next frame.
- `control/session`, `repl/session`, and `server/session` stop exposing the
  native Session record.

## Jolt world module

```clojure
(world/snapshot)                              ; -> WorldSnapshot
(world/block-at snapshot x y z)               ; pure -> keyword or nil if OOB
(world/surface-y snapshot x z)                ; pure -> highest solid y, -1 if none, nil if OOB
(world/region snapshot x0 y0 z0 sx sy sz)     ; pure view over snapshot
(world/apply-edits! revision edits)           ; -> new revision
```

`WorldSnapshot` carries `:revision`, `:blocks` byte-array, origin, dimensions.
`snapshot` runs one main-thread task calling `mc_world_snapshot`. Edits are
maps `{:x :y :z :block}` with block keywords `:air :grass :dirt :stone :sand
:wood :leaves :planks :cobble :coal :water :bedrock :lamp`. `apply-edits!`
validates shapes, bounds, block keywords, and max 4096 edits, packs one batch,
and runs one main-thread task calling `mc_world_apply` with the supplied
revision. It returns the new revision; stale revisions throw `:stale-world`.
Errors translate negative Goose codes to `ex-info` keywords `:malformed-edits`,
`:world-out-of-bounds`, `:invalid-block`, `:stale-world`, `:bedrock-floor`,
`:lamp-limit`, `:player-blocked`, `:too-many-edits`, plus executor errors.

## Jolt player module

```clojure
(player/pose)                                   ; observation from control/state
(player/fly! {:x :y :z :yaw :pitch})           ; enter/update flight override
(player/land!)                                  ; clear override
```

`fly!` runs one main-thread task calling `mc_player_fly`; `land!` calls
`mc_player_land`. Drone and eagle scripts migrate from raw pointer/FFI writes
to `player/fly!` and finish with `player/land!`.

## Scenic planners

Optional `goose.minecraft.scenic` contains pure edit planners over snapshots:
`house-edits`, `lake-edits`, `grove-edits`. They return edit vectors; callers
apply them with `world/apply-edits!` and the snapshot revision. No scenic
policy enters Goose.

## Acceptance constraints

- No public raw Session/pointer/arena access from Jolt clients.
- `revision` changes on every world mutation, including gameplay `edit()`.
- Duplicate batch edits resolve last-write-wins; errors roll back completely.
- Flight save/load round-trips at the reachable flight altitude.
- Queue cancellation/shutdown/stale replay and frame drain budget are covered
  by tests.
