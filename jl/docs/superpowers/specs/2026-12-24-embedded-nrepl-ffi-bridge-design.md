# Embedded nREPL and high-performance Jolt/Goose bridge

## Intent

Let the optimized standalone Minecraft binary (`jl-minecraft`) run with an
embedded nREPL server so an agent bot can connect once with
`bb repl --connect` and stream evals to inspect and control the game. Reduce
per-frame Jolt FFI marshalling overhead without changing Goose gameplay.

## Constraints

- Keep the live tower process PID 25763 untouched.
- Keep the existing Goose C exports (`mc_step`, `mc_inspect`) working.
- `jl-minecraft` remains the optimized standalone binary with
  `gs/minecraft.goose` statically linked.
- Embedded server must not require `jolt.reload` or `filewatch`.
- nREPL evaluates forms in a `--opt` binary built with `jolt.nrepl`; Jolt keeps
  the compiler image when dynamic eval is reachable.
- Default embedded nREPL port is ephemeral (`0`) and written to `.nrepl-port`;
  `--port` and `--port-file` override it. This avoids colliding with the live
  PID 25763 server on port 1667.

## Design

- Extract shared live-game control state and frame-loop logic into
  `goose.minecraft.control`: `hold!`, `send!`, `state`, `session`,
  `last-error`, `running?`, `run-on-main!`, `stop!`, and a loop that supports
  reload or no-reload step resolution.
- `goose.minecraft.repl` keeps its public API and reload/filewatch behavior for
  JIT development by delegating control to `goose.minecraft.control`.
- Add `goose.minecraft.server`, the standalone entry namespace: starts
  `jolt.nrepl/start` with the built-in streaming handler, runs the no-reload
  game loop on the main thread, and supports `--seed`, `--frames`,
  `--pause-on-blur`, `--port`/`--nrepl-port`, and `--port-file`.
- Add pointer-based Goose exports `mc_step_ptr(s, c, out)` and
  `mc_inspect_ptr(s, out)` alongside the existing by-value exports.
- In `goose.minecraft.runtime`, use the pointer exports and cache the last
  controls map identity so unchanged controls are not rewritten to C each
  frame. Mark canonical maps from `normalize-controls` so `goose.minecraft/step!`
  returns marked canonical maps without re-validating all fields every frame.
- Update `scripts/build_minecraft_opt.sh` to build `goose.minecraft.server` into
  `target/release/jl-minecraft`, and update docs.

## Verification

- Existing Minecraft suite (`goose.minecraft-test`), including nREPL/reload
  tests.
- New tests for canonical control fast path, runtime controls caching, and the
  no-reload `goose.minecraft.server` loop with nREPL eval.
- Real `bb repl --connect` session against the rebuilt `jl-minecraft`:
  multiple evals over one connection and streamed output during a running eval.
- Microbenchmark bridge operations and compare game frame throughput with the
  native Goose binary.
