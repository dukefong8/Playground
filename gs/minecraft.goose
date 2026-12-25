// A little block world, built entirely from code: terrain, caves, trees,
// pixel textures, sky, and even the tiny font. There are no asset files.
// Start empty-handed, gather wood, make a pick, mine stone and coal, then
// build a cabin and light it. This is a programming sample, not an engine:
// a finite grid, a few plain structs, and one update/draw loop.
//
//   goose samples/30_mini_minecraft.goose
//   goose samples/30_mini_minecraft.goose -- --seed 123
//   goose samples/30_mini_minecraft.goose -- --frames 120
//   goose samples/30_mini_minecraft.goose -- --test
//
// WASD walk; Space jump/swim up; Shift run; mouse or arrows look.
// F toggles creative flight; while flying WASD moves, Space rises, Shift
// descends, and look, slots, mining, and placing still work.
// Ctrl sneaks slowly and stops at ledges; jumping releases that protection.
// Hold left mouse to mine; right mouse or E places (hold to build a row).
// 1-8 or wheel selects a slot; middle click picks the aimed-at material.
// C opens crafting; hold Shift with a recipe to make all affordable batches.
// H toggles help. Menus release the mouse cursor.
// Escape pauses/resumes; F5 saves; F9 loads; F12 takes a screenshot.
// Losing focus pauses. Click or Escape resumes when you return.
// Close the window to quit. Saving is explicit, to mini_minecraft.sav in
// the working directory; starting a new game never overwrites a save.
// --frames runs a fresh, deterministic world and saves mini_minecraft.png.
// --test checks gameplay without opening a window or touching save files.
//
// Deliberate limits: 160 x 64 x 160 blocks, no mobs, hunger, damage, dropped
// items, fluid simulation, tool wear, or infinite streaming. Water stays
// where it was generated. Materials go straight into the inventory.
// Lamps are full blocks, with at most sixteen placed lights. Lighting is
// approximate, so it can leak through a wall. Tools are permanent upgrades.
// A day lasts ten minutes; night is peaceful, but lamps help you see.
//
// Collision with this grid is simpler to show directly than to maintain
// a separate physics world full of static boxes.

import std;
import vec;
import math;
import os;
import gfx;

// --- blocks and game state ----------------------------------------------------

let WIDTH = 160;
let HEIGHT = 64;
let DEPTH = 160;
let VOLUME = WIDTH * HEIGHT * DEPTH;
let OLD_WIDTH = 80;
let OLD_HEIGHT = 40;
let OLD_DEPTH = 80;
let OLD_VOLUME = OLD_WIDTH * OLD_HEIGHT * OLD_DEPTH;
let CHUNK = 16;
let CHUNKS_X = WIDTH / CHUNK;
let CHUNKS_Z = DEPTH / CHUNK;
let SEA = 12;
let SLOTS = 8;
let MAX_LAMPS = 16;
let MAX_EDITS_PER_APPLY = 4096;
let DAY_LENGTH: f32 = 600.0;

let AIR:     u8 = 0;
let GRASS:   u8 = 1;
let DIRT:    u8 = 2;
let STONE:   u8 = 3;
let SAND:    u8 = 4;
let WOOD:    u8 = 5;
let LEAVES:  u8 = 6;
let PLANKS:  u8 = 7;
let COBBLE:  u8 = 8;
let COAL:    u8 = 9;
let WATER:   u8 = 10;
let BEDROCK: u8 = 11;
let LAMP:    u8 = 12;

// Inventory slots are separate from block IDs: stone drops cobblestone,
// grass drops dirt, and coal is a crafting ingredient rather than a block.
let SLOT_BLOCK: u8[SLOTS]          = [DIRT, COBBLE, WOOD, PLANKS, LEAVES, SAND, LAMP, AIR];
let SLOT_NAME:  const u8[:][SLOTS] =
    ["DIRT", "STONE", "WOOD", "PLANKS", "LEAVES", "SAND", "LAMPS", "COAL"];

struct Cell { x: i64, y: i64, z: i64 }
struct Player {
    feet:     float3,
    velocity: f32,
    yaw:      f32,
    pitch:    f32,
    grounded: bool,
}

struct SaveHeader {
    version:  u32,
    seed:     u32,
    player:   Player,
    bag:      i32[SLOTS],
    tool:     i32,             // 0: hands, 1: wooden pick, 2: stone pick
    selected: i32,
}

struct Controls {
    look_dx:              f32,
    look_dy:              f32,
    wheel:                f32,
    pointer_x:            f32,
    pointer_y:            f32,
    slot:                 i32,
    w:                    bool,
    a:                    bool,
    s:                    bool,
    d:                    bool,
    jump:                 bool,
    run:                  bool,
    sneak:                bool,
    look_left:            bool,
    look_right:           bool,
    look_up:              bool,
    look_down:            bool,
    e_down:               bool,
    e_pressed:            bool,
    help_pressed:         bool,
    pause_pressed:        bool,
    craft_pressed:        bool,
    save_pressed:         bool,
    load_pressed:         bool,
    screenshot_pressed:   bool,
    pointer_active:       bool,
    mouse_left_down:      bool,
    mouse_left_pressed:   bool,
    mouse_right_down:     bool,
    mouse_right_pressed:  bool,
    mouse_middle_down:    bool,
    mouse_middle_pressed: bool,
    fly_pressed:          bool,
    pad 1,
}
struct Pose {
    x:   f32, y: f32, z: f32,
    yaw: f32, pitch: f32, velocity: f32,
}
struct FrameFlags { running: bool, grounded: bool, crafting: bool, paused: bool, help: bool }
struct FrameState {
    frame:    i64,
    pose:     Pose,
    selected: i32,
    tool:     i32,
    progress: f32,
    flags:    FrameFlags,
    pad 7,
}

// Compute lighting once per frame, not once per block. The meshes contain
// only static sky exposure, so a moving sun never needs to rebuild them.
fn sun_direction(w: World&) -> float3 {
    let angle: f32 = w.day_time / DAY_LENGTH * TAU;
    normalize(float3 { -cos(angle), sin(angle), 0.3 })
}
fn daylight(w: World&) -> f32 { clamp(sun_direction(w).y * 3.0 + 0.35, 0.0, 1.0) }
fn horizon(w: World&) -> float3 {
    let day = daylight(w);
    let dusk = 1.0 - abs(day * 2.0 - 1.0);
    float3 { 0.045, 0.065, 0.12 } * f3(1.0 - day) +
        float3 { 0.70, 0.82, 0.87 } * f3(day) + float3 { 0.30, 0.04, 0.0 } * f3(dusk)
}
fn advance_time(w: World&, dt: f32) { w.day_time = (w.day_time + dt) % DAY_LENGTH; }

struct ChunkMesh {
    vertices: gfx::Buffer,
    indices:  gfx::Buffer,
    count:    i64,
    water_vertices: gfx::Buffer,
    water_indices:  gfx::Buffer,
    water_count:    i64,
}

struct Renderer {
    atlas:          gfx::Texture,
    sampler:        gfx::Sampler,
    world_pipeline: gfx::Pipeline,
    water_pipeline: gfx::Pipeline,
    sky_pipeline:   gfx::Pipeline,
    hud_pipeline:   gfx::Pipeline,
    hud_buffer:     gfx::Buffer,
    debris_buffer:  gfx::Buffer,
    turtle_buffer:  gfx::Buffer,
    chunks:         ChunkMesh[CHUNKS_X * CHUNKS_Z],
}

struct Play {
    crafting:         bool,
    paused:           bool,
    help:             bool,
    drawn:            i64,
    elapsed:          f32,
    fps:              f32,
    accumulator:      f32,
    progress:         f32,
    mining_at:        Cell,
    place_delay:      f32,
    wait_for_buttons: bool,
}

// Cosmetic fragments are a fixed pool: breaking another block reuses the
// oldest slots. They never affect collisions, inventory, or saved games.
let MAX_DEBRIS = 48;
struct Debris { pos: float3, velocity: float3, life: f32, tile: i64 }

// --- swimming turtles --------------------------------------------------------

let MAX_TURTLES = 3;
let MAX_TURTLE_VERTICES = 4096;
struct Turtle {
    home_x: f32, home_z: f32,
    rx: f32, rz: f32,
    angle: f32, speed: f32, phase: f32,
    x: f32, y: f32, z: f32,
    yaw: f32, roll: f32, pitch: f32,
}

struct World {
    game:         SaveHeader,
    blocks:       u8[VOLUME],
    day_time:     f32,
    lamps:        float4[MAX_LAMPS],
    lamp_count:   i64,
    message:      u8[..100],
    message_time: f32,
    debris:       Debris[MAX_DEBRIS],
    next_debris:  i64,
    column_top:   i64[WIDTH * DEPTH],
    dirty_chunks: bool[CHUNKS_X * CHUNKS_Z],
    revision:     i64,
    flying:       bool,
    turtles:      Turtle[MAX_TURTLES],
}

struct Session {
    world:         World,
    renderer:      Renderer,
    play:          Play,
    opened:        bool,
    running:       bool,
    frame_limit:   i64,
    pause_on_blur: bool,
}

fn scatter(w: World&, c: Cell, b: u8) {
    for i in 12 {
        let h = hash(c.x + i, c.y, c.z, w.game.seed);
        let velocity = float3 { (h & 255) / 64.0 - 2.0, 1.5 + ((h >> 8) & 255) / 128.0,
                                ((h >> 16) & 255) / 64.0 - 2.0 };
        w.debris[w.next_debris] = Debris {
            position(c) + f3(0.5) + velocity * f3(0.12), velocity, 0.45 + i * 0.012, tile_for(b, 4) };
        w.next_debris = (w.next_debris + 1) % MAX_DEBRIS;
    }
}
fn animate_debris(w: World&, dt: f32) {
    for i in MAX_DEBRIS {
        if w.debris[i].life <= 0.0 { continue; }
        w.debris[i].life -= dt;
        w.debris[i].velocity.y -= 10.0 * dt;
        w.debris[i].pos += w.debris[i].velocity * f3(dt);
    }
}

fn say(w: World&, text: const u8[:]) {
    w.message.resize(0);
    w.message.append(text);
    w.message_time = 4.0;
}

fn f3(n: f32) -> float3 { float3 { n, n, n } }
fn cell(x: i64, y: i64, z: i64) -> Cell { Cell { x, y, z } }
fn floor_cell(p: float3) -> Cell {
    Cell { floor(p.x) as i64, floor(p.y) as i64, floor(p.z) as i64 }
}
fn position(c: Cell) -> float3 { float3 { c.x, c.y, c.z } }
fn inside(c: Cell) -> bool {
    c.x >= 0 && c.x < WIDTH && c.y >= 0 && c.y < HEIGHT && c.z >= 0 && c.z < DEPTH
}
fn index(c: Cell) -> i64 { (c.y * DEPTH + c.z) * WIDTH + c.x }

fn block_at(w: World&, c: Cell) -> u8 {
    if !inside(c) { return AIR; }
    w.blocks[index(c)]
}
fn solid(b: u8) -> bool { b != AIR && b != WATER }
fn put(w: World&, c: Cell, b: u8) {
    if inside(c) { w.blocks[index(c)] = b; }
}

fn turtle_water_surface(w: World&, x: f32, z: f32) -> f32 {
    let gx = floor(x) as i64;
    let gz = floor(z) as i64;
    if gx < 0 || gx >= WIDTH || gz < 0 || gz >= DEPTH { return -1.0; }
    var y = HEIGHT - 1;
    while y >= 0 {
        if block_at(w, cell(gx, y, gz)) == WATER { return y + 1.0; }
        y--;
    }
    -1.0
}

fn update_turtle(w: World&, i: i64, dt: f32) {
    let angle = w.turtles[i].angle + w.turtles[i].speed * dt;
    w.turtles[i].angle = angle;
    let rx = w.turtles[i].rx;
    let rz = w.turtles[i].rz;
    let x = w.turtles[i].home_x + rx * cos(angle);
    let z = w.turtles[i].home_z + rz * sin(angle);
    let dirx = -rx * sin(angle) * w.turtles[i].speed;
    let dirz = rz * cos(angle) * w.turtles[i].speed;
    let yaw = if abs(dirx) + abs(dirz) > 0.0001 {
        atan2(dirz, dirx)
    } else {
        w.turtles[i].yaw
    };
    let phase = w.turtles[i].phase + dt * 3.4;
    w.turtles[i].phase = phase;
    let surface = turtle_water_surface(w, x, z);
    let base_y = if surface >= 0.0 { surface } else { w.turtles[i].y };
    w.turtles[i].x = x;
    w.turtles[i].z = z;
    w.turtles[i].y = base_y + sin(phase) * 0.045;
    w.turtles[i].yaw = yaw;
    w.turtles[i].roll = sin(phase * 0.55) * 0.08;
    w.turtles[i].pitch = cos(angle * 2.0) * 0.05;
}

fn update_turtles(w: World&, dt: f32) {
    for i in MAX_TURTLES { update_turtle(w, i, dt); }
}

fn reset_turtles(w: World&) {
    w.turtles[0] = Turtle {
        home_x: 42.0, home_z: 53.0, rx: 4.0, rz: 3.0,
        angle: 0.2, speed: 0.30, phase: 0.0, y: 17.0, .. };
    w.turtles[1] = Turtle {
        home_x: 49.0, home_z: 58.0, rx: 4.5, rz: 4.0,
        angle: 2.1, speed: -0.24, phase: 1.7, y: 17.0, .. };
    w.turtles[2] = Turtle {
        home_x: 45.0, home_z: 62.0, rx: 3.5, rz: 3.0,
        angle: 4.1, speed: 0.26, phase: 3.1, y: 17.0, .. };
    update_turtles(w, 0.0);
}
fn dirty_all(w: World&) {
    for i in w.dirty_chunks.len { w.dirty_chunks[i] = true; }
}
fn dirty_at(w: World&, x: i64, z: i64) {
    if x >= 0 && x < WIDTH && z >= 0 && z < DEPTH {
        w.dirty_chunks[(z / CHUNK) * CHUNKS_X + x / CHUNK] = true;
    }
}
fn find_lamps(w: World&) {
    w.lamps = [float4_0; MAX_LAMPS];
    w.lamp_count = 0;
    for y in HEIGHT {
        for z in DEPTH {
            for x in WIDTH {
                if block_at(w, cell(x, y, z)) == LAMP && w.lamp_count < MAX_LAMPS {
                    w.lamps[w.lamp_count] = float4 { x + 0.5, y + 0.5, z + 0.5, 1.0 };
                    w.lamp_count++;
                }
            }
        }
    }
}
fn edit(w: World&, c: Cell, b: u8) {
    let old = block_at(w, c);
    put(w, c, b);
    // Corner shading samples diagonal neighbours too. Rebuild all chunks
    // touched by a one-cell border; most edits still touch only one chunk.
    for dz in -1..2 {
        for dx in -1..2 { dirty_at(w, c.x + dx, c.z + dz); }
    }
    if old == LAMP || b == LAMP { find_lamps(w); }
    if old != b { w.revision += 1; }
}

// --- deterministic terrain ---------------------------------------------------

