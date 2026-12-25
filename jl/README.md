# Guardrails and Truss on Jolt

This example declares `com.fulcrologic/guardrails` 1.3.4 and
`com.taoensso/truss` 2.5.1 in `deps.edn`, then runs their migrated tests under
Jolt. Guardrails tests come from upstream tag
[`guardrails-1.3.4`](https://github.com/fulcrologic/guardrails/tree/guardrails-1.3.4)
(commit `854ebb1d6eb8a1501f4ba12adf4c1a6718df1a62`).

Run the test suite JIT (the task explicitly enables Guardrails):

```sh
jolt test
```

Expected result: `Ran 146 tests. 933 assertions passed, 0 failures, 0 errors.`
That covers the Guardrails and Truss tests, the `superv.async` and
`partial-cps` integrations this project adds on top of them — see
[superv.async on Jolt](#supervasync-on-jolt) — and the goose export-ABI
suite in `test/goose/export_abi.clj`.

To build the optimized binary without Guardrails, run the opt task
(`GUARDRAILS_ENABLED=false`, `jolt.opt-runner`, `--opt`):

```sh
jolt opt
```

Expected result: `Ran 104 tests. 784 assertions passed, 0 failures, 0 errors.`
Guardrails-specific behavior specs are excluded in this mode, along with the
bootstrap, shim, and dep-loading tests that require Guardrails namespaces —
those sources break Jolt's `--opt` DCE reader, so the opt runner leaves
them out of the compile closure entirely.

Both tasks set `JOLT_AOT_CACHE=0` because Guardrails decides whether to emit
validation code during macro expansion. Jolt 0.8.6's AOT cache can reuse a
namespace compiled with different Guardrails settings, leaving checks disabled
even when `GUARDRAILS_ENABLED=true`. Compiling from source on each test run
ensures the test configuration takes effect without deleting the shared cache.

## Minecraft host session

`src/goose/minecraft.clj`, `goose.minecraft.runtime`,
`goose.minecraft.repl`, and `goose.minecraft.filewatch` are the Jolt port of
the Babashka host-driven Goose session in `../bb/src/goose/minecraft/`. The
game runs on the main thread, the nREPL server on a background thread, and
the frame loop reloads changed namespaces with `jolt.reload`; a small polling
watcher stands in for `babashka.filewatcher`.

```sh
jolt minecraft-lib   # rebuild ../gs/libminecraft.dylib
jolt minecraft-test  # headless suite: 54 tests, 281 assertions
jolt nrepl-server    # run the game with an embedded nREPL server
```

The finite world is 160 x 64 x 160 blocks (100 render chunks). `F` toggles
creative flight in the window; while flying, WASD moves relative to yaw, Space
ascends, Shift descends, and mouse/arrow look, slot selection, mining, and
placing stay active. Manual flight keeps terrain collision and stays inside the
`y <= 192` envelope. Water renders in a separate translucent pass with animated
ripple normals, Fresnel sky reflection, sun glints, lamp glow, and depth-tinted
absorption from the water column. Three animated 3D block turtles patrol the
lake with layered shells, moving heads and tails, and paddling flippers.

`jolt nrepl-server` supports `--no-game`, `--seed N`, `--frames N`,
`--pause-on-blur`, `--port N`, `--nrepl-port N`, and `--port-file PATH`.
The Jolt FFI lays out the `Controls` (52 bytes) and `FrameState` (56 bytes)
structs as natural layouts matching the packed `gs/minecraft.h` ABI, and
passes by-value structs as pointers with a leading destination pointer for
struct results. The runtime stays out of reloads so an active native session
survives wrapper edits. `goose.minecraft.runtime` owns the native session
handle; nREPL code uses `goose.minecraft.control`, `world`, and `player`
instead of reaching for a session accessor.

### World and player APIs

`goose.minecraft.world` provides immutable snapshots and revision-guarded
atomic batch edits, while `goose.minecraft.player` provides pose observation
and explicit flight mode. Both submit work to the game loop's owner thread
through `goose.minecraft.control/run-on-main!`.

```clojure
(require '[goose.minecraft.world :as world]
         '[goose.minecraft.player :as player])

(let [snap (world/snapshot)
      new-rev (world/apply-edits! (:revision snap)
                 [{:x 12 :y 6 :z 12 :block :stone}])]
  (println new-rev (world/block-at (world/snapshot) 12 6 12)))
;; => 1 :stone

(player/fly! {:x 80.5 :y 60.0 :z 80.5 :yaw 0.0 :pitch -0.2})
(player/pose) ; => latest observed FrameState pose, y is 60.0 while flying
(player/land!)
```

`world/snapshot` returns the block byte array (1,638,400 bytes, sized from the
native world volume) with its revision; `world/block-at`, `world/surface-y`,
and `world/region` read it without touching Goose. `world/apply-edits!`
validates edits against the expected revision and fails atomically with
`:stale-world`, `:world-out-of-bounds`, `:invalid-block`, `:bedrock-floor`,
`:lamp-limit`, `:player-blocked`, `:too-many-edits`, or `:malformed-edits`.
`player/fly!` places the player in flight mode within the `y <= 192` envelope
until `player/land!`; it throws `:invalid-pose` for NaN or out-of-envelope
poses. Saves use the existing `GSM2` format with the expanded grid; old
`80 x 40 x 80` `GSM2` and clockless `GSM1` saves load centered into the new
world with the player shifted by `(40, 0, 40)`.

Build the optimized standalone game binary with `gs/minecraft.goose`
statically linked and an embedded streaming nREPL server (no hot reload):

```sh
jolt minecraft-opt
./target/release/jl-minecraft --seed 123 --frames 120  # or no args to play
bb repl --connect                                      # from the launch dir
```

`minecraft-opt` builds `target/native/libminecraft_goose.a` from
`../gs/minecraft.goose` plus the Goose gfx static archives, then builds
`goose.minecraft.server` with `--opt`. The resulting
`target/release/jl-minecraft` does not load `../gs/libminecraft.dylib` at
runtime; its native symbols are linked into the binary via `:jolt/native`
static specs. The embedded server binds an ephemeral port by default and
writes it to `.nrepl-port`; pass `--port N` or `--port-file PATH` to
override. Evals control the game through `goose.minecraft.server/hold!`,
`send!`, `state`, `world`, and `player`; unlike `jolt nrepl-server`, it has
no file watcher or `jolt.reload` support.

## Profiling the async backends

`jolt bench` builds an optimized binary with `--opt` and runs it, so the
numbers it reports are the compiled ones. The two tasks above are unrelated:
`bench` profiles Jolt's two go-block backends — `:thread` (the default) and
`:fiber` — with [tufte](https://github.com/taoensso/tufte). The selector is
`clojure.core.async/*go-backend*`, defined natively by Jolt and read at **spawn**
time, so binding it around a workload covers every go block that workload
spawns, including ones inside functions it calls. `thread`/`io-thread` fix their
carrier at the call site and ignore the var, so they are out of scope.

```sh
jolt bench
```

Defaults are `200` go-blocks × `50` park cycles, `5` reps, `10` loops. Jolt's
`:tasks` do **not** forward extra CLI args — `jolt bench 100 50 3` silently
runs the defaults, and rebuilds first. To vary the workload, build once and
invoke the binary directly, which takes the numbers as ordinary arguments:

```sh
jolt -A:test build -m jolt.bench-runner -o target/release/jl-bench --opt
./target/release/jl-bench 100 50 3 5   # [n k reps loops]
./target/release/jl-bench --b-only     # microbenchmark layer only
```

Three layers, printed in this order:

- **(b) microbenchmark** — `n` go-blocks each doing `k` put/take cycles on a
  buffer-1 channel, `reps` times per backend, compared by tufte's clock total.
  This is the headline number: at the defaults the fiber backend finishes
  several times faster than `:thread` — runs on this machine have landed
  between ~4.6x and ~5.6x, so read it as an order of magnitude, not a
  constant. The gap also inverts for very small workloads, where per-go-block
  setup is not yet amortized.
- **(c) what parks and what pins** — `20` processes each sleeping the same
  `20 ms`, timed as one batch, across four cells: fiber/park, fiber/pin,
  fiber/thread, and thread. Parking releases the carrier, so a pinning workload
  serializes across carriers and takes proportionally longer.
- **(a) per-test** — each `deftest` of the backend-agnostic suites
  (`jolt.superv-async-test`, `jolt.superv-cps-test`,
  `jolt.partial-cps-core-async-test`) run under both backends, `loops` times,
  reported as a median — the first loop of each test pays warmup, and a mean
  would fold that outlier into every row.

`bench` is **observational, not a gate**. Its `-main` always exits `0` and never
inspects `clojure.test` counters, so layer (a) will happily run a failing test
without failing the run. `jolt opt` is the gate.

Layer (a) enumerates test vars at run time, so its rows follow whatever is on
disk — editing one of those three suites changes the table without changing the
harness.

## Enabling Guardrails

Current Jolt does not accept JVM-style `-Dguardrails.enabled=true` on its
command line. It has no JVM, and its documented `-J` compatibility option is
[accepted but ignored](https://github.com/jolt-lang/jolt/blob/1462939ebdef86c7a68aad2cd2986a5738f405f8/jolt-core/jolt/main.clj#L773-L774).
Jolt does implement `System/getProperty` and `System/setProperty`, so
`bootstrap.clj` sets `guardrails.enabled` before requiring any Guardrails
namespace. Guardrails is disabled by default; enable it with
`GUARDRAILS_ENABLED`:

```sh
jolt test
```

An unset, empty, or `false` value clears the property. Guardrails treats
every other property value as enabled; `production` is its explicit opt-in
value for production ClojureScript builds.

## superv.async on Jolt

`superv.async` comes from Clojars (`org.replikativ/superv.async`) and runs on
Jolt unmodified — no project-local shim and no `:jolt/replaces`. The published
jar carries sources only, so the library's own suite does not ride along on the
test path: `jolt test` covers the integration this project adds, which is the
half that needs checking here.

What lets it run is two pieces of upstream `core.async`'s surface that Jolt did
not ship, now implemented in its stdlib instead of worked around per project:

- **`alt!` / `alt!!`**, upstream's macros over the `alts!` / `alts!!` Jolt
  already had. `superv.async` :refers both.
- **`clojure.core.async.impl.protocols`**, carrying `ReadPort`. `superv.async`
  reaches it by `(:import (clojure.core.async.impl.protocols ReadPort))` and by
  `(satisfies? clojure.core.async.impl.protocols/ReadPort ch)`, and Jolt's
  channels are native, so both questions needed answering for a value that has
  no deftype behind it.

A bare `(require 'clojure.core.async)` installs both — the overlay's ns form
requires the protocols namespace, as upstream's does — so nothing has to
remember an ordering. Jolt 0.8.6 and earlier do not have them; this needs a Jolt
release that ships the core.async work (0.8.27 is the version verified here).

`test/jolt/superv_async_test.clj` adds 20 tests and 47 assertions for the parts
of the public API that the library's own suite never reaches — the blocking
twins, the callback ops, the exception-tracking protocol, the supervisor
constructors, and the channel plumbing (`tap`, `sub`, `engulf`, `debounce>>`).
That file is deliberately portable so the same one runs on a JVM, which is the
point of it: a case that passes there and fails here is a port divergence, and
one that fails on both is an upstream bug. Run it against the oracle (from this
directory) with:

```sh
clojure -Sdeps \
  '{:deps {org.replikativ/superv.async {:mvn/version "0.3.56"}} :paths ["test"]}' -M \
  -e "(require 'jolt.superv-async-test) (clojure.test/run-tests 'jolt.superv-async-test)"
```

Both report `Ran 20 tests containing 47 assertions. 0 failures, 0 errors.`

## Compatibility layer

Guardrails depends on Clojure 1.12.5, so `deps.edn` explicitly supplies that
release's `spec.alpha` 0.5.238 and `core.specs.alpha` 0.4.74 artifacts. This
follows Jolt's source-based [Maven dependency model](https://jolt-lang.net/docs/building-and-deps.html#whats-supported).
fulcro-spec is test-only (`:aliases :test :extra-deps`) and excludes its older
transitive Guardrails and Malli copies; Malli 0.20.1 is pinned directly to
match Guardrails 1.3.4. The project requires Jolt 0.8.2 or newer, which natively
implements the three-argument `ns-resolve` used by Guardrails.

Jolt 0.8.6 no longer enables the `:bb` reader feature by default, so
`deps.edn` explicitly opts in with `:jolt/features [:bb]`. This lets
fulcro-spec use its Babashka-compatible branches, avoiding its JVM-only
`cljs.test` dependency.

Two project-local shims run before the upstream namespaces that need them:

- fulcro-spec 3.2.10's generated `Throwable` class token is converted back to a
  fully-qualified symbol before Jolt analyzes `=throws=>` assertions. This one
  runs before the upstream test namespaces load.
- `src/jolt/taoensso.clj` (ns `jolt.taoensso`, required for effect by
  `jolt.bench-runner` and `jolt.taoensso-test`) covers the host surface tufte's
  dependency chain needs and Jolt does not model. tufte keeps its per-thread
  profiling state in a `java.util.Stack`, and `Stack` subclasses `Vector`, which
  Jolt models no more than it models `Stack`, so the first `profiled` form dies
  with `No matching ctor found for class java.util.Stack`. Since the value is
  only pushed, popped, and asked whether it is empty — all LIFO — the shim
  registers the ctor onto Jolt's builtin `ArrayDeque` and adds the `empty`
  method that deque lacks, through the public `__register-class-ctor!` and
  `jolt.host/extend-class!` seams. A second half registers the four
  `java.text.DecimalFormat`/`DecimalFormatSymbols` members that `encore`'s
  number formatter needs for `tufte/format-pstats`; it honours the US
  configuration Jolt's formatter is fixed to and raises on any other, so a table
  is never silently formatted wrong. **That half is currently unexercised** —
  the profiler renders its own tables rather than calling `format-pstats`, and
  tufte's upstream suite is not vendored into this project.

The seven files under `test/com/fulcrologic/guardrails` and Truss's upstream
`test/taoensso/truss_tests.cljc` are copied unchanged (apart from the
documented Jolt branches in the Truss file). Jolt's
[time provider](https://jolt-lang.net/docs/api/time.html)
supplies `DateTimeFormatter` for the test dependency graph.

Guardrails' separate `src/test-clj-kondo` suite is not a runtime-library test
and is not included: clj-kondo reaches Cheshire/Jackson's JVM-only
`JsonFactory`, which is outside Jolt's documented pure-CLJ/CLJC dependency
boundary.
