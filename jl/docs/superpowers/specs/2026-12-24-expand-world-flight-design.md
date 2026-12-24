# Expand the world and creative flight design

**Intent:** Let a player explore and build from the air over a noticeably larger terrain. The visible game stays the primary surface; nREPL automation remains supported through the existing world and player APIs.

## Goals

- Expand the finite world to 160 x 64 x 160 blocks with 100 render chunks.
- Scale the deterministic terrain features and spawn around the new map center so there is real terrain to explore rather than empty margin.
- Give flight visible in-window controls: `F` toggles flight, WASD moves relative to yaw, Space ascends, Shift descends, mouse and arrow look stay active, and slot selection, mining, and placing still work while flying.
- Raise the flight envelope to cover the full expanded map with ceiling `y = 192.0`.
- Keep `player/fly!` and `player/land!` working and keep all world edits revision-guarded and owner-thread confined.
- Migrate existing `80 x 40 x 80` saves into the center of the expanded world instead of rejecting them.

## Non-goals

- No infinite or streaming chunks. The expanded map remains a finite grid.
- No flight momentum, drag, or glide physics.
- No new block types, recipes, or mobs.
- No static optimized binary build during implementation; that is the final gate only.

## Constraints

- World dimensions are defined once in `gs/minecraft.goose` and mirrored by the Clojure world module. Snapshot buffer size must come from native world volume rather than a hard-coded byte count.
- Terrain generation stays deterministic for a seed and keeps a walkable spawn clearing near the new center.
- `valid_player_pose` and `valid_save` share bounds for `x`, `z`, and `FLY_MAX_Y`.
- Flight includes collision with existing solid terrain for manual movement; `player/fly!` keeps its existing teleport semantics.
- The visible game must be started without `GOOSE_GFX_HEADLESS` during development and restarted so new worlds start in daylight.
- Static opt build remains the final gate.

## Approaches considered

1. Larger finite world with creative flight (chosen). Keeps the single-owner finite `World` storage and existing world/player API, scales terrain features, adds in-window flight controls, and updates saves through a centered migration.
2. Same world with momentum and collision flight. More tuning and less precise for building from the air.
3. Streaming world without boundaries. Rewrites storage, raycasting, saves, snapshots, and chunk meshing; too large for this feature.

## Design

### World and terrain

`WIDTH = 160`, `HEIGHT = 64`, `DEPTH = 160`, `VOLUME = 1638400`, `CHUNK = 16`, `CHUNKS_X = 10`, `CHUNKS_Z = 10`.

Terrain scales around center `(80, 80)`: spawn clearing stays at height 19, the lake moves to roughly `(46, 56)` with radius 36, the ridge centers around `x = 116` with half-width 30, and the walk-in tunnel starts from the clearing toward the ridge. Ground height is clamped below `HEIGHT - 8` so trees fit. Spawn search scans from the center and fallback spawn uses the center. Fog and camera far plane expand so ground remains visible from the full flight ceiling.

### Flight

`FLY_MAX_Y = 192.0`, horizontal `FLY_SPEED = 12.0`, vertical `FLY_VERTICAL_SPEED = 8.0`. A new `fly_pressed` boolean is added to `Controls` (struct remains 52 bytes). `F` or `fly_pressed` toggles `w.flying`; `land_player` remains the single landing path. While flying, look and slot selection run in both modes, WASD moves horizontally relative to yaw, Space rises, Shift descends, and terrain collision plus envelope clamping apply to manual movement. Mining and placing keep working from the air. `FrameState` shape is unchanged.

### Saves

New saves use the existing `GSM2` magic and `SaveHeader version 1` with the new volume. `restore` detects the old `80 x 40 x 80` grid by image length, validates it against legacy bounds, generates the new world from the saved seed, and copies the old grid into the centered `(40, 0, 40)` region, shifting the player by `(40, 0, 40)`. Both legacy clockless `GSM1` and old `GSM2` images migrate; bad data is still rejected without changing the live world.

### Clojure surface

`goose.minecraft.runtime` binds `mc_world_volume` and sizes snapshots from it. `goose.minecraft.world` exposes `width 160`, `height 64`, `depth 160`, `volume 1638400`. `goose.minecraft` maps `:f` and `:fly` pressed tokens to `:fly-pressed`, and `normalize-controls` includes the new default field. `player`, `control`, and `drone` keep their public roles; `drone.clj` centers its tour on the new map center.

## Review focus

- Old saves migrate without losing edits, player position, inventory, or clock; corrupted/truncated saves leave the live world unchanged.
- Flight stays inside the expanded envelope and cannot clip through solid terrain during manual movement; `player/fly!` still teleports within the envelope.
- Immediate nREPL edits and snapshots still work after the buffer-size change, and OOB validation uses the new dimensions on every axis.
- Controls struct layout remains compatible despite the added boolean field; `:f` pressed is one-shot and does not stick in `hold!`.
- Visible game remains in daylight and usable from the window after rebuild.