// Unsigned arithmetic wraps. A coordinate hash needs no mutable random
// state, so adding a tree does not change the hills or texture patterns.
fn hash(x: i64, y: i64, z: i64, seed: u32) -> u32 {
    var h = (x as! u32) * 374761393 + (y as! u32) * 668265263;
    h += (z as! u32) * 2246822519 + seed * 3266489917;
    h = (h ^ (h >> 13)) * 1274126177;
    h ^ (h >> 16)
}
fn noise_value(w: World&, x: i64, z: i64) -> f32 {
    (hash(x, 0, z, w.game.seed) & 65535) / 65535.0
}
fn noise(w: World&, x: f32, z: f32) -> f32 {
    let ix = floor(x) as i64;
    let iz = floor(z) as i64;
    let fx = x - ix;
    let fz = z - iz;
    let u = fx * fx * (3.0 - 2.0 * fx);
    let v = fz * fz * (3.0 - 2.0 * fz);
    let a = noise_value(w, ix, iz) * (1.0 - u) + noise_value(w, ix + 1, iz) * u;
    let b = noise_value(w, ix, iz + 1) * (1.0 - u) + noise_value(w, ix + 1, iz + 1) * u;
    a * (1.0 - v) + b * v
}
fn ground_height(w: World&, x: i64, z: i64) -> i64 {
    let broad = noise(w, x / 48.0, z / 48.0);
    let detail = noise(w, x / 16.0, z / 16.0);
    // A basin guarantees a lake; a broad ridge gives the cave a hillside.
    let lake = max(0.0, 1.0 - sqrt((x - 46.0) * (x - 46.0) +
                                  (z - 56.0) * (z - 56.0)) / 36.0);
    let ridge = max(0.0, 1.0 - abs(x - 116.0) / 30.0);
    let terrain = 13.0 + broad * 7.0 + detail * 3.0 - lake * 11.0 + ridge * 7.0;
    let distance = sqrt((x - 80.0) * (x - 80.0) + (z - 80.0) * (z - 80.0));
    let clearing = clamp((distance - 16.0) / 10.0, 0.0, 1.0);
    let height = floor(19.0 * (1.0 - clearing) + terrain * clearing) as i64;
    min(height, HEIGHT - 8)
}
fn highest(w: World&, x: i64, z: i64) -> i64 {
    var y = HEIGHT - 1;
    while y > 0 && !solid(block_at(w, cell(x, y, z))) { y--; }
    y
}
fn tree(w: World&, x: i64, z: i64) {
    let base = ground_height(w, x, z) + 1;
    if block_at(w, cell(x, base - 1, z)) != GRASS { return; }
    let height = 4 + (hash(x, 1, z, w.game.seed) % 2) as i64;
    for y in base + 3..base + height + 2 {
        let radius = if y == base + height + 1 { 1 } else { 2 };
        for dz in -radius..radius + 1 {
            for dx in -radius..radius + 1 {
                if abs(dx) == 2 && abs(dz) == 2 { continue; }
                let c = cell(x + dx, y, z + dz);
                if block_at(w, c) == AIR { put(w, c, LEAVES); }
            }
        }
    }
    for y in base..base + height { put(w, cell(x, y, z), WOOD); }
}
fn respawn(w: World&) {
    // Search dry ground from the centre, without placing the player in a
    // trunk, a leaf canopy, a saved building, or the lake.
    for radius in 0..WIDTH / 2 {
        for z in max(1, 80 - radius)..min(DEPTH - 1, 81 + radius) {
            for x in max(1, 80 - radius)..min(WIDTH - 1, 81 + radius) {
                let y = highest(w, x, z);
                let b = block_at(w, cell(x, y, z));
                if (b == GRASS || b == SAND || b == STONE) && y >= SEA && y < HEIGHT - 3 {
                    w.game.player = Player {
                        feet: float3 { x + 0.5, y + 1.001, z + 0.5 },
                        velocity: 0.0, yaw: -0.4, pitch: -0.12, grounded: false };
                    return;
                }
            }
        }
    }
    w.game.player = Player { feet: float3 { 80.5, (HEIGHT as f32) + 1.0, 80.5 }, .. };
}
fn generate(w: World&, seed: u32) {
    w.game = SaveHeader { version: 1, seed: seed, .. };
    w.day_time = 90.0;
    w.revision = 0;
    w.flying = false;
    w.debris = [Debris { .. }; MAX_DEBRIS];
    w.message_time = 0.0;
    for i in VOLUME { w.blocks[i] = AIR; }
    for z in DEPTH {
        for x in WIDTH {
            let top = ground_height(w, x, z);
            for y in 0..max(top + 1, SEA + 1) {
                var b = STONE;
                if y == 0 { b = BEDROCK; }
                else if y > top { b = WATER; }
                else if y == top { b = if top <= SEA + 1 { SAND } else { GRASS }; }
                else if y >= top - 3 { b = if top <= SEA + 1 { SAND } else { DIRT }; }
                else {
                    // Coarse vein clusters with little ragged edges.
                    let vein = hash(x / 3, y / 3, z / 3, seed) % 13 == 0;
                    if vein && hash(x, y, z, seed) % 4 != 0 { b = COAL; }
                    let cave = sin(x * 0.24) + cos(z * 0.21) + sin(y * 0.55 + x * 0.11);
                    if y > 2 && y < top - 4 && cave > 2.25 { b = AIR; }
                }
                put(w, cell(x, y, z), b);
            }
        }
    }
    // A walk-in tunnel starts at the clearing and slopes into the ridge.
    // Carving overlapping little spheres is easy to read and modify.
    let entrance = ground_height(w, 92, 80);
    for step in 44 {
        let cx: f32 = 90.0 + step * 0.65;
        let cy: f32 = entrance + 1.3 - step * 0.22;
        let cz: f32 = 80.0 - step * 0.38;
        for y in 2..HEIGHT - 1 {
            for z in 56..88 {
                for x in 86..126 {
                    let d = float3 { x + 0.5 - cx, y + 0.5 - cy, z + 0.5 - cz };
                    if length_sq(d) < 3.2 { put(w, cell(x, y, z), AIR); }
                }
            }
        }
    }
    for z in 4..DEPTH - 4 {
        for x in 4..WIDTH - 4 {
            let clearing = abs(x - 80) < 22 && abs(z - 80) < 22;
            if !clearing && x % 4 == 0 && z % 4 == 0 && hash(x, 5, z, seed) % 3 == 0 {
                tree(w, x, z);
            }
        }
    }
    tree(w, 76, 68);
    respawn(w);
    find_lamps(w);
    reset_turtles(w);
    dirty_all(w);
}

// --- walking, swimming, and a grid ray ---------------------------------------

let RADIUS:      f32 = 0.29;
let BODY_HEIGHT: f32 = 1.8;
let EYE_HEIGHT:  f32 = 1.62;
let STEP:        f32 = 1.0 / 120.0;
let FLY_MAX_Y:   f32 = 192.0;
let OLD_FLY_MAX_Y: f32 = 104.0;
let FLY_SPEED:   f32 = 12.0;
let FLY_VERTICAL_SPEED: f32 = 8.0;

fn eye(w: World&) -> float3 { w.game.player.feet + float3 { 0.0, EYE_HEIGHT, 0.0 } }
fn forward(w: World&) -> float3 {
    let p = w.game.player;
    float3 { sin(p.yaw) * cos(p.pitch), sin(p.pitch), -cos(p.yaw) * cos(p.pitch) }
}
fn overlaps(feet: float3, c: Cell) -> bool {
    feet.x + RADIUS > c.x && feet.x - RADIUS < c.x + 1 &&
    feet.y + BODY_HEIGHT > c.y && feet.y < c.y + 1 &&
    feet.z + RADIUS > c.z && feet.z - RADIUS < c.z + 1
}
fn blocked(w: World&, feet: float3) -> bool {
    // The finite map's edges are walls, while its sky is open.
    if feet.x < RADIUS || feet.z < RADIUS || feet.x > WIDTH - RADIUS ||
       feet.z > DEPTH - RADIUS || feet.y < 1.0 { return true; }
    let lo = floor_cell(feet - float3 { RADIUS, 0.0, RADIUS });
    let hi = floor_cell(feet + float3 { RADIUS, BODY_HEIGHT - 0.001, RADIUS });
    for y in lo.y..hi.y + 1 {
        for z in lo.z..hi.z + 1 {
            for x in lo.x..hi.x + 1 {
                if solid(block_at(w, cell(x, y, z))) { return true; }
            }
        }
    }
    false
}
fn wet(w: World&, feet: float3) -> bool {
    block_at(w, floor_cell(feet + float3 { 0.0, 0.05, 0.0 })) == WATER
}
fn supported(w: World&, feet: float3) -> bool {
    // Leave a little overlap with the floor when sneaking onto a ledge.
    // Water does not count as support, and only the layer below the feet
    // matters: a nearby wall must not let us walk off a roof.
    let margin: f32 = RADIUS - 0.02;
    let lo = floor_cell(feet - float3 { margin, 0.05, margin });
    let hi = floor_cell(feet + float3 { margin, -0.05, margin });
    for z in lo.z..hi.z + 1 {
        for x in lo.x..hi.x + 1 {
            if solid(block_at(w, cell(x, lo.y, z))) { return true; }
        }
    }
    false
}
fn set_flying_pose(w: World&, x: f32, y: f32, z: f32, yaw: f32, pitch: f32) -> i64 {
    if !(finite_f32(x) && finite_f32(y) && finite_f32(z) &&
         finite_f32(yaw) && finite_f32(pitch)) {
        return -1;
    }
    let normalized_yaw = (yaw + PI) % TAU - PI;
    let p = Player {
        feet: float3 { x, y, z },
        velocity: 0.0, yaw: normalized_yaw, pitch: pitch, grounded: false };
    if !valid_player_pose(p) { return -2; }
    w.game.player = p;
    w.flying = true;
    0
}

fn land_player(w: World&) -> i64 {
    w.flying = false;
    w.game.player.velocity = 0.0;
    w.game.player.grounded = supported(w, w.game.player.feet);
    0
}

fn toggle_flying(w: World&) {
    if w.flying {
        land_player(w);
        say(w, "FLIGHT OFF");
    } else {
        w.flying = true;
        w.game.player.velocity = 0.0;
        w.game.player.grounded = false;
        say(w, "FLIGHT ON - SPACE UP / SHIFT DOWN / F LAND");
    }
}

fn snapshot_blocks(w: World&, out: u8[:], out_revision: i64&) -> i64 {
    if out.len < VOLUME { return -1; }
    for i in VOLUME { out[i] = w.blocks[i]; }
    out_revision = w.revision;
    VOLUME
}

fn apply_world_edits(w: World&, expected_revision: i64,
                     xyz: const i32[:], blocks: const u8[:]) -> i64 {
    if xyz.len % 3 != 0 { return -1; }
    let count = xyz.len / 3;
    if blocks.len != count { return -1; }
    if count > MAX_EDITS_PER_APPLY { return -8; }
    if expected_revision != w.revision { return -4; }
    var cells: Cell[>..] = [];
    var new_blocks: u8[>..] = [];
    for i in count {
        let x = xyz[i * 3] as i64;
        let y = xyz[i * 3 + 1] as i64;
        let z = xyz[i * 3 + 2] as i64;
        if x < 0 || x >= WIDTH || y < 0 || y >= HEIGHT ||
           z < 0 || z >= DEPTH { return -2; }
        let b = blocks[i];
        if b > LAMP { return -3; }
        let c = cell(x, y, z);
        var found: i64 = -1;
        for j in cells.len {
            if found < 0 && cells[j].x == x && cells[j].y == y && cells[j].z == z {
                found = j;
            }
        }
        if found >= 0 { new_blocks[found] = b; }
        else { cells.push(c); new_blocks.push(b); }
    }
    var olds: u8[>..] = [];
    var changed: bool[>..] = [];
    var lamps: i64 = 0;
    for b in w.blocks { if b == LAMP { lamps++; } }
    var lamps_changed = false;
    for j in cells.len {
        let old = block_at(w, cells[j]);
        let b = new_blocks[j];
        olds.push(old);
        changed.push(old != b);
        if cells[j].y == 0 && b != BEDROCK { return -5; }
        if old == LAMP { lamps--; }
        if b == LAMP { lamps++; }
        if old == LAMP || b == LAMP { lamps_changed = true; }
    }
    if lamps > MAX_LAMPS { return -6; }
    let was_blocked = blocked(w, w.game.player.feet);
    for j in cells.len { put(w, cells[j], new_blocks[j]); }
    if !was_blocked && blocked(w, w.game.player.feet) {
        for j in cells.len { put(w, cells[j], olds[j]); }
        return -7;
    }
    for j in cells.len {
        if changed[j] {
            let c = cells[j];
            for dz in -1..2 {
                for dx in -1..2 { dirty_at(w, c.x + dx, c.z + dz); }
            }
        }
    }
    if lamps_changed { find_lamps(w); }
    w.revision += 1;
    w.revision
}

fn move_axis(w: World&, delta: float3, keep_support: bool = false) -> bool {
    let start = w.game.player.feet;
    if !blocked(w, start + delta) && (!keep_support || supported(w, start + delta)) {
        w.game.player.feet += delta;
        return false;
    }
    // Find the contact point. The fixed timestep bounds each move to less
    // than a block, and bisection leaves the player just outside the wall.
    var lo: f32 = 0.0;
    var hi: f32 = 1.0;
    for i in 10 {
        let mid = (lo + hi) * 0.5;
        let candidate = start + delta * f3(mid);
        if blocked(w, candidate) || (keep_support && !supported(w, candidate)) { hi = mid; }
        else { lo = mid; }
    }
    w.game.player.feet += delta * f3(lo);
    true
}
fn fly_step(w: World&, direction: float2, ascend: bool, descend: bool) {
    let right = float3 { cos(w.game.player.yaw), 0.0, sin(w.game.player.yaw) };
    let ahead = float3 { sin(w.game.player.yaw), 0.0, -cos(w.game.player.yaw) };
    var input = direction;
    if length_sq(input) > 1.0 { input = normalize(input); }
    let horizontal = (right * f3(input.x) + ahead * f3(input.y)) * f3(FLY_SPEED * STEP);
    var vertical: f32 = 0.0;
    if ascend { vertical += FLY_VERTICAL_SPEED * STEP; }
    if descend { vertical -= FLY_VERTICAL_SPEED * STEP; }
    let delta = float3 { horizontal.x, vertical, horizontal.z };
    if blocked(w, w.game.player.feet) {
        w.game.player.feet += delta;
    } else {
        move_axis(w, float3 { delta.x, 0.0, 0.0 });
        move_axis(w, float3 { 0.0, 0.0, delta.z });
        move_axis(w, float3 { 0.0, delta.y, 0.0 });
    }
    w.game.player.feet.x = clamp(w.game.player.feet.x, RADIUS, WIDTH - RADIUS);
    w.game.player.feet.y = clamp(w.game.player.feet.y, 1.0, FLY_MAX_Y);
    w.game.player.feet.z = clamp(w.game.player.feet.z, RADIUS, DEPTH - RADIUS);
    w.game.player.velocity = 0.0;
    w.game.player.grounded = false;
}
fn walk(w: World&, direction: float2, jump: bool, run: bool, sneak: bool = false) {
    let swimming = wet(w, w.game.player.feet);
    let speed: f32 = if swimming { 2.6 } else if sneak { 1.5 } else if run { 6.0 } else { 4.2 };
    let right = float3 { cos(w.game.player.yaw), 0.0, sin(w.game.player.yaw) };
    let ahead = float3 { sin(w.game.player.yaw), 0.0, -cos(w.game.player.yaw) };
    var input = direction;
    if length_sq(input) > 1.0 { input = normalize(input); }
    let delta = (right * f3(input.x) + ahead * f3(input.y)) * f3(speed * STEP);
    let keep_support = sneak && w.game.player.grounded && !jump && !swimming;
    move_axis(w, float3 { delta.x, 0.0, 0.0 }, keep_support);
    move_axis(w, float3 { 0.0, 0.0, delta.z }, keep_support);
    if swimming {
        w.game.player.velocity = max(w.game.player.velocity - 4.0 * STEP, -2.0);
        if jump {
            w.game.player.velocity = 4.0;
            // A kick near the surface clears a one-block shore. Testing
            // the feet for water keeps this active until we actually exit.
            if block_at(w, floor_cell(w.game.player.feet + float3 { 0.0, 1.0, 0.0 })) != WATER {
                w.game.player.velocity = 8.0;
            }
        }
    } else {
        if jump && w.game.player.grounded { w.game.player.velocity = 8.0; }
        w.game.player.velocity = max(w.game.player.velocity - 23.0 * STEP, -30.0);
    }
    let hit = move_axis(w, float3 { 0.0, w.game.player.velocity * STEP, 0.0 });
    w.game.player.grounded = hit && w.game.player.velocity < 0.0;
    if hit { w.game.player.velocity = 0.0; }
}

struct Hit { found: bool, at: Cell, before: Cell, distance: f32 }
fn ray(w: World&, origin: float3, direction: float3, reach: f32) -> Hit {
    // DDA: cross exactly one grid plane each step. This neither skips thin
    // targets nor guesses the placement face from a small sampling step.
    var at = floor_cell(origin);
    var before = at;
    let step = Cell { if direction.x >= 0.0 { 1 } else { -1 },
                      if direction.y >= 0.0 { 1 } else { -1 },
                      if direction.z >= 0.0 { 1 } else { -1 } };
    let delta = float3 {
        if abs(direction.x) < 0.00001 { 1.0e8 } else { abs(1.0 / direction.x) },
        if abs(direction.y) < 0.00001 { 1.0e8 } else { abs(1.0 / direction.y) },
        if abs(direction.z) < 0.00001 { 1.0e8 } else { abs(1.0 / direction.z) } };
    var next = float3 {
        (if step.x > 0 { at.x + 1.0 - origin.x } else { origin.x - at.x }) * delta.x,
        (if step.y > 0 { at.y + 1.0 - origin.y } else { origin.y - at.y }) * delta.y,
        (if step.z > 0 { at.z + 1.0 - origin.z } else { origin.z - at.z }) * delta.z };
    var travelled: f32 = 0.0;
    while travelled <= reach {
        if solid(block_at(w, at)) { return Hit { true, at, before, travelled }; }
        before = at;
        if next.x <= next.y && next.x <= next.z {
            travelled = next.x;
            next.x += delta.x;
            at.x += step.x;
        } else if next.y <= next.z {
            travelled = next.y;
            next.y += delta.y;
            at.y += step.y;
        } else {
            travelled = next.z;
            next.z += delta.z;
            at.z += step.z;
        }
    }
    Hit { found: false, .. }
}

// --- mining, building, and four recipes --------------------------------------

fn drop_slot(b: u8) -> i64 {
    if b == GRASS || b == DIRT { return 0; }
    if b == STONE || b == COBBLE { return 1; }
    if b == COAL { return 7; }
    for i in SLOTS { if SLOT_BLOCK[i] == b { return i; } }
    -1
}
fn pick_material(w: World&, hit: Hit) {
    if !hit.found { return; }
    let slot = drop_slot(block_at(w, hit.at));
    if slot >= 0 && SLOT_BLOCK[slot] != AIR {
        w.game.selected = slot as i32;
        if w.game.bag[slot] == 0 { say(w, "MINE SOME OF THIS MATERIAL FIRST"); }
    }
}
fn mining_seconds(w: World&, b: u8) -> f32 {
    if b == BEDROCK { return 0.0; }
    if b == STONE || b == COBBLE || b == COAL {
        if w.game.tool == 0 { return 0.0; }
        return if w.game.tool == 1 { 1.15 } else { 0.45 };
    }
    if b == WOOD { return 1.0; }
    if b == PLANKS { return 0.65; }
    if b == LEAVES || b == LAMP { return 0.18; }
    0.35
}
fn mine(w: World&, c: Cell) -> bool {
    let b = block_at(w, c);
    let slot = drop_slot(b);
    if slot < 0 || mining_seconds(w, b) <= 0.0 { return false; }
    if w.game.bag[slot] >= 999 { say(w, "THAT STACK IS FULL (999)"); return false; }
    w.game.bag[slot]++;
    edit(w, c, AIR);
    scatter(w, c, b);
    true
}
fn place(w: World&, hit: Hit) -> bool {
    if !hit.found || hit.at == hit.before || !inside(hit.before) { return false; }
    let slot = w.game.selected;
    let b = SLOT_BLOCK[slot];
    if b == AIR { say(w, "COAL IS FOR CRAFTING LAMPS"); return false; }
    if w.game.bag[slot] == 0 { say(w, "MINE OR CRAFT SOME FIRST"); return false; }
    if solid(block_at(w, hit.before)) || overlaps(w.game.player.feet, hit.before) { return false; }
    if b == LAMP && w.lamp_count == MAX_LAMPS {
        say(w, "SIXTEEN LIGHTS MAX - PICK ONE UP FIRST");
        return false;
    }
    edit(w, hit.before, b);
    w.game.bag[slot]--;
    true
}
fn can_craft(w: World&, recipe: i64) -> bool {
    if recipe == 0 { return w.game.bag[2] >= 1 && w.game.bag[3] <= 995; }
    if recipe == 1 { return w.game.tool == 0 && w.game.bag[3] >= 5; }
    if recipe == 2 { return w.game.tool == 1 && w.game.bag[1] >= 3 && w.game.bag[3] >= 2; }
    if recipe == 3 { return w.game.bag[7] >= 1 && w.game.bag[3] >= 1 && w.game.bag[6] <= 995; }
    false
}
fn craft(w: World&, recipe: i64) -> bool {
    if !can_craft(w, recipe) {
        say(w, "NOT ENOUGH MATERIALS, OR UPGRADE ALREADY OWNED");
        return false;
    }
    if recipe == 0 {
        w.game.bag[2]--;
        w.game.bag[3] += 4;
        say(w, "MADE FOUR PLANKS");
        return true;
    }
    if recipe == 1 {
        w.game.bag[3] -= 5;
        w.game.tool = 1;
        say(w, "WOODEN PICK - NOW YOU CAN MINE STONE");
        return true;
    }
    if recipe == 2 {
        w.game.bag[1] -= 3;
        w.game.bag[3] -= 2;
        w.game.tool = 2;
        say(w, "STONE PICK - FASTER MINING");
        return true;
    }
    if recipe == 3 {
        w.game.bag[7]--;
        w.game.bag[3]--;
        w.game.bag[6] += 4;
        say(w, "MADE FOUR LAMPS - SELECT SLOT 7 TO PLACE");
        return true;
    }
    false
}
fn craft_batches(w: World&, recipe: i64, all: bool) -> i64 {
    if !craft(w, recipe) { return 0; }
    var batches = 1;
    // can_craft checks both ingredients and stack capacity. Tools become
    // unavailable once owned, so even "craft all" makes only one upgrade.
    while all && can_craft(w, recipe) {
        craft(w, recipe);
        batches++;
    }
    if batches > 1 {
        say(w, str("MADE ", batches * 4, if recipe == 0 { " PLANKS" } else { " LAMPS" }));
    }
    batches
}

// --- explicit saves ----------------------------------------------------------

fn finite_f32(x: f32) -> bool { x == x && abs(x) < 1000000000.0 }

fn valid_player_bounds(p: Player, width: i64, depth: i64, max_y: f32) -> bool {
    if !(finite_f32(p.feet.x) && finite_f32(p.feet.y) && finite_f32(p.feet.z) &&
         finite_f32(p.yaw) && finite_f32(p.pitch) && finite_f32(p.velocity)) {
        return false;
    }
    p.feet.x >= RADIUS && p.feet.x <= width - RADIUS &&
    p.feet.z >= RADIUS && p.feet.z <= depth - RADIUS &&
    p.feet.y >= 1.0 && p.feet.y <= max_y &&
    p.yaw >= -100.0 && p.yaw <= 100.0 && abs(p.pitch) <= 1.5 &&
    abs(p.velocity) <= 30.0
}

fn valid_player_pose(p: Player) -> bool {
    valid_player_bounds(p, WIDTH, DEPTH, FLY_MAX_Y)
}

fn valid_save_bounds(g: const SaveHeader&, cells: const u8[:],
                     width: i64, height: i64, depth: i64, max_y: f32) -> bool {
    if cells.len != width * height * depth { return false; }
    if g.version != 1 || g.tool < 0 || g.tool > 2 || g.selected < 0 || g.selected >= SLOTS {
        return false;
    }
    for n in g.bag { if n < 0 || n > 999 { return false; } }
    var lights = 0;
    for b in cells {
        if b > LAMP { return false; }
        if b == LAMP { lights++; }
    }
    if lights > MAX_LAMPS { return false; }
    if !valid_player_bounds(g.player, width, depth, max_y) { return false; }
    for z in depth {
        for x in width { if cells[z * width + x] != BEDROCK { return false; } }
    }
    true
}

fn valid_save(g: const SaveHeader&, cells: const u8[:]) -> bool {
    valid_save_bounds(g, cells, WIDTH, HEIGHT, DEPTH, FLY_MAX_Y)
}

fn valid_legacy_save(g: const SaveHeader&, cells: const u8[:]) -> bool {
    valid_save_bounds(g, cells, OLD_WIDTH, OLD_HEIGHT, OLD_DEPTH, OLD_FLY_MAX_Y)
}
fn save_image(w: World&) -> u8[>..] {
    var image: u8[>..] = [];
    image.append("GSM2");
    to_bytes([w.game], image);
    image.append(w.blocks);
    to_bytes([w.day_time], image);
    image
}
fn restore(w: World&, image: const u8[:]) -> bool {
    // The header uses Goose's framed serialization; the grid is just bytes
    // of block IDs. Validate both before changing anything in the game.
    let header_size = to_bytes([SaveHeader { .. }]).len;
    let clock_size = to_bytes([w.day_time]).len;
    if image.len < 4 { return false; }
    let current_grid_end = 4 + header_size + VOLUME;
    let old_grid_end = 4 + header_size + OLD_VOLUME;
    let legacy = image[..4] == "GSM1";
    var old_layout = false;
    if legacy {
        if image.len != old_grid_end { return false; }
        old_layout = true;
    } else if image[..4] != "GSM2" {
        return false;
    } else if image.len == current_grid_end + clock_size {
        old_layout = false;
    } else if image.len == old_grid_end + clock_size {
        old_layout = true;
    } else {
        return false;
    }
    let grid_end = if old_layout { old_grid_end } else { current_grid_end };
    var header, ok = from_bytes<SaveHeader[>..]>(image[4..4 + header_size]);
    if !ok || header.len != 1 { return false; }
    let saved_blocks = image[4 + header_size..grid_end];
    if old_layout {
        if !valid_legacy_save(header[0], saved_blocks) { return false; }
    } else if !valid_save(header[0], saved_blocks) {
        return false;
    }
    // The first version had no clock. Old worlds resume in the morning.
    var saved_time: f32 = 90.0;
    if !legacy {
        let clock, clock_ok = from_bytes<f32[>..]>(image[grid_end..]);
        if !clock_ok || clock.len != 1 || !(clock[0] >= 0.0 && clock[0] < DAY_LENGTH) { return false; }
        saved_time = clock[0];
    }
    let old_revision = w.revision;
    if old_layout {
        // Migrate an 80 x 40 x 80 save into the centre of the expanded map.
        generate(w, header[0].seed);
        for y in OLD_HEIGHT {
            for z in OLD_DEPTH {
                for x in OLD_WIDTH {
                    let src = (y * OLD_DEPTH + z) * OLD_WIDTH + x;
                    let dst = cell(x + 40, y, z + 40);
                    w.blocks[index(dst)] = saved_blocks[src];
                }
            }
        }
        w.game = header[0];
        w.game.player.feet.x += 40.0;
        w.game.player.feet.z += 40.0;
        w.revision = old_revision;
    } else {
        w.game = header[0];
        for i in VOLUME { w.blocks[i] = saved_blocks[i]; }
    }
    w.day_time = saved_time;
    w.flying = false;
    w.debris = [Debris { .. }; MAX_DEBRIS];
    if blocked(w, w.game.player.feet) { respawn(w); }
    find_lamps(w);
    reset_turtles(w);
    dirty_all(w);
    w.revision += 1;
    true
}
fn save_game(w: World&) {
    let image = save_image(w);
    if write_file_atomic("mini_minecraft.sav", image) { say(w, "SAVED MINI_MINECRAFT.SAV"); }
    else { say(w, "SAVE FAILED - CHECK THE WORKING DIRECTORY"); }
}
fn load_game(w: World&) {
    var image: u8[>..] = [];
    if !read_file("mini_minecraft.sav", image) { say(w, "NO READABLE MINI_MINECRAFT.SAV"); return; }
    if !restore(w, image) { say(w, "SAVE FILE IS DAMAGED OR INCOMPATIBLE"); return; }
    say(w, "WORLD LOADED");
}

// --- a 256 x 16 texture atlas, painted one pixel at a time --------------------

let TILE_SIZE = 16;
let TILES = 16;
let WHITE_TILE = 14;
let TILE_COLOR: int3[TILES] = [
    int3 { 101, 153, 58 }, int3 { 126, 89, 55 }, int3 { 126, 89, 55 },
    int3 { 129, 132, 130 }, int3 { 220, 204, 150 }, int3 { 106, 76, 43 },
    int3 { 173, 137, 81 }, int3 { 65, 120, 48 }, int3 { 177, 135, 79 },
    int3 { 126, 131, 133 }, int3 { 121, 126, 128 }, int3 { 52, 126, 176 },
    int3 { 61, 64, 74 }, int3 { 244, 198, 94 }, int3 { 255, 255, 255 },
    int3 { 255, 255, 255 }];

fn tile_for(b: u8, face: i64) -> i64 {
    if b == GRASS { return if face == 2 { 0 } else if face == 3 { 2 } else { 1 }; }
    if b == WOOD { return if face == 2 || face == 3 { 6 } else { 5 }; }
    if b == DIRT { return 2; }
    if b == STONE { return 3; }
    if b == SAND { return 4; }
    if b == LEAVES { return 7; }
    if b == PLANKS { return 8; }
    if b == COBBLE { return 9; }
    if b == COAL { return 10; }
    if b == WATER { return 11; }
    if b == BEDROCK { return 12; }
    if b == LAMP { return 13; }
    WHITE_TILE
}
fn pixel(tile: i64, x: i64, y: i64) -> u8[4] {
    var color = TILE_COLOR[tile];
    var grain = (hash(x, tile, y, 71) % 27) as i64 - 13;
    if tile == 1 && y < 3 + (hash(x / 2, 0, 0, 8) % 3) as i64 {
        color = TILE_COLOR[0];
    }
    if tile == 3 { grain += if (x + y * 3) % 11 == 0 { -20 } else { 0 }; }
    if tile == 5 { grain += if (x + (y / 5)) % 4 == 0 { -30 } else { 9 }; }
    if tile == 6 {
        let ring = max(abs(x - 7), abs(y - 7));
        grain += if ring % 3 == 0 { -30 } else { 12 };
    }
    if tile == 7 {
        grain += if hash(x / 2, 0, y / 2, 17) % 3 == 0 { -28 } else { 10 };
    }
    if tile == 8 {
        if y % 4 == 0 || (x + (y / 4) * 7) % 16 == 0 { grain = -42; }
        else { grain += if y % 4 == 1 { 12 } else { 0 }; }
    }
    if tile == 9 {
        let row = y / 5;
        if y % 5 == 0 || (x + row * 3) % 7 == 0 { grain = -45; }
        else if y % 5 == 1 { grain = 18; }
    }
    if tile == 10 && hash(x / 2, 0, y / 2, 9) % 5 == 0 { color = int3 { 32, 34, 39 }; }
    if tile == 11 { grain = if (x + y * 3) % 13 < 2 { 20 } else { 0 }; }
    if tile == 12 { grain *= 2; }
    if tile == 13 {
        if x < 2 || x > 13 || y < 2 || y > 13 { color = int3 { 94, 66, 39 }; }
        else { grain = if x == 7 || y == 7 { 25 } else { 0 }; }
    }
    if tile >= WHITE_TILE { grain = 0; }
    [clamp(color.x + grain, 0, 255) as u8, clamp(color.y + grain, 0, 255) as u8,
     clamp(color.z + grain, 0, 255) as u8, 255]
}
fn make_atlas() -> gfx::Texture {
    var pixels: u8[>..] = [];
    for y in TILE_SIZE {
        for tile in TILES {
            for x in TILE_SIZE { pixels.append(pixel(tile, x, y)); }
        }
    }
    let texture = gfx::texture2d(TILE_SIZE * TILES, TILE_SIZE);
    if texture.id == 0 || !gfx::update_texture(texture, pixels) {
        abort(str("texture: ", gfx::error()));
    }
    texture
}
fn atlas_uv(tile: i64, x: f32, y: f32) -> float2 {
    // Sample inside the tile, so the nearest sampler never grabs a pixel
    // from its neighbour, even right at the edge of a face.
    float2 { (tile * TILE_SIZE + 0.5 + x * 15.0) / (TILE_SIZE * TILES),
             (0.5 + y * 15.0) / TILE_SIZE }
}

// --- exposed faces, split into 16 x 40 x 16 chunks ----------------------------

struct Vertex {
    pos:      float3,
    normal:   float3,
    uv:       float2,
    shade:    f32,
    material: f32,
}
let NORMAL: Cell[6] = [Cell { 1, 0, 0 }, Cell { -1, 0, 0 },
                        Cell { 0, 1, 0 }, Cell { 0, -1, 0 },
                        Cell { 0, 0, 1 }, Cell { 0, 0, -1 }];
let ACROSS: Cell[6] = [Cell { 0, 0, -1 }, Cell { 0, 0, 1 },
                        Cell { 1, 0, 0 }, Cell { 1, 0, 0 },
                        Cell { 1, 0, 0 }, Cell { -1, 0, 0 }];
let UP: Cell[6] = [Cell { 0, 1, 0 }, Cell { 0, 1, 0 },
                    Cell { 0, 0, -1 }, Cell { 0, 0, 1 },
                    Cell { 0, 1, 0 }, Cell { 0, 1, 0 }];
let CORNERS: float2[4] = [float2 { -1.0, -1.0 }, float2 { 1.0, -1.0 },
                          float2 { 1.0, 1.0 }, float2 { -1.0, 1.0 }];

fn offset(c: Cell, dir: Cell, amount: i64) -> Cell {
    Cell { c.x + dir.x * amount, c.y + dir.y * amount, c.z + dir.z * amount }
}
fn sky_light(w: World&, c: Cell) -> f32 {
    if c.x < 0 || c.x >= WIDTH || c.z < 0 || c.z >= DEPTH { return 1.0; }
    if c.y > w.column_top[c.z * WIDTH + c.x] { return 1.0; }
    0.32
}
fn face_visible(b: u8, neighbour: u8) -> bool {
    if b == WATER { return neighbour == AIR; }
    neighbour == AIR || neighbour == WATER
}
fn water_depth(w: World&, c: Cell) -> i64 {
    var depth: i64 = 1;
    var y = c.y - 1;
    while y >= 0 && block_at(w, cell(c.x, y, c.z)) == WATER {
        depth++;
        y--;
    }
    depth
}
fn add_face(w: World&, vertices: Vertex[>..]&, indices: u32[>..]&, c: Cell, b: u8, face: i64) {
    let n = NORMAL[face];
    let u = ACROSS[face];
    let v = UP[face];
    let outside = c + n;
    let base = vertices.len as u32;
    for corner in CORNERS {
        let side_u = offset(outside, u, corner.x as i64);
        let side_v = offset(outside, v, corner.y as i64);
        let diagonal = offset(side_u, v, corner.y as i64);
        let a = solid(block_at(w, side_u));
        let d = solid(block_at(w, side_v));
        let e = solid(block_at(w, diagonal));
        // Three neighbouring blocks darken a corner; two touching sides
        // close it completely, even if the diagonal happens to be air.
        var occlusion = 0;
        if a { occlusion++; }
        if d { occlusion++; }
        if e { occlusion++; }
        if a && d { occlusion = 3; }
        let shade = if b == WATER {
            let depth = water_depth(w, c) as f32;
            clamp(depth / 12.0, 0.0, 1.0)
        } else {
            sky_light(w, outside) * (1.0 - occlusion * 0.16)
        };
        let p = position(c) + f3(0.5) + position(n) * f3(0.5) +
                position(u) * f3(corner.x * 0.5) + position(v) * f3(corner.y * 0.5);
        let uv = atlas_uv(tile_for(b, face), corner.x * 0.5 + 0.5, 0.5 - corner.y * 0.5);
        vertices.push(Vertex { p, position(n), uv, shade, b });
    }
    indices.append([base, base + 1, base + 2, base, base + 2, base + 3]);
}
fn rebuild_chunk(w: World&, r: Renderer&, cx: i64, cz: i64) {
    // Scratch lives only until this function returns. The GPU owns a copy.
    // Water goes in its own mesh so the opaque and translucent passes can use
    // different blend, cull, and depth-write state over the same blocks.
    var vertices: Vertex[>..] = [];
    var indices:  u32[>..]    = [];
    var water_vertices: Vertex[>..] = [];
    var water_indices:  u32[>..]    = [];
    for y in HEIGHT {
        for z in cz * CHUNK..(cz + 1) * CHUNK {
            for x in cx * CHUNK..(cx + 1) * CHUNK {
                let c = cell(x, y, z);
                let b = block_at(w, c);
                if b == AIR { continue; }
                if b == WATER {
                    for face in 6 {
                        if face_visible(b, block_at(w, c + NORMAL[face])) {
                            add_face(w, water_vertices, water_indices, c, b, face);
                        }
                    }
                } else {
                    for face in 6 {
                        if face_visible(b, block_at(w, c + NORMAL[face])) {
                            add_face(w, vertices, indices, c, b, face);
                        }
                    }
                }
            }
        }
    }
    let i = cz * CHUNKS_X + cx;
    if r.chunks[i].vertices.id != 0 { gfx::release(r.chunks[i].vertices); }
    if r.chunks[i].indices.id != 0 { gfx::release(r.chunks[i].indices); }
    if r.chunks[i].water_vertices.id != 0 { gfx::release(r.chunks[i].water_vertices); }
    if r.chunks[i].water_indices.id != 0 { gfx::release(r.chunks[i].water_indices); }
    r.chunks[i] = ChunkMesh { count: indices.len, water_count: water_indices.len, .. };
    if indices.len > 0 {
        r.chunks[i].vertices = gfx::vertex_buffer(bytes_of(vertices));
        r.chunks[i].indices = gfx::index_buffer(bytes_of(indices));
        if r.chunks[i].vertices.id == 0 || r.chunks[i].indices.id == 0 {
            abort(str("chunk buffers: ", gfx::error()));
        }
    }
    if water_indices.len > 0 {
        r.chunks[i].water_vertices = gfx::vertex_buffer(bytes_of(water_vertices));
        r.chunks[i].water_indices = gfx::index_buffer(bytes_of(water_indices));
        if r.chunks[i].water_vertices.id == 0 || r.chunks[i].water_indices.id == 0 {
            abort(str("water chunk buffers: ", gfx::error()));
        }
    }
}
fn rebuild_dirty(w: World&, r: Renderer&) {
    var any = false;
    for i in w.dirty_chunks.len { any = any || w.dirty_chunks[i]; }
    if !any { return; }
    for z in DEPTH {
        for x in WIDTH { w.column_top[z * WIDTH + x] = highest(w, x, z); }
    }
    for cz in CHUNKS_Z {
        for cx in CHUNKS_X {
            if w.dirty_chunks[cz * CHUNKS_X + cx] {
                rebuild_chunk(w, r, cx, cz);
                w.dirty_chunks[cz * CHUNKS_X + cx] = false;
            }
        }
    }
}

fn debris_vertices(w: World&, right: float3, up: float3) -> Vertex[>..] {
    // Camera-facing squares reuse the world's texture atlas and lighting.
    // Only a small patch of each tile is needed for a chip of that material.
    var vertices: Vertex[>..] = [];
    let order: i64[6] = [0, 1, 2, 0, 2, 3];
    let normal = cross(right, up);
    for bit in w.debris {
        if bit.life <= 0.0 { continue; }
        let size: f32 = 0.065 * min(1.0, bit.life * 8.0);
        for i in order {
            let corner = CORNERS[i];
            let p = bit.pos + right * f3(corner.x * size) + up * f3(corner.y * size);
            let uv = atlas_uv(bit.tile, 0.5 + corner.x * 0.125, 0.5 - corner.y * 0.125);
            vertices.push(Vertex { p, normal, uv, sky_light(w, floor_cell(p)), -1.0 });
        }
    }
    vertices
}

fn rot_x(p: float3, a: f32) -> float3 {
    let c = cos(a);
    let s = sin(a);
    float3 { p.x, p.y * c - p.z * s, p.y * s + p.z * c }
}
fn rot_y(p: float3, a: f32) -> float3 {
    let c = cos(a);
    let s = sin(a);
    float3 { p.x * c - p.z * s, p.y, p.x * s + p.z * c }
}
fn rot_z(p: float3, a: f32) -> float3 {
    let c = cos(a);
    let s = sin(a);
    float3 { p.x * c - p.y * s, p.x * s + p.y * c, p.z }
}
fn axis_half(h: float3, dir: Cell) -> f32 {
    if dir.x != 0 { h.x } else if dir.y != 0 { h.y } else { h.z }
}
fn append_turtle_box(verts: Vertex[>..]&, center: float3, half: float3, material: u8,
                     body_pos: float3, yaw: f32, roll: f32, pitch: f32,
                     pivot: float3, part_yaw: f32, part_pitch: f32, part_roll: f32) {
    let order: i64[6] = [0, 1, 2, 0, 2, 3];
    for face in 6 {
        let n = NORMAL[face];
        let u = ACROSS[face];
        let v = UP[face];
        let hn = axis_half(half, n);
        let hu = axis_half(half, u);
        let hv = axis_half(half, v);
        var normal = position(n);
        normal = rot_x(normal, part_roll);
        normal = rot_z(normal, part_pitch);
        normal = rot_y(normal, part_yaw);
        normal = rot_x(normal, roll);
        normal = rot_z(normal, pitch);
        normal = rot_y(normal, yaw);
        normal = normalize(normal);
        let tile = tile_for(material, face);
        for corner_index in order {
            let corner = CORNERS[corner_index];
            var p = center + position(n) * f3(hn) +
                    position(u) * f3(hu * corner.x) +
                    position(v) * f3(hv * corner.y);
            p = p - pivot;
            p = rot_x(p, part_roll);
            p = rot_z(p, part_pitch);
            p = rot_y(p, part_yaw);
            p = p + pivot;
            p = rot_x(p, roll);
            p = rot_z(p, pitch);
            p = rot_y(p, yaw);
            p = p + body_pos;
            let uv = atlas_uv(tile, corner.x * 0.5 + 0.5, 0.5 - corner.y * 0.5);
            verts.push(Vertex { p, normal, uv, 1.0, material });
        }
    }
}
fn append_turtle(verts: Vertex[>..]&, t: Turtle) {
    let pos = float3 { t.x, t.y, t.z };
    let zero = float3 { 0.0, 0.0, 0.0 };
    let swing = sin(t.phase);
    let glide = cos(t.phase);
    let head_pivot = float3 { 1.0, 0.22, 0.0 };
    let head_yaw = sin(t.phase * 0.45) * 0.16;
    let head_pitch = sin(t.phase * 0.35 + 0.6) * 0.07;
    let tail_pivot = float3 { -0.95, 0.15, 0.0 };
    let tail_yaw = sin(t.phase * 1.1) * 0.22;
    // Shell: layered voxel dome over a flattened belly.
    append_turtle_box(verts, float3 { 0.0, -0.10, 0.0 }, float3 { 0.92, 0.10, 0.62 },
                      PLANKS, pos, t.yaw, t.roll, t.pitch, zero, 0.0, 0.0, 0.0);
    append_turtle_box(verts, float3 { 0.0, 0.12, 0.0 }, float3 { 1.05, 0.16, 0.75 },
                      LEAVES, pos, t.yaw, t.roll, t.pitch, zero, 0.0, 0.0, 0.0);
    append_turtle_box(verts, float3 { 0.0, 0.30, 0.0 }, float3 { 0.84, 0.12, 0.58 },
                      LEAVES, pos, t.yaw, t.roll, t.pitch, zero, 0.0, 0.0, 0.0);
    append_turtle_box(verts, float3 { -0.05, 0.44, 0.0 }, float3 { 0.52, 0.08, 0.36 },
                      LEAVES, pos, t.yaw, t.roll, t.pitch, zero, 0.0, 0.0, 0.0);
    append_turtle_box(verts, float3 { 0.0, 0.53, 0.0 }, float3 { 0.30, 0.03, 0.20 },
                      PLANKS, pos, t.yaw, t.roll, t.pitch, zero, 0.0, 0.0, 0.0);
    // Neck, head, eyes, and tail follow their own pivots.
    append_turtle_box(verts, float3 { 1.10, 0.22, 0.0 }, float3 { 0.18, 0.16, 0.20 },
                      LEAVES, pos, t.yaw, t.roll, t.pitch, head_pivot,
                      head_yaw, head_pitch, 0.0);
    append_turtle_box(verts, float3 { 1.48, 0.24, 0.0 }, float3 { 0.32, 0.22, 0.25 },
                      LEAVES, pos, t.yaw, t.roll, t.pitch, head_pivot,
                      head_yaw, head_pitch, 0.0);
    append_turtle_box(verts, float3 { 1.61, 0.31, 0.258 }, float3 { 0.08, 0.06, 0.025 },
                      COAL, pos, t.yaw, t.roll, t.pitch, head_pivot,
                      head_yaw, head_pitch, 0.0);
    append_turtle_box(verts, float3 { 1.61, 0.31, -0.258 }, float3 { 0.08, 0.06, 0.025 },
                      COAL, pos, t.yaw, t.roll, t.pitch, head_pivot,
                      head_yaw, head_pitch, 0.0);
    append_turtle_box(verts, float3 { -1.08, 0.15, 0.0 }, float3 { 0.20, 0.08, 0.11 },
                      LEAVES, pos, t.yaw, t.roll, t.pitch, tail_pivot,
                      tail_yaw, 0.0, 0.0);
    // Front flippers sweep down and back on the power stroke; rear flippers
    // steer with a smaller, slower stroke.
    for side_index in 2 {
        let side: f32 = if side_index == 0 { 1.0 } else { -1.0 };
        let front_pivot = float3 { 0.55, 0.12, 0.70 * side };
        let front_center = float3 { 0.55, 0.12, 1.12 * side };
        let front_roll = -side * (0.18 + 0.52 * swing);
        let front_yaw = side * (0.32 * glide);
        append_turtle_box(verts, front_center, float3 { 0.38, 0.045, 0.42 },
                          LEAVES, pos, t.yaw, t.roll, t.pitch, front_pivot,
                          front_yaw, 0.0, front_roll);
        let rear_pivot = float3 { -0.62, 0.12, 0.55 * side };
        let rear_center = float3 { -0.62, 0.12, 0.85 * side };
        let rear_roll = -side * (0.08 + 0.16 * sin(t.phase + 2.4));
        let rear_yaw = side * (0.18 * sin(t.phase * 0.5 + 1.0));
        append_turtle_box(verts, rear_center, float3 { 0.26, 0.045, 0.30 },
                          LEAVES, pos, t.yaw, t.roll, t.pitch, rear_pivot,
                          rear_yaw, 0.0, rear_roll);
    }
}
fn turtle_vertices(w: World&) -> Vertex[>..] {
    var vertices: Vertex[>..] = [];
    for i in MAX_TURTLES { append_turtle(vertices, w.turtles[i]); }
    vertices
}

// --- shaders ----------------------------------------------------------------

// Every field begins on a 16-byte boundary, exactly as GLSL std140 wants.
// eye.w is time; target.w is mining progress, or -1 if nothing is targeted.
struct Scene {
    view_proj: gfx::mat4,
    eye:       float4,
    target:    float4,
    lights:    float4[MAX_LAMPS],
    haze:      float4,
    sun:       float4,        // xyz: direction, w: daylight strength
}
let scene_uniform = """
    layout(set = 3, binding = 0) uniform Scene {
        mat4 view_proj;
        vec4 eye;
        vec4 target;
        vec4 lights[16];
        vec4 haze;
        vec4 sun;
    };
    """;
let world_vertex = """
    layout(location = 0) in vec3 a_pos;
    layout(location = 1) in vec3 a_normal;
    layout(location = 2) in vec2 a_uv;
    layout(location = 3) in float a_shade;
    layout(location = 4) in float a_material;
    layout(set = 1, binding = 0) uniform Camera { mat4 view_proj; };
    layout(location = 0) out vec3 v_world;
    layout(location = 1) out vec3 v_normal;
    layout(location = 2) out vec2 v_uv;
    layout(location = 3) out float v_shade;
    layout(location = 4) flat out float v_material;
    void main() {
        v_world = a_pos;
        v_normal = a_normal;
        v_uv = a_uv;
        v_shade = a_shade;
        v_material = a_material;
        gl_Position = view_proj * vec4(a_pos, 1.0);
    }
    """;
let world_fragment = """
    layout(location = 0) in vec3 v_world;
    layout(location = 1) in vec3 v_normal;
    layout(location = 2) in vec2 v_uv;
    layout(location = 3) in float v_shade;
    layout(location = 4) flat in float v_material;
    layout(set = 2, binding = 0) uniform sampler2D atlas;
    layout(location = 0) out vec4 result;
    void main() {
        vec3 base = texture(atlas, v_uv).rgb;
        float direct = max(dot(v_normal, sun.xyz), 0.0) * sun.w;
        vec3 light = mix(vec3(0.10, 0.14, 0.23), vec3(0.64, 0.73, 0.82) * 0.48, sun.w);
        light += vec3(0.66, 0.59, 0.43) * direct;
        light *= v_shade;
        for (int i = 0; i < 16; i++) {
            float d = length(lights[i].xyz - v_world);
            float glow = max(0.0, 1.0 - d / 7.0);
            light += vec3(1.0, 0.63, 0.25) * glow * glow * lights[i].w;
        }
        if (v_material == 12.0) light = max(light, vec3(1.1, 0.96, 0.7));
        if (v_material == 10.0) {
            float wave = sin(v_world.x * 2.7 + eye.w) * sin(v_world.z * 3.1 - eye.w);
            base += vec3(0.04, 0.07, 0.08) * wave;
            light = max(light, vec3(mix(0.15, 0.72, sun.w)));
        }
        vec3 color = base * light;
        vec3 cell = floor(v_world - v_normal * 0.002);
        bool targeted = all(lessThan(abs(cell - target.xyz), vec3(0.1)));
        if (v_material >= 0.0 && target.w >= 0.0 && targeted) {
            vec3 local = fract(v_world);
            vec3 edge = min(local, 1.0 - local) + abs(v_normal);
            float border = min(edge.x, min(edge.y, edge.z));
            if (border < 0.018) color = vec3(1.0, 0.91, 0.57);
            // A progressively denser cracked pattern while holding mine.
            vec3 crack = abs(fract(v_world * 5.0 + sin(v_world.zxy * 13.0) * 0.2) - 0.5);
            if (target.w > 0.0 && min(crack.x + crack.y, crack.y + crack.z) < target.w * 0.18)
                color *= 0.28;
        }
        float fog = smoothstep(70.0, 260.0, length(eye.xyz - v_world));
        if (haze.w > 0.0) fog = 1.0 - exp(-length(eye.xyz - v_world) * 0.17);
        result = vec4(mix(color, haze.rgb, fog), 1.0);
    }
    """;
// Translucent water pass: animated wave normals, Schlick Fresnel sky
// reflection, a sun glint, and depth-dependent absorption. v_shade carries
// the water column depth (block count / 12) for water vertices.
let water_fragment = """
    layout(location = 0) in vec3 v_world;
    layout(location = 1) in vec3 v_normal;
    layout(location = 2) in vec2 v_uv;
    layout(location = 3) in float v_shade;
    layout(location = 4) flat in float v_material;
    layout(set = 2, binding = 0) uniform sampler2D atlas;
    layout(location = 0) out vec4 result;
    void main() {
        float t = eye.w;
        vec2 p = v_world.xz;
        float k1 = p.x * 0.55 + p.y * 0.22 + t * 0.85;
        float k2 = p.x * 0.28 - p.y * 0.61 - t * 0.65;
        float k3 = p.x * 1.35 + p.y * 1.12 + t * 1.55;
        float dhdx = cos(k1) * 0.55 * 0.045 + cos(k2) * 0.28 * 0.035 +
                     cos(k3) * 1.35 * 0.012;
        float dhdz = cos(k1) * 0.22 * 0.045 - cos(k2) * 0.61 * 0.035 +
                     cos(k3) * 1.12 * 0.012;
        vec3 N = normalize(vec3(-dhdx * 2.2, 1.0, -dhdz * 2.2));
        vec3 V = normalize(eye.xyz - v_world);
        if (dot(N, V) < 0.0) { N = -N; }
        float ndv = clamp(dot(N, V), 0.0, 1.0);
        float fresnel = 0.02 + 0.98 * pow(1.0 - ndv, 5.0);
        vec3 R = reflect(-V, N);
        float day = clamp(sun.w, 0.0, 1.0);
        vec3 zenith = mix(vec3(0.008, 0.015, 0.045), vec3(0.29, 0.57, 0.79), day);
        vec3 reflected = mix(haze.rgb, zenith, clamp(R.y, 0.0, 1.0));
        float glint = pow(max(dot(R, normalize(sun.xyz)), 0.0), 220.0) * day * 2.4;
        float depth = clamp(v_shade, 0.0, 1.0);
        vec3 shallow = vec3(0.18, 0.68, 0.70) * mix(0.18, 1.0, day);
        vec3 deep = vec3(0.015, 0.19, 0.27) * mix(0.12, 1.0, day);
        vec3 body = mix(shallow, deep, depth);
        body *= 0.96 + 0.04 * texture(atlas, v_uv).r;
        for (int i = 0; i < 16; i++) {
            float d = length(lights[i].xyz - v_world);
            float glow = max(0.0, 1.0 - d / 9.0);
            body += vec3(1.0, 0.62, 0.24) * glow * glow * lights[i].w * 0.16;
        }
        vec3 color = mix(body, reflected, fresnel) + vec3(1.0, 0.94, 0.78) * glint;
        float clarity = smoothstep(0.04, 0.72, depth);
        float alpha = clamp(mix(mix(0.34, 0.985, clarity), 0.995, fresnel) + glint, 0.0, 1.0);
        float dist = length(eye.xyz - v_world);
        float fog = smoothstep(70.0, 260.0, dist);
        if (haze.w > 0.0) fog = 1.0 - exp(-dist * 0.17);
        color = mix(color, haze.rgb, fog);
        alpha = mix(alpha, 1.0, fog);
        result = vec4(color, alpha);
    }
    """;
let sky_vertex = """
    layout(location = 0) out vec2 v_uv;
    void main() {
        vec2 p = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
        v_uv = p;
        gl_Position = vec4(p * 2.0 - 1.0, 0.9999, 1.0);
    }
    """;
struct Sky { ahead: float4, right: float4, up: float4, info: float4, sun: float4, haze: float4 }
let sky_fragment = """
    layout(location = 0) in vec2 v_uv;
    layout(location = 0) out vec4 result;
    layout(set = 3, binding = 0) uniform Sky {
        vec4 ahead; vec4 right; vec4 up; vec4 info; vec4 sun; vec4 haze;
    };
    void main() {
        vec2 p = v_uv * 2.0 - 1.0;
        vec3 ray = normalize(ahead.xyz + right.xyz * p.x * info.x + up.xyz * p.y);
        vec3 zenith = mix(vec3(0.008, 0.015, 0.045), vec3(0.29, 0.57, 0.79), sun.w);
        vec3 color = mix(haze.rgb, zenith,
                         clamp(ray.y * 1.4, 0.0, 1.0));
        float glow = pow(max(dot(ray, sun.xyz), 0.0), 32.0);
        color += vec3(0.18, 0.14, 0.05) * glow * sun.w;
        if (ray.y > 0.0 && dot(ray, sun.xyz) > 0.9975) color = vec3(1.0, 0.95, 0.72);
        if (ray.y > 0.0 && dot(ray, -sun.xyz) > 0.9985) color = vec3(0.72, 0.79, 0.9);
        // A sparse hash of direction cells makes stars stay fixed as we turn.
        vec3 star_cell = floor(ray * 220.0);
        float star = fract(sin(dot(star_cell, vec3(12.9898, 78.233, 37.719))) * 43758.5453);
        if (ray.y > 0.12 && star > 0.9985) color += vec3(0.65) * (1.0 - sun.w);
        if (ray.y > 0.08) {
            vec2 p = ray.xz * (30.0 / ray.y) + vec2(info.y * 0.22, 0.0);
            vec2 grid = floor(p / 5.0);
            float n = sin(grid.x * 1.7 + sin(grid.y * 2.3)) + cos(grid.y * 1.2);
            vec3 cloud = mix(vec3(0.09, 0.12, 0.20), vec3(0.95, 0.96, 0.92), sun.w);
            if (n > 0.8) color = mix(color, cloud, smoothstep(0.08, 0.3, ray.y));
        }
        if (info.z > 0.0) color = vec3(0.08, 0.28, 0.38);
        result = vec4(color, 1.0);
    }
    """;

// --- a tiny immediate-mode HUD, also drawn with gfx ---------------------------

// A 5 x 7 font is enough for this sample. Each row is a five-bit mask.
// No font file, font rasterizer, or text texture is needed: set bits become
// little rectangles in the same batch as the panels and inventory icons.
fn glyph(c: u8) -> u8[7] {
    match c {
        'A' => [14, 17, 17, 31, 17, 17, 17], 'B' => [30, 17, 17, 30, 17, 17, 30],
        'C' => [14, 17, 16, 16, 16, 17, 14], 'D' => [30, 17, 17, 17, 17, 17, 30],
        'E' => [31, 16, 16, 30, 16, 16, 31], 'F' => [31, 16, 16, 30, 16, 16, 16],
        'G' => [14, 17, 16, 23, 17, 17, 15], 'H' => [17, 17, 17, 31, 17, 17, 17],
        'I' => [14, 4, 4, 4, 4, 4, 14], 'J' => [7, 2, 2, 2, 18, 18, 12],
        'K' => [17, 18, 20, 24, 20, 18, 17], 'L' => [16, 16, 16, 16, 16, 16, 31],
        'M' => [17, 27, 21, 21, 17, 17, 17], 'N' => [17, 25, 21, 19, 17, 17, 17],
        'O' => [14, 17, 17, 17, 17, 17, 14], 'P' => [30, 17, 17, 30, 16, 16, 16],
        'Q' => [14, 17, 17, 17, 21, 18, 13], 'R' => [30, 17, 17, 30, 20, 18, 17],
        'S' => [15, 16, 16, 14, 1, 1, 30], 'T' => [31, 4, 4, 4, 4, 4, 4],
        'U' => [17, 17, 17, 17, 17, 17, 14], 'V' => [17, 17, 17, 17, 17, 10, 4],
        'W' => [17, 17, 17, 21, 21, 21, 10], 'X' => [17, 17, 10, 4, 10, 17, 17],
        'Y' => [17, 17, 10, 4, 4, 4, 4], 'Z' => [31, 1, 2, 4, 8, 16, 31],
        '0' => [14, 17, 19, 21, 25, 17, 14], '1' => [4, 12, 4, 4, 4, 4, 14],
        '2' => [14, 17, 1, 2, 4, 8, 31], '3' => [30, 1, 1, 14, 1, 1, 30],
        '4' => [2, 6, 10, 18, 31, 2, 2], '5' => [31, 16, 16, 30, 1, 1, 30],
        '6' => [14, 16, 16, 30, 17, 17, 14], '7' => [31, 1, 2, 4, 8, 8, 8],
        '8' => [14, 17, 17, 14, 17, 17, 14], '9' => [14, 17, 17, 15, 1, 1, 14],
        '-' => [0, 0, 0, 31, 0, 0, 0], '+' => [0, 4, 4, 31, 4, 4, 0],
        '.' => [0, 0, 0, 0, 0, 12, 12], ':' => [0, 12, 12, 0, 12, 12, 0],
        '/' => [1, 2, 2, 4, 8, 8, 16], '(' => [2, 4, 8, 8, 8, 4, 2],
        ')' => [8, 4, 2, 2, 2, 4, 8], _ => [0; 7],
    }
}
struct HudVertex { pos: float2, uv: float2, color: u8[4] }
let INK:   u8[4] = [235, 237, 223, 255];
let MUTED: u8[4] = [166, 183, 181, 255];
let GOLD:  u8[4] = [250, 209, 116, 255];
let PANEL: u8[4] = [22, 34, 40, 225];
let WHITE: u8[4] = [255, 255, 255, 255];

fn quad(out: HudVertex[>..]&, x: f32, y: f32, w: f32, h: f32, color: u8[4], tile: i64) {
    let a = HudVertex { float2 { x, y }, atlas_uv(tile, 0.0, 0.0), color };
    let b = HudVertex { float2 { x + w, y }, atlas_uv(tile, 1.0, 0.0), color };
    let c = HudVertex { float2 { x + w, y + h }, atlas_uv(tile, 1.0, 1.0), color };
    let d = HudVertex { float2 { x, y + h }, atlas_uv(tile, 0.0, 1.0), color };
    out.append([a, b, c, a, c, d]);
}
fn rect(out: HudVertex[>..]&, x: f32, y: f32, w: f32, h: f32, color: u8[4]) {
    quad(out, x, y, w, h, color, WHITE_TILE);
}
fn text(out: HudVertex[>..]&, x: f32, y: f32, words: const u8[:], color: u8[4], scale: f32) {
    var at = x;
    for c in words {
        let rows = glyph(c);
        for row in 7 {
            for col in 5 {
                if (rows[row] & (1 << (4 - col))) != 0 {
                    rect(out, at + col * scale, y + row * scale, scale, scale, color);
                }
            }
        }
        at += 6.0 * scale;
    }
}
fn centred(out: HudVertex[>..]&, middle: f32, y: f32, words: const u8[:], color: u8[4]) {
    text(out, middle - words.len * 6.0, y, words, color, 2.0);
}
fn next_goal(w: World&) -> const u8[:] {
    if w.game.tool == 0 && w.game.bag[2] < 2 && w.game.bag[3] < 5 { return "GATHER TWO WOOD BLOCKS"; }
    if w.game.tool == 0 { return "C - MAKE PLANKS AND A WOODEN PICK"; }
    if w.game.tool == 1 { return "MINE THREE STONE - C TO UPGRADE"; }
    if w.game.bag[6] == 0 && w.lamp_count == 0 { return "FIND COAL - C TO CRAFT LAMPS"; }
    "BUILD A CABIN - LIGHT YOUR CAVE"
}
fn block_name(w: World&, b: u8) -> const u8[:] {
    if b == BEDROCK { return "BEDROCK - UNBREAKABLE"; }
    if (b == STONE || b == COAL || b == COBBLE) && w.game.tool == 0 { return "NEEDS A PICK - PRESS C"; }
    if b == GRASS { return "GRASS"; }
    if b == COAL { return "COAL ORE"; }
    let slot = drop_slot(b);
    if slot >= 0 { return SLOT_NAME[slot]; }
    ""
}
fn hud(s: Session&, out: HudVertex[>..]&, size: float2, hit: Hit, progress: f32,
       crafting: bool, paused: bool, help: bool) {
    rect(out, 18.0, 18.0, 418.0, 99.0, PANEL);
    rect(out, 18.0, 18.0, 4.0, 99.0, GOLD);
    text(out, 34.0, 31.0, "MINI MINECRAFT", GOLD, 2.0);
    let fps_label = str("FPS ", round(min(s.play.fps, 9999.0)) as i32);
    text(out, 18.0 + 418.0 - 14.0 - fps_label.len * 9.0, 33.0, fps_label, MUTED, 1.5);
    text(out, 34.0, 56.0, next_goal(s.world), INK, 1.5);
    let tool = if s.world.game.tool == 0 { "HANDS" } else if s.world.game.tool == 1 { "WOODEN PICK" } else { "STONE PICK" };
    text(out, 34.0, 79.0, str(tool, "  /  SEED ", s.world.game.seed), MUTED, 1.0);
    let phase = if daylight(s.world) < 0.2 { "NIGHT - LIGHT YOUR HOME" }
                else if s.world.day_time > 450.0 { "DAWN" }
                else if s.world.day_time > 270.0 { "DUSK - CRAFT SOME LAMPS" }
                else if s.world.day_time < 150.0 { "MORNING" } else { "AFTERNOON" };
    let mode = if s.world.flying { "  /  FLYING" } else { "" };
    text(out, 34.0, 95.0, str(phase, mode), MUTED, 1.0);

    if help && !crafting && !paused {
        let x = size.x - 316.0;
        rect(out, x, 18.0, 298.0, 192.0, PANEL);
        text(out, x + 14.0, 31.0, "MAKE YOURSELF AT HOME", GOLD, 1.5);
        let lines: const u8[:][9] = [
            "WASD WALK OR FLY  /  SPACE JUMP OR SWIM",
            "SHIFT RUN  /  CTRL SNEAK - STOPS AT LEDGES",
            "F TOGGLE FLIGHT  /  SPACE UP  /  SHIFT DOWN",
            "MOUSE OR ARROWS LOOK  /  LEFT HOLD MINE",
            "RIGHT OR E PLACE - HOLD TO BUILD",
            "MIDDLE CLICK PICKS MATERIAL",
            "1-8 OR WHEEL SELECT  /  C CRAFT",
            "F5 SAVE  /  F9 LOAD  /  F12 PHOTO",
            "ESC PAUSE  /  H HIDE HELP"];
        for i in lines.len { text(out, x + 14.0, 58.0 + i * 16.0, lines[i], INK, 1.0); }
    } else if !crafting && !paused { text(out, size.x - 132.0, 26.0, "H - HELP", INK, 1.5); }

    let bar_x = (size.x - SLOTS * 66.0) * 0.5;
    let bar_y = size.y - 82.0;
    for i in SLOTS {
        let x = bar_x + i * 66.0;
        rect(out, x, bar_y, 62.0, 64.0, if s.world.game.selected == i { GOLD } else { PANEL });
        rect(out, x + 3.0, bar_y + 3.0, 56.0, 58.0, PANEL);
        let tile = if i == 7 { 10 } else { tile_for(SLOT_BLOCK[i], 4) };
        let tint: u8[4] = if s.world.game.bag[i] == 0 { [105, 110, 113, 255] } else { WHITE };
        quad(out, x + 17.0, bar_y + 8.0, 28.0, 28.0, tint, tile);
        text(out, x + 7.0, bar_y + 8.0, str(i + 1), GOLD, 1.0);
        text(out, x + 7.0, bar_y + 40.0, SLOT_NAME[i], MUTED, 1.0);
        text(out, x + 7.0, bar_y + 51.0, str(s.world.game.bag[i]), INK, 1.0);
    }
    centred(out, size.x * 0.5, bar_y - 25.0, SLOT_NAME[s.world.game.selected], INK);
    if !crafting && !paused {
        let cx = size.x * 0.5;
        let cy = size.y * 0.5;
        rect(out, cx - 7.0, cy - 2.0, 15.0, 5.0, PANEL);
        rect(out, cx - 2.0, cy - 7.0, 5.0, 15.0, PANEL);
        rect(out, cx - 6.0, cy, 13.0, 1.0, INK);
        rect(out, cx, cy - 6.0, 1.0, 13.0, INK);
        if hit.found {
            let label = block_name(s.world, block_at(s.world, hit.at));
            text(out, cx - label.len * 3.0, cy + 22.0, label, INK, 1.0);
            if progress > 0.0 {
                rect(out, cx - 40.0, cy + 37.0, 80.0, 5.0, PANEL);
                rect(out, cx - 40.0, cy + 37.0, 80.0 * progress, 5.0, GOLD);
            }
        }
    }
    if s.world.message_time > 0.0 {
        let width: f32 = s.world.message.len * 9.0 + 28.0;
        rect(out, (size.x - width) * 0.5, bar_y - 65.0, width, 28.0, PANEL);
        text(out, (size.x - width) * 0.5 + 14.0, bar_y - 57.0, s.world.message, GOLD, 1.5);
    }
    if crafting {
        let x = (size.x - 504.0) * 0.5;
        let y = (size.y - 300.0) * 0.5;
        rect(out, x, y, 504.0, 300.0, PANEL);
        rect(out, x, y, 504.0, 3.0, GOLD);
        text(out, x + 22.0, y + 20.0, "CRAFTING", GOLD, 2.0);
        text(out, x + 22.0, y + 48.0, "CLICK A RECIPE OR PRESS ITS NUMBER", MUTED, 1.5);
        let titles: const u8[:][4] = ["1  FOUR PLANKS", "2  WOODEN PICK", "3  STONE PICK", "4  FOUR LAMPS"];
        let costs: const u8[:][4] = ["1 WOOD", "5 PLANKS", "3 STONE + 2 PLANKS + WOODEN PICK",
                                      "1 COAL + 1 PLANK"];
        for i in 4 {
            let row_y = y + 78.0 + i * 46.0;
            rect(out, x + 16.0, row_y, 472.0, 40.0, [42, 57, 60, 250]);
            let ready = can_craft(s.world, i);
            text(out, x + 28.0, row_y + 7.0, titles[i], if ready { INK } else { MUTED }, 1.5);
            let owned = (i == 1 && s.world.game.tool >= 1) || (i == 2 && s.world.game.tool >= 2);
            text(out, x + 424.0, row_y + 8.0, if ready { "READY" } else if owned { "OWNED" } else { "NEED" },
                 if ready { GOLD } else { MUTED }, 1.0);
            text(out, x + 28.0, row_y + 26.0, costs[i], MUTED, 1.0);
        }
        text(out, x + 22.0, y + 264.0, "HOLD SHIFT WITH A RECIPE TO CRAFT ALL.", GOLD, 1.0);
        text(out, x + 22.0, y + 280.0, "TOOLS EQUIP AUTOMATICALLY. C OR ESC CLOSES.", MUTED, 1.0);
    } else if paused {
        rect(out, (size.x - 400.0) * 0.5, size.y * 0.5 - 45.0, 400.0, 90.0, PANEL);
        centred(out, size.x * 0.5, size.y * 0.5 - 26.0, "PAUSED", GOLD);
        text(out, size.x * 0.5 - 162.0, size.y * 0.5 + 4.0,
             "CLICK OR ESC TO RESUME. F5 SAVES.", INK, 1.5);
    }
}
let hud_vertex = """
    layout(location = 0) in vec2 a_pos;
    layout(location = 1) in vec2 a_uv;
    layout(location = 2) in vec4 a_color;
    layout(set = 1, binding = 0) uniform Screen { vec4 size; };
    layout(location = 0) out vec2 v_uv;
    layout(location = 1) out vec4 v_color;
    void main() {
        v_uv = a_uv; v_color = a_color;
        gl_Position = vec4(a_pos.x / size.x * 2.0 - 1.0, 1.0 - a_pos.y / size.y * 2.0, 0.0, 1.0);
    }
    """;
let hud_fragment = """
    layout(location = 0) in vec2 v_uv;
    layout(location = 1) in vec4 v_color;
    layout(set = 2, binding = 0) uniform sampler2D atlas;
    layout(location = 0) out vec4 result;
    void main() { result = texture(atlas, v_uv) * v_color; }
    """;

// --- gameplay checks, with no window -----------------------------------------

fn world_checksum(w: World&) -> u32 {
    var h: u32 = 2166136261;
    for b in w.blocks { h = (h ^ b) * 16777619; }
    h
}
fn gameplay_tests(w: World&) {
    generate(w, 123);
    let checksum = world_checksum(w);
    assert(WIDTH == 160 && HEIGHT == 64 && DEPTH == 160 && VOLUME == 1638400);
    assert(CHUNKS_X == 10 && CHUNKS_Z == 10);
    assert(mc_world_volume() == VOLUME);
    assert(ground_height(w, 80, 80) == 19);
    assert(ground_height(w, 46, 56) < 19);
    assert(ground_height(w, 116, 80) > 19);
    assert(abs(w.game.player.feet.x - 80.5) < 0.01 &&
           abs(w.game.player.feet.z - 80.5) < 0.01);
    assert(!blocked(w, w.game.player.feet));
    assert(valid_save(w.game, w.blocks));
    assert(daylight(w) == 1.0 && sun_direction(w).y > 0.0);
    w.day_time = 450.0;
    assert(daylight(w) == 0.0 && sun_direction(w).y < 0.0);
    w.day_time = DAY_LENGTH - 0.25;
    advance_time(w, 0.5);
    assert(abs(w.day_time - 0.25) < 0.001);
    generate(w, 123);
    assert(checksum == world_checksum(w));
    var counts: i64[13] = [0; 13];
    for b in w.blocks { counts[b]++; }
    assert(counts[WOOD] > 20 && counts[WATER] > 20 && counts[COAL] > 20);
    generate(w, 321);
    assert(checksum != world_checksum(w));

    // Turtles follow deterministic swim loops and animate while afloat.
    generate(w, 123);
    assert(MAX_TURTLES == 3);
    for i in MAX_TURTLES {
        assert(finite_f32(w.turtles[i].x) && finite_f32(w.turtles[i].y) &&
               finite_f32(w.turtles[i].z) && finite_f32(w.turtles[i].yaw));
    }
    let first_turtle_x = w.turtles[0].x;
    let first_turtle_z = w.turtles[0].z;
    let first_turtle_phase = w.turtles[0].phase;
    update_turtles(w, 0.5);
    assert(abs(w.turtles[0].x - first_turtle_x) +
           abs(w.turtles[0].z - first_turtle_z) > 0.01);
    assert(w.turtles[0].phase > first_turtle_phase + 1.0);
    let turtle_mesh = turtle_vertices(w);
    assert(turtle_mesh.len > 0 && turtle_mesh.len <= MAX_TURTLE_VERTICES);

    // A small, controlled arena isolates movement and interaction from the
    // terrain generator. All checks call the same functions as the game.
    w.game = SaveHeader { version: 1, seed: 7, .. };
    for i in VOLUME { w.blocks[i] = AIR; }
    for z in DEPTH {
        for x in WIDTH { put(w, cell(x, 0, z), BEDROCK); }
    }
    w.game.player = Player { feet: float3 { 10.5, 1.001, 10.5 }, .. };
    put(w, cell(10, 2, 7), WOOD);
    let hit = ray(w, eye(w), float3 { 0.0, 0.0, -1.0 }, 6.0);
    assert(hit.found && hit.at == cell(10, 2, 7) && hit.before == cell(10, 2, 8));
    assert(!ray(w, eye(w), float3 { 1.0, 0.0, 0.0 }, 6.0).found);
    assert(mine(w, hit.at) && w.game.bag[2] == 1 && block_at(w, hit.at) == AIR);
    assert(w.debris[0].life > 0.0);
    animate_debris(w, 1.0);
    for bit in w.debris { assert(bit.life <= 0.0); }
    assert(!mine(w, cell(10, 0, 10)));
    assert(craft(w, 0) && w.game.bag[3] == 4 && w.game.bag[2] == 0);
    assert(!craft(w, 1));
    w.game.bag[2] = 1;
    assert(craft(w, 0) && craft(w, 1) && w.game.tool == 1 && w.game.bag[3] == 3);
    for x in 3 { put(w, cell(15 + x, 1, 10), STONE); assert(mine(w, cell(15 + x, 1, 10))); }
    assert(craft(w, 2) && w.game.tool == 2 && w.game.bag[1] == 0 && w.game.bag[3] == 1);
    put(w, cell(15, 1, 10), COAL);
    assert(mine(w, cell(15, 1, 10)) && craft(w, 3) && w.game.bag[6] == 4);
    w.game.selected = 6;
    assert(place(w, hit) && block_at(w, hit.before) == LAMP && w.lamp_count == 1);
    w.game.selected = 0;
    pick_material(w, Hit { true, hit.before, hit.at, 1.0 });
    assert(w.game.selected == 6 && w.game.bag[6] == 3);
    assert(!place(w, hit));
    let self_hit = Hit { true, cell(10, 1, 9), cell(10, 1, 10), 1.0 };
    assert(!place(w, self_hit));
    assert(mine(w, hit.before) && w.lamp_count == 0);
    for i in 120 { walk(w, float2_0, false, false); }
    assert(w.game.player.grounded && abs(w.game.player.feet.y - 1.0) < 0.005);
    var peak: f32 = 0.0;
    for i in 180 {
        walk(w, float2_0, i == 0, false);
        peak = max(peak, w.game.player.feet.y);
    }
    assert(peak > 2.1 && w.game.player.grounded);
    for y in 1..5 { put(w, cell(11, y, 10), STONE); }
    for i in 120 { walk(w, float2 { 1.0, 0.0 }, false, true); }
    assert(w.game.player.feet.x < 10.711 && !blocked(w, w.game.player.feet));
    assert(blocked(w, float3 { 0.0, 1.0, 2.0 }));

    // A low ceiling stops a jump; swimming can climb a one-block shore.
    put(w, cell(10, 3, 10), STONE);
    for i in 40 { walk(w, float2_0, i == 0, false); }
    assert(w.game.player.feet.y < 1.201 && !blocked(w, w.game.player.feet));
    w.game.player = Player { feet: float3 { 30.5, 1.0, 30.5 }, .. };
    for y in 1..4 {
        for x in 29..32 { put(w, cell(x, y, 30), WATER); }
        put(w, cell(32, y, 30), SAND);
    }
    put(w, cell(32, 4, 30), SAND);
    for i in 240 { walk(w, float2 { 1.0, 0.0 }, true, false); }
    assert(w.game.player.feet.x > 32.5 && !blocked(w, w.game.player.feet));
    w.game.player = Player { feet: float3 { 30.5, 1.0, 30.5 }, .. };
    for i in 240 { walk(w, float2 { 1.0, 0.0 }, true, false, true); }
    assert(w.game.player.feet.x > 32.5 && !blocked(w, w.game.player.feet));

    // Sneaking holds every edge and corner of a one-block platform, even
    // if run is held too. Jumping or releasing sneak still lets us leave.
    put(w, cell(60, 3, 60), STONE);
    let directions: float2[8] = [
        float2 { 1.0, 0.0 }, float2 { -1.0, 0.0 },
        float2 { 0.0, 1.0 }, float2 { 0.0, -1.0 },
        float2 { 1.0, 1.0 }, float2 { -1.0, 1.0 },
        float2 { 1.0, -1.0 }, float2 { -1.0, -1.0 }];
    for direction in directions {
        w.game.player = Player { feet: float3 { 60.5, 4.001, 60.5 }, grounded: true, .. };
        for i in 240 { walk(w, direction, false, true, true); }
        assert(w.game.player.feet.y > 3.999 && w.game.player.grounded && supported(w, w.game.player.feet));
    }
    for i in 120 { walk(w, float2 { -1.0, -1.0 }, false, false); }
    assert(w.game.player.feet.y < 3.0);
    w.game.player = Player { feet: float3 { 60.5, 4.001, 60.5 }, grounded: true, .. };
    for i in 120 { walk(w, float2 { 1.0, 0.0 }, i == 0, false, true); }
    assert(w.game.player.feet.x > 61.3 && w.game.player.feet.y < 3.95);
    w.game.player = Player { feet: float3 { 60.5, 4.001, 60.5 }, grounded: true, .. };
    put(w, cell(60, 3, 60), AIR);
    for i in 120 { walk(w, float2_0, false, false, true); }
    assert(w.game.player.feet.y < 1.01);

    // Bulk crafting consumes only complete recipes, respects stack space,
    // and buys a permanent tool once. Ordinary crafting still makes one batch.
    let saved_inventory = w.game.bag;
    let saved_tool = w.game.tool;
    w.game.bag[2] = 3;
    w.game.bag[3] = 0;
    assert(craft_batches(w, 0, false) == 1 && w.game.bag[2] == 2 && w.game.bag[3] == 4);
    assert(craft_batches(w, 0, true) == 2 && w.game.bag[2] == 0 && w.game.bag[3] == 12);
    w.game.bag[2] = 3;
    w.game.bag[3] = 994;
    assert(craft_batches(w, 0, true) == 1 && w.game.bag[2] == 2 && w.game.bag[3] == 998);
    assert(craft_batches(w, 0, true) == 0 && w.game.bag[2] == 2);
    w.game.bag[7] = 3;
    w.game.bag[3] = 2;
    w.game.bag[6] = 0;
    assert(craft_batches(w, 3, true) == 2 && w.game.bag[7] == 1 && w.game.bag[3] == 0 && w.game.bag[6] == 8);
    w.game.tool = 0;
    w.game.bag[3] = 10;
    assert(craft_batches(w, 1, true) == 1 && w.game.tool == 1 && w.game.bag[3] == 5);
    assert(craft_batches(w, 1, true) == 0 && w.game.bag[3] == 5);
    w.game.bag[1] = 6;
    assert(craft_batches(w, 2, true) == 1 && w.game.tool == 2 && w.game.bag[1] == 3 && w.game.bag[3] == 3);
    w.game.bag = saved_inventory;
    w.game.tool = saved_tool;

    // Out-of-range reach, negative directions, and chunk-border edits.
    put(w, cell(30, 8, 30), STONE);
    assert(!ray(w, float3 { 20.5, 8.5, 30.5 }, float3 { 1.0, 0.0, 0.0 }, 6.0).found);
    let back = ray(w, float3 { 33.5, 8.5, 30.5 }, float3 { -1.0, 0.0, 0.0 }, 6.0);
    assert(back.found && back.before == cell(31, 8, 30));
    for i in w.dirty_chunks.len { w.dirty_chunks[i] = false; }
    edit(w, cell(15, 8, 15), PLANKS);
    assert(w.dirty_chunks[0] && w.dirty_chunks[1] && w.dirty_chunks[CHUNKS_X] && w.dirty_chunks[CHUNKS_X + 1]);

    w.game.selected = 6;
    w.game.bag[6] = 20;
    for i in MAX_LAMPS { edit(w, cell(i + 1, 2, 1), LAMP); }
    assert(w.lamp_count == MAX_LAMPS && !place(w, back));
    assert(w.game.bag[6] == 20);
    w.game.bag[2] = 999;
    put(w, cell(20, 2, 20), WOOD);
    assert(!mine(w, cell(20, 2, 20)) && block_at(w, cell(20, 2, 20)) == WOOD);

    w.day_time = 450.0;
    var image = save_image(w);
    let saved_checksum = world_checksum(w);
    let saved_bag = w.game.bag;
    w.blocks[0] = AIR;
    w.game.bag[0] = 123;
    w.day_time = 90.0;
    assert(restore(w, image) && valid_save(w.game, w.blocks));
    assert(world_checksum(w) == saved_checksum && w.game.bag == saved_bag);
    assert(w.day_time == 450.0);
    // Non-finite/out-of-range clocks cannot replace a good world.
    w.day_time = -1.0;
    let bad_clock = save_image(w);
    w.day_time = 450.0;
    assert(!restore(w, bad_clock) && w.day_time == 450.0);
    assert(!restore(w, image[..image.len - 1]));
    assert(!restore(w, image[..2]));
    image[0] = 'X';
    assert(!restore(w, image) && world_checksum(w) == saved_checksum);
    image[0] = 'G';
    let grid_start = 4 + to_bytes([SaveHeader { .. }]).len;
    image[grid_start] = AIR;
    assert(!restore(w, image) && world_checksum(w) == saved_checksum);

    // Old 80 x 40 x 80 saves migrate into the centre of the expanded map.
    generate(w, 123);
    let probe_y = highest(w, 10, 10);
    let probe_block = block_at(w, cell(10, probe_y, 10));
    assert(block_at(w, cell(80, 10, 80)) != AIR);
    var old_blocks: u8[OLD_VOLUME] = [AIR; OLD_VOLUME];
    for z in OLD_DEPTH {
        for x in OLD_WIDTH { old_blocks[z * OLD_WIDTH + x] = BEDROCK; }
    }
    old_blocks[(3 * OLD_DEPTH + 5) * OLD_WIDTH + 7] = COAL;
    var old_game = SaveHeader { version: 1, seed: 123, .. };
    old_game.player = Player {
        feet: float3 { 12.5, 20.0, 13.5 },
        velocity: 0.0, yaw: 0.25, pitch: -0.1, grounded: false };
    old_game.bag[2] = 9;
    old_game.bag[6] = 4;
    old_game.tool = 2;
    old_game.selected = 3;
    var old_clock: f32 = 450.0;
    var old_image: u8[>..] = [];
    old_image.append("GSM2");
    to_bytes([old_game], old_image);
    old_image.append(old_blocks);
    to_bytes([old_clock], old_image);
    let old_rev = w.revision;
    assert(restore(w, old_image));
    assert(valid_save(w.game, w.blocks));
    assert(block_at(w, cell(47, 3, 45)) == COAL);
    assert(block_at(w, cell(40, 0, 40)) == BEDROCK);
    assert(block_at(w, cell(80, 10, 80)) == AIR);
    assert(block_at(w, cell(10, probe_y, 10)) == probe_block);
    assert(abs(w.game.player.feet.x - 52.5) < 0.001 &&
           abs(w.game.player.feet.y - 20.0) < 0.001 &&
           abs(w.game.player.feet.z - 53.5) < 0.001);
    assert(w.game.seed == 123 && w.game.tool == 2 && w.game.selected == 3 &&
           w.game.bag[2] == 9 && w.game.bag[6] == 4);
    assert(w.day_time == 450.0 && !w.flying);
    assert(w.revision == old_rev + 1);

    // The clockless GSM1 image migrates from the same old grid.
    var old_legacy: u8[>..] = [];
    old_legacy.append("GSM1");
    to_bytes([old_game], old_legacy);
    old_legacy.append(old_blocks);
    w.day_time = 200.0;
    w.flying = true;
    assert(restore(w, old_legacy));
    assert(w.day_time == 90.0 && !w.flying);
    assert(block_at(w, cell(47, 3, 45)) == COAL);
    assert(abs(w.game.player.feet.x - 52.5) < 0.001 &&
           abs(w.game.player.feet.z - 53.5) < 0.001);
    // Bad legacy data leaves the live world untouched.
    let before_bad = world_checksum(w);
    let before_time = w.day_time;
    old_blocks[0] = AIR;
    var bad_legacy: u8[>..] = [];
    bad_legacy.append("GSM1");
    to_bytes([old_game], bad_legacy);
    bad_legacy.append(old_blocks);
    assert(!restore(w, bad_legacy) && world_checksum(w) == before_bad &&
           w.day_time == before_time);
    old_blocks[0] = BEDROCK;
    old_clock = -1.0;
    var bad_old_clock: u8[>..] = [];
    bad_old_clock.append("GSM2");
    to_bytes([old_game], bad_old_clock);
    bad_old_clock.append(old_blocks);
    to_bytes([old_clock], bad_old_clock);
    assert(!restore(w, bad_old_clock) && world_checksum(w) == before_bad &&
           w.day_time == before_time);
    assert(!restore(w, old_legacy[..old_legacy.len - 1]));
    // Revisioned snapshot and transactional batch apply.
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
    let oob_x: i32[3] = [160, 5, 10];
    let oob_y: i32[3] = [10, 64, 10];
    let oob_z: i32[3] = [10, 5, 160];
    assert(apply_world_edits(w, w.revision, oob_x, stone_block) == -2);
    assert(apply_world_edits(w, w.revision, oob_y, stone_block) == -2);
    assert(apply_world_edits(w, w.revision, oob_z, stone_block) == -2);
    let edge_xyz: i32[3] = [159, 63, 159];
    let edge_rev = w.revision;
    assert(apply_world_edits(w, edge_rev, edge_xyz, stone_block) == edge_rev + 1);
    assert(block_at(w, cell(159, 63, 159)) == STONE);
    let empty_xyz: i32[3] = [10, 39, 10];
    let apply_rev = w.revision;
    assert(apply_world_edits(w, apply_rev, empty_xyz, stone_block) == apply_rev + 1);
    assert(block_at(w, cell(10, 39, 10)) == STONE);
    let before_edit_rev = w.revision;
    edit(w, cell(19, 39, 19), COBBLE);
    assert(w.revision == before_edit_rev + 1);
    let tiny: u8[5] = [0; 5];
    var tiny_rev: i64 = -1;
    assert(snapshot_blocks(w, tiny, tiny_rev) == -1);
    let bad_xyz: i32[2] = [1, 2];
    assert(apply_world_edits(w, w.revision, bad_xyz, air_block) == -1);

    let dup_xyz: i32[6] = [20, 36, 20, 20, 36, 20];
    let dup_blocks: u8[2] = [STONE, PLANKS];
    let dup_rev = w.revision;
    assert(apply_world_edits(w, dup_rev, dup_xyz, dup_blocks) == dup_rev + 1);
    assert(block_at(w, cell(20, 36, 20)) == PLANKS);

    var lamp_xyz: i32[>..] = [];
    var lamp_blocks: u8[>..] = [];
    for i in 17 {
        lamp_xyz.append([(1 + i) as i32, 37, 37]);
        lamp_blocks.append([LAMP]);
    }
    let lamp_rev = w.revision;
    assert(apply_world_edits(w, lamp_rev, lamp_xyz, lamp_blocks) == -6);
    assert(w.revision == lamp_rev);

    let net_xyz: i32[6] = [21, 36, 21, 21, 36, 21];
    let net_blocks: u8[2] = [LAMP, AIR];
    let net_rev = w.revision;
    assert(apply_world_edits(w, net_rev, net_xyz, net_blocks) == net_rev + 1);
    assert(block_at(w, cell(21, 36, 21)) == AIR);

    let pc = floor_cell(w.game.player.feet);
    let pc_xyz: i32[3] = [pc.x as i32, pc.y as i32, pc.z as i32];
    let pc_old = block_at(w, pc);
    assert(!blocked(w, w.game.player.feet));
    assert(apply_world_edits(w, w.revision, pc_xyz, stone_block) == -7);
    assert(block_at(w, pc) == pc_old);
    put(w, pc, STONE);
    assert(blocked(w, w.game.player.feet));
    let far_xyz: i32[3] = [70, 36, 70];
    let far_rev = w.revision;
    assert(apply_world_edits(w, far_rev, far_xyz, stone_block) == far_rev + 1);
    put(w, pc, pc_old);

    var too_many_xyz: i32[>..] = [];
    var too_many_blocks: u8[>..] = [];
    for i in 4097 {
        too_many_xyz.append([0, 1, 0]);
        too_many_blocks.append([AIR]);
    }
    assert(apply_world_edits(w, w.revision, too_many_xyz, too_many_blocks) == -8);

    // Explicit flight mode and shared pose/save validation.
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
    assert(valid_player_pose(Player { feet: float3 { 40.5, 192.0, 40.5 }, .. }));
    assert(!valid_player_pose(Player { feet: float3 { 40.5, 192.1, 40.5 }, .. }));
    assert(set_flying_pose(w, 40.5, 60.0, 40.5, 0.0, -0.2) == 0 && w.flying);
    assert(set_flying_pose(w, 40.5, 192.0, 40.5, 0.0, 0.0) == 0 && w.flying);
    assert(set_flying_pose(w, 40.5, 192.1, 40.5, 0.0, 0.0) == -2);
    assert(land_player(w) == 0 && !w.flying);

    // Creative flight toggles, moves on every axis, respects terrain and
    // stays inside the expanded envelope.
    w.game = SaveHeader { version: 1, seed: 7, .. };
    for i in VOLUME { w.blocks[i] = AIR; }
    for z in DEPTH {
        for x in WIDTH { put(w, cell(x, 0, z), BEDROCK); }
    }
    w.game.player = Player {
        feet: float3 { 80.5, 50.0, 80.5 },
        velocity: 0.0, yaw: 0.0, pitch: 0.0, grounded: false };
    assert(FLY_MAX_Y == 192.0 && FLY_SPEED == 12.0 && FLY_VERTICAL_SPEED == 8.0);
    assert(valid_player_pose(Player { feet: float3 { 40.5, 192.0, 40.5 }, .. }));
    assert(!valid_player_pose(Player { feet: float3 { 40.5, 192.1, 40.5 }, .. }));
    assert(!valid_player_pose(Player { feet: float3 { 160.0, 60.0, 40.5 }, .. }));
    assert(!valid_player_pose(Player { feet: float3 { 40.5, 60.0, 160.0 }, .. }));
    toggle_flying(w);
    assert(w.flying && !w.game.player.grounded);
    toggle_flying(w);
    assert(!w.flying && !w.game.player.grounded);
    w.game.player.feet.y = 1.001;
    w.flying = true;
    toggle_flying(w);
    assert(!w.flying && w.game.player.grounded);

    w.game.player = Player {
        feet: float3 { 80.5, 50.0, 100.5 },
        velocity: 0.0, yaw: 0.0, pitch: 0.0, grounded: false };
    w.flying = true;
    let tick_speed = FLY_SPEED * STEP;
    let rise_speed = FLY_VERTICAL_SPEED * STEP;
    let start_feet = w.game.player.feet;
    fly_step(w, float2 { 1.0, 0.0 }, false, false);
    assert(abs(w.game.player.feet.x - (start_feet.x + tick_speed)) < 0.0001 &&
           abs(w.game.player.feet.y - start_feet.y) < 0.0001 &&
           abs(w.game.player.feet.z - start_feet.z) < 0.0001);
    fly_step(w, float2 { -1.0, 0.0 }, false, false);
    assert(abs(w.game.player.feet.x - start_feet.x) < 0.0001);
    fly_step(w, float2 { 0.0, 1.0 }, false, false);
    assert(abs(w.game.player.feet.z - (start_feet.z - tick_speed)) < 0.0001);
    fly_step(w, float2 { 0.0, -1.0 }, false, false);
    assert(abs(w.game.player.feet.z - start_feet.z) < 0.0001);
    fly_step(w, float2_0, true, false);
    assert(abs(w.game.player.feet.y - (start_feet.y + rise_speed)) < 0.0001);
    fly_step(w, float2_0, false, true);
    assert(abs(w.game.player.feet.y - start_feet.y) < 0.0001);
    fly_step(w, float2_0, true, true);
    assert(abs(w.game.player.feet.y - start_feet.y) < 0.0001);
    assert(w.game.player.velocity == 0.0 && !w.game.player.grounded);

    w.game.player.feet = float3 { 80.5, FLY_MAX_Y, 80.5 };
    for i in 240 { fly_step(w, float2_0, true, false); }
    assert(w.game.player.feet.y == FLY_MAX_Y);
    w.game.player.feet = float3 { WIDTH - RADIUS + 0.5, 50.0, DEPTH - RADIUS + 0.5 };
    fly_step(w, float2_0, false, false);
    assert(w.game.player.feet.x == WIDTH - RADIUS &&
           w.game.player.feet.z == DEPTH - RADIUS);
    w.game.player.feet = float3 { 80.5, 1.2, 80.5 };
    for i in 120 { fly_step(w, float2_0, false, true); }
    assert(w.game.player.feet.y >= 1.0 && w.game.player.feet.y <= 1.2 &&
           !blocked(w, w.game.player.feet));

    w.game.player = Player {
        feet: float3 { 89.5, 50.0, 80.5 },
        velocity: 0.0, yaw: 0.0, pitch: 0.0, grounded: false };
    for y in 50..52 {
        for z in 79..82 { put(w, cell(90, y, z), STONE); }
    }
    for i in 240 { fly_step(w, float2 { 1.0, 0.0 }, false, false); }
    assert(w.game.player.feet.x <= 90.0 - RADIUS + 0.001);
    assert(w.game.player.feet.x > 89.5 && !blocked(w, w.game.player.feet));
    w.game.player = Player {
        feet: float3 { 70.5, 50.0, 70.5 },
        velocity: 0.0, yaw: 0.0, pitch: 0.0, grounded: false };
    for z in 69..72 {
        for x in 69..72 { put(w, cell(x, 52, z), STONE); }
    }
    for i in 120 { fly_step(w, float2_0, true, false); }
    assert(w.game.player.feet.y + BODY_HEIGHT <= 52.0 + 0.001);
    assert(w.game.player.feet.y > 50.0 && !blocked(w, w.game.player.feet));
    // Already-blocked poses can still move out instead of sticking.
    w.game.player.feet = float3 { 90.5, 50.5, 80.5 };
    assert(blocked(w, w.game.player.feet));
    for i in 30 { fly_step(w, float2_0, true, false); }
    assert(w.game.player.feet.y > 52.0 && !blocked(w, w.game.player.feet));

    // Water mesh vertices carry the contiguous water-column depth.
    for y in 2..6 { put(w, cell(5, y, 5), WATER); }
    assert(water_depth(w, cell(5, 5, 5)) == 4);
    assert(water_depth(w, cell(5, 4, 5)) == 3);
    assert(water_depth(w, cell(5, 2, 5)) == 1);

    w.game.selected = 100;
    assert(!valid_save(w.game, w.blocks));
    print("mini minecraft: terrain, ray, mining, crafting, placement, movement, daylight and saves passed");
}

// --- the program: input, simulation, mesh updates, and drawing ---------------

fn init_renderer(r: Renderer&) {
    r.atlas = make_atlas();
    r.sampler = gfx::sampler(gfx::NEAREST, gfx::CLAMP);
    r.world_pipeline = gfx::pipeline(embed_shader("vert", world_vertex),
        embed_shader("frag", scene_uniform, world_fragment),
        gfx::PipelineDesc { cull: gfx::CULL_BACK, depth_test: true, depth_write: true });
    r.water_pipeline = gfx::pipeline(embed_shader("vert", world_vertex),
        embed_shader("frag", scene_uniform, water_fragment),
        gfx::PipelineDesc { cull: gfx::CULL_NONE, depth_test: true, depth_write: false,
                            blend: gfx::BLEND_ALPHA });
    r.sky_pipeline = gfx::pipeline(embed_shader("vert", sky_vertex), embed_shader("frag", sky_fragment));
    var hud_desc = gfx::PipelineDesc { blend: gfx::BLEND_ALPHA };
    hud_desc.formats[2] = gfx::VERTEX_UBYTE4_NORM;
    r.hud_pipeline = gfx::pipeline(embed_shader("vert", hud_vertex),
                                   embed_shader("frag", hud_fragment), hud_desc);
    if r.sampler.id == 0 || r.world_pipeline.id == 0 || r.water_pipeline.id == 0 ||
       r.sky_pipeline.id == 0 || r.hud_pipeline.id == 0 {
        abort(str("renderer: ", gfx::error()));
    }
    r.chunks = [ChunkMesh { .. }; CHUNKS_X * CHUNKS_Z];
    r.hud_buffer = gfx::Buffer { 0 };
    // This small fixed array sets the buffer's capacity once. Each frame
    // uploads only the live fragments; the GPU buffer is reused throughout.
    let empty_debris: Vertex[MAX_DEBRIS * 6] = [Vertex { .. }; MAX_DEBRIS * 6];
    r.debris_buffer = gfx::vertex_buffer(bytes_of(empty_debris));
    if r.debris_buffer.id == 0 { abort(str("fragment buffer: ", gfx::error())); }
    let empty_turtles: Vertex[MAX_TURTLE_VERTICES] = [Vertex { .. }; MAX_TURTLE_VERTICES];
    r.turtle_buffer = gfx::vertex_buffer(bytes_of(empty_turtles));
    if r.turtle_buffer.id == 0 { abort(str("turtle buffer: ", gfx::error())); }
}

fn inspect_game(s: Session&) -> FrameState {
    FrameState {
        frame: s.play.drawn,
        pose: Pose {
            x:        s.world.game.player.feet.x,
            y:        s.world.game.player.feet.y,
            z:        s.world.game.player.feet.z,
            yaw:      s.world.game.player.yaw,
            pitch:    s.world.game.player.pitch,
            velocity: s.world.game.player.velocity,
        },
        selected: s.world.game.selected,
        tool:     s.world.game.tool,
        progress: s.play.progress,
        flags: FrameFlags {
            running:  s.running,
            grounded: s.world.game.player.grounded,
            crafting: s.play.crafting,
            paused:   s.play.paused,
            help:     s.play.help,
        },
    }
}

fn open_game(s: Session&, seed: u32, frames: i64, pause_on_blur: bool) -> bool {
    s.world = World { .. };
    s.renderer = Renderer { .. };
    s.play = Play { .. };
    s.opened = false;
    s.running = false;
    s.frame_limit = frames;
    s.pause_on_blur = pause_on_blur;
    guard gfx::open("Goose: mini Minecraft", 1280, 800, gfx::WINDOW_RESIZABLE) else {
        write_stderr(str("gfx: ", gfx::error(), "\n"));
        return false;
    }
    init_renderer(s.renderer);
    generate(s.world, seed);
    rebuild_dirty(s.world, s.renderer);
    s.play.paused = if s.pause_on_blur { !gfx::focused() } else { false };
    s.play.help = true;
    s.running = true;
    s.opened = true;
    if !s.play.paused && gfx::focused() && !gfx::set_mouse_relative(true) {
        say(s.world, "MOUSE CAPTURE FAILED - USE ARROW KEYS TO LOOK");
    }
    true
}

fn finish_frame_sequence(s: Session&) {
    if s.frame_limit > 0 {
        let saved = gfx::screenshot("mini_minecraft.png");
        print("drew ", s.play.drawn, " frames; saved mini_minecraft.png: ", saved);
    }
    s.running = false;
}

fn step_game(s: Session&, c: Controls) -> FrameState {
    if !s.opened || !s.running { return inspect_game(s); }
    if !gfx::frame() {
        finish_frame_sequence(s);
        return inspect_game(s);
    }
    let pixels = gfx::screen_size();
    let keys: const u8[:][SLOTS] = ["1", "2", "3", "4", "5", "6", "7", "8"];
    if pixels.x <= 0 || pixels.y <= 0 {
        s.play.paused = true;
        s.play.crafting = false;
        s.play.progress = 0.0;
        s.play.accumulator = 0.0;
        gfx::set_mouse_relative(false);
        return inspect_game(s);
    }
    let scale = max(0.5, min<f32>(pixels.x / 960.0, pixels.y / 600.0));
    let screen = float2 { pixels.x / scale, pixels.y / scale };
    let mouse = if c.pointer_active {
        float2 { c.pointer_x, c.pointer_y } / float2 { scale, scale }
    } else {
        gfx::mouse_pos() / float2 { scale, scale }
    };
    let left_down = gfx::mouse_down(gfx::MOUSE_LEFT) || c.mouse_left_down;
    let left_pressed = gfx::mouse_pressed(gfx::MOUSE_LEFT) || c.mouse_left_pressed;
    let right_down = gfx::mouse_down(gfx::MOUSE_RIGHT) || c.mouse_right_down;
    let right_pressed = gfx::mouse_pressed(gfx::MOUSE_RIGHT) || c.mouse_right_pressed;
    let middle_pressed = gfx::mouse_pressed(gfx::MOUSE_MIDDLE) || c.mouse_middle_pressed;
    let frame_time = gfx::delta_time() as f32;
    if frame_time > 0.0 {
        let instant = 1.0 / frame_time;
        s.play.fps = if s.play.fps <= 0.0 { instant }
                     else { s.play.fps + (instant - s.play.fps) * 0.1 };
    }
    let dt: f32 = if s.frame_limit > 0 { 1.0 / 60.0 } else { min(gfx::delta_time(), 0.05) as f32 };
    s.world.message_time = max(0.0, s.world.message_time - dt);
    let was_playing = !s.play.paused && !s.play.crafting;
    let was_crafting = s.play.crafting;
    // A loss followed by a gain in the same frame must still pause.
    // gfx clears held input and releases capture on every focus loss.
    var lost_focus = s.pause_on_blur && !gfx::focused();
    var gained_focus = false;
    for event in gfx::events() {
        if event.kind == gfx::EVENT_FOCUS_LOST && s.pause_on_blur { lost_focus = true; }
        if event.kind == gfx::EVENT_FOCUS_GAINED { gained_focus = true; }
    }
    if lost_focus {
        s.play.paused = true;
        s.play.crafting = false;
    } else {
        if gfx::key_pressed("H") || c.help_pressed { s.play.help = !s.play.help; }
        if gfx::key_pressed("Escape") || c.pause_pressed {
            if s.play.crafting { s.play.crafting = false; } else { s.play.paused = !s.play.paused; }
        } else if s.play.paused && left_pressed { s.play.paused = false; }
        else if (gfx::key_pressed("C") || c.craft_pressed) && !s.play.paused {
            s.play.crafting = !s.play.crafting;
        }
        if gfx::key_pressed("F5") || c.save_pressed { save_game(s.world); }
        if gfx::key_pressed("F9") || c.load_pressed {
            load_game(s.world);
            s.play.progress = 0.0;
            s.play.accumulator = 0.0;
        }
    }
    let playing = !s.play.paused && !s.play.crafting;
    if playing != was_playing {
        // The default visible cursor returns in menus. Changing capture
        // also discards stale motion, so reopening the game cannot jump.
        if !gfx::set_mouse_relative(playing) && playing {
            say(s.world, "MOUSE CAPTURE FAILED - USE ARROW KEYS TO LOOK");
        }
        s.play.wait_for_buttons = true;
    }
    // gfx releases capture on focus loss and does not recapture on gain.
    // When focus loss does not pause the game, restore capture on return.
    if gained_focus && playing && gfx::focused() && !gfx::mouse_relative() {
        if !gfx::set_mouse_relative(true) {
            say(s.world, "MOUSE CAPTURE FAILED - USE ARROW KEYS TO LOOK");
        }
    }
    if !left_down && !right_down {
        s.play.wait_for_buttons = false;
    }

    if s.play.crafting && was_crafting {
        let x = (screen.x - 504.0) * 0.5;
        let y = (screen.y - 300.0) * 0.5 + 78.0;
        for i in 4 {
            let row_y = y + i * 46.0;
            let clicked = left_pressed && mouse.x >= x + 16.0 &&
                mouse.x < x + 488.0 && mouse.y >= row_y && mouse.y < row_y + 40.0;
            if clicked || gfx::key_pressed(keys[i]) || c.slot == i + 1 {
                craft_batches(s.world, i, gfx::key_down("Left Shift") ||
                                               gfx::key_down("Right Shift") || c.run);
            }
        }
    }
    if playing && was_playing {
        s.play.elapsed += dt;
        advance_time(s.world, dt);
        animate_debris(s.world, dt);
        update_turtles(s.world, dt);
        if gfx::key_pressed("F") || c.fly_pressed {
            toggle_flying(s.world);
        }
        for i in SLOTS {
            if gfx::key_pressed(keys[i]) || c.slot == i + 1 {
                s.world.game.selected = i as i32;
            }
        }
        let wheel = gfx::mouse_wheel() + c.wheel;
        if wheel != 0.0 {
            let step = if wheel > 0.0 { -1 } else { 1 };
            s.world.game.selected = ((s.world.game.selected + step + SLOTS) % SLOTS) as i32;
        }
        if gfx::mouse_relative() {
            let delta = gfx::mouse_delta();
            s.world.game.player.yaw += delta.x * 0.003;
            s.world.game.player.pitch -= delta.y * 0.003;
        }
        s.world.game.player.yaw += c.look_dx * 0.003;
        s.world.game.player.pitch -= c.look_dy * 0.003;
        if gfx::key_down("Left") || c.look_left { s.world.game.player.yaw -= dt * 1.8; }
        if gfx::key_down("Right") || c.look_right { s.world.game.player.yaw += dt * 1.8; }
        if gfx::key_down("Up") || c.look_up { s.world.game.player.pitch += dt * 1.5; }
        if gfx::key_down("Down") || c.look_down { s.world.game.player.pitch -= dt * 1.5; }
        s.world.game.player.pitch = clamp(s.world.game.player.pitch, -1.5, 1.5);
        s.world.game.player.yaw = (s.world.game.player.yaw + PI) % TAU - PI;

        var direction = float2_0;
        if gfx::key_down("W") || c.w { direction.y += 1.0; }
        if gfx::key_down("S") || c.s { direction.y -= 1.0; }
        if gfx::key_down("D") || c.d { direction.x += 1.0; }
        if gfx::key_down("A") || c.a { direction.x -= 1.0; }
        s.play.accumulator += dt;
        let jump = gfx::key_down("Space") || c.jump;
        let descend = gfx::key_down("Left Shift") ||
                      gfx::key_down("Right Shift") || c.run;
        let sneak = gfx::key_down("Left Ctrl") || gfx::key_down("Right Ctrl") || c.sneak;
        while s.play.accumulator >= STEP {
            if s.world.flying {
                fly_step(s.world, direction, jump, descend);
            } else {
                walk(s.world, direction, jump, gfx::key_down("Left Shift") || c.run, sneak);
            }
            s.play.accumulator -= STEP;
        }
    } else { s.play.accumulator = 0.0; }

    var hit = ray(s.world, eye(s.world), forward(s.world), 6.0);
    if playing && was_playing && !s.play.wait_for_buttons {
        if middle_pressed { pick_material(s.world, hit); }
        if hit.found && left_down {
            if hit.at != s.play.mining_at { s.play.progress = 0.0; s.play.mining_at = hit.at; }
            let seconds = mining_seconds(s.world, block_at(s.world, hit.at));
            if seconds > 0.0 { s.play.progress += dt / seconds; } else { s.play.progress = 0.0; }
            if s.play.progress >= 1.0 {
                mine(s.world, hit.at);
                s.play.progress = 0.0;
                hit = ray(s.world, eye(s.world), forward(s.world), 6.0);
            }
        } else { s.play.progress = 0.0; s.play.mining_at = cell(-1, -1, -1); }
        // Edges include a press and release between frames. Held input
        // repeats slowly enough to build a wall without emptying a stack.
        s.play.place_delay = max(0.0, s.play.place_delay - dt);
        if gfx::key_pressed("E") || c.e_pressed || right_pressed ||
           (s.play.place_delay == 0.0 && (gfx::key_down("E") || c.e_down || right_down)) {
            place(s.world, hit);
            s.play.place_delay = 0.22;
            hit = ray(s.world, eye(s.world), forward(s.world), 6.0);
        }
    } else { s.play.progress = 0.0; s.play.place_delay = 0.0; }
    rebuild_dirty(s.world, s.renderer);

    var hud_vertices: HudVertex[>..] = [];
    hud(s, hud_vertices, screen, hit, s.play.progress, s.play.crafting, s.play.paused, s.play.help);
    let hud_bytes = bytes_of(hud_vertices);
    if s.renderer.hud_buffer.id == 0 || gfx::buffer_size(s.renderer.hud_buffer) < hud_bytes.len {
        if s.renderer.hud_buffer.id != 0 { gfx::release(s.renderer.hud_buffer); }
        s.renderer.hud_buffer = gfx::buffer(gfx::BUFFER_VERTEX, hud_bytes.len * 2, hud_bytes);
        if s.renderer.hud_buffer.id == 0 { abort(str("HUD buffer: ", gfx::error())); }
    } else if !gfx::update_buffer(s.renderer.hud_buffer, hud_bytes) {
        abort(str("HUD upload: ", gfx::error()));
    }

    let ahead = forward(s.world);
    let right = normalize(cross(ahead, float3 { 0.0, 1.0, 0.0 }));
    let up = cross(right, ahead);
    let fragments = debris_vertices(s.world, right, up);
    if fragments.len > 0 && !gfx::update_buffer(s.renderer.debris_buffer, bytes_of(fragments)) {
        abort(str("fragment upload: ", gfx::error()));
    }
    let turtle_mesh = turtle_vertices(s.world);
    if turtle_mesh.len > 0 && !gfx::update_buffer(s.renderer.turtle_buffer, bytes_of(turtle_mesh)) {
        abort(str("turtle upload: ", gfx::error()));
    }
    let aspect = pixels.x as f32 / pixels.y;
    let view = gfx::look_at(eye(s.world), eye(s.world) + ahead, float3 { 0.0, 1.0, 0.0 });
    let view_proj = gfx::mul(gfx::perspective(1.15, aspect, 0.05, 500.0), view);
    let underwater = block_at(s.world, floor_cell(eye(s.world))) == WATER;
    let sky_color = horizon(s.world);
    let haze = if underwater { float4 { 0.08, 0.28, 0.38, 1.0 } }
               else { float4 { sky_color.x, sky_color.y, sky_color.z, 0.0 } };
    let sun_dir = sun_direction(s.world);
    let sun = float4 { sun_dir.x, sun_dir.y, sun_dir.z, daylight(s.world) };
    let target = if hit.found && !s.play.crafting && !s.play.paused {
        float4 { hit.at.x, hit.at.y, hit.at.z, s.play.progress }
    } else { float4 { 0.0, 0.0, 0.0, -1.0 } };
    let camera = eye(s.world);
    let scene = Scene { view_proj, float4 { camera.x, camera.y, camera.z, s.play.elapsed },
                        target, s.world.lamps, haze, sun };
    let lens = tan(1.15 as f32 * 0.5);
    let sky = Sky {
        float4 { ahead.x / lens, ahead.y / lens, ahead.z / lens, 0.0 },
        float4 { right.x, right.y, right.z, 0.0 },
        float4 { up.x, up.y, up.z, 0.0 },
        float4 { aspect, s.play.elapsed, if underwater { 1.0 } else { 0.0 }, 0.0 }, sun, haze };

    gfx::begin_screen(haze);
    gfx::bind(s.renderer.sky_pipeline);
    gfx::uniforms(gfx::FRAGMENT, 0, sky);
    gfx::draw(3);
    gfx::bind(s.renderer.world_pipeline);
    gfx::bind_texture(gfx::FRAGMENT, 0, s.renderer.atlas, s.renderer.sampler);
    gfx::uniforms(gfx::VERTEX, 0, view_proj);
    gfx::uniforms(gfx::FRAGMENT, 0, scene);
    for m in s.renderer.chunks {
        if m.count == 0 { continue; }
        gfx::bind_vertex_buffer(m.vertices);
        gfx::bind_index_buffer(m.indices, 4);
        gfx::draw_indexed(m.count);
    }
    if fragments.len > 0 {
        gfx::bind_vertex_buffer(s.renderer.debris_buffer);
        gfx::draw(fragments.len);
    }
    if turtle_mesh.len > 0 {
        gfx::bind_vertex_buffer(s.renderer.turtle_buffer);
        gfx::draw(turtle_mesh.len);
    }
    gfx::bind(s.renderer.water_pipeline);
    gfx::bind_texture(gfx::FRAGMENT, 0, s.renderer.atlas, s.renderer.sampler);
    gfx::uniforms(gfx::VERTEX, 0, view_proj);
    gfx::uniforms(gfx::FRAGMENT, 0, scene);
    for m in s.renderer.chunks {
        if m.water_count == 0 { continue; }
        gfx::bind_vertex_buffer(m.water_vertices);
        gfx::bind_index_buffer(m.water_indices, 4);
        gfx::draw_indexed(m.water_count);
    }
    gfx::bind(s.renderer.hud_pipeline);
    gfx::bind_texture(gfx::FRAGMENT, 0, s.renderer.atlas, s.renderer.sampler);
    gfx::bind_vertex_buffer(s.renderer.hud_buffer);
    gfx::uniforms(gfx::VERTEX, 0, float4 { screen.x, screen.y, 0.0, 0.0 });
    gfx::draw(hud_vertices.len);
    gfx::end_pass();
    if gfx::key_pressed("F12") || c.screenshot_pressed {
        if gfx::screenshot("mini_minecraft.png") { say(s.world, "SAVED MINI_MINECRAFT.PNG"); }
        else { say(s.world, "SCREENSHOT FAILED"); }
    }
    s.play.drawn++;
    if s.frame_limit > 0 && s.play.drawn == s.frame_limit {
        finish_frame_sequence(s);
    }
    inspect_game(s)
}

fn close_game(s: Session&) {
    if s.opened {
        gfx::close();
        s.opened = false;
        s.running = false;
    }
}

export "mc_world_volume" fn mc_world_volume() -> i64 {
    return VOLUME;
}

export "mc_session_bytes" fn session_bytes() -> i64 {
    let one: Session[1] = [Session { .. }];
    return bytes_of(one).len;
}

export "mc_open" fn mc_open(s: Session&, seed: u32, frames: i64, pause_on_blur: bool) -> bool {
    return open_game(s, seed, frames, pause_on_blur);
}

export "mc_step" fn mc_step(s: Session&, c: Controls) -> FrameState {
    return step_game(s, c);
}

export "mc_inspect" fn mc_inspect(s: Session&) -> FrameState {
    return inspect_game(s);
}

export "mc_step_ptr" fn mc_step_ptr(s: Session&, c: const Controls&, out: FrameState&) {
    out = step_game(s, c);
}

export "mc_inspect_ptr" fn mc_inspect_ptr(s: Session&, out: FrameState&) {
    out = inspect_game(s);
}

export "mc_world_snapshot" fn mc_world_snapshot(
    s: Session&, out: u8[:], out_revision: i64&) -> i64 {
    return snapshot_blocks(s.world, out, out_revision);
}

export "mc_world_apply" fn mc_world_apply(
    s: Session&, expected_revision: i64,
    xyz: const i32[:], blocks: const u8[:]) -> i64 {
    return apply_world_edits(s.world, expected_revision, xyz, blocks);
}

export "mc_player_fly" fn mc_player_fly(
    s: Session&, x: f32, y: f32, z: f32, yaw: f32, pitch: f32) -> i64 {
    return set_flying_pose(s.world, x, y, z, yaw, pitch);
}

export "mc_player_land" fn mc_player_land(s: Session&) -> i64 {
    return land_player(s.world);
}

export "mc_close" fn mc_close(s: Session&) {
    close_game(s);
}

fn main() {
    var seed: u32 = 2026;
    var frames = -1;
    var test = false;
    let argv = args();
    if argv.len > 1 && argv[1] == "--host" { return; }
    var a = 1;
    while a < argv.len {
        if argv[a] == "--test" { test = true; a++; continue; }
        if a + 1 >= argv.len || (argv[a] != "--seed" && argv[a] != "--frames") {
            write_stderr("usage: mini_minecraft [--seed N] [--frames N] [--test]\n");
            exit(1);
        }
        let n, ok = parse_int(argv[a + 1]);
        if !ok || n < 0 || n > 2147483647 || (argv[a] == "--frames" && n == 0) {
            write_stderr("seed must be 0..2147483647; frames must be 1..2147483647\n");
            exit(1);
        }
        if argv[a] == "--seed" { seed = n as u32; } else { frames = n; }
        a += 2;
    }
    if test {
        var w: World = World { .. };
        gameplay_tests(w);
        if frames < 0 { return; }
    }
    var s: Session = Session { .. };
    if !open_game(s, seed, frames, true) { return; }
    while s.running {
        step_game(s, Controls { .. });
    }
    close_game(s);
}
