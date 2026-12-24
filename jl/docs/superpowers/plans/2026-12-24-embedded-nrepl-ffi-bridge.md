# Embedded nREPL and FFI Bridge Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make `jl-minecraft` embed a streaming nREPL server for bot control and remove avoidable per-frame Jolt/Goose FFI overhead.

**Architecture:** Extract a reload-free control loop shared by JIT reload and standalone server entry points; add pointer-based Goose exports and cache normalized controls/struct writes in the Jolt runtime.

**Tech Stack:** Jolt Clojure, Goose, `jolt.ffi`, `jolt.nrepl`, `bb repl --connect`.

**Spec:** `docs/superpowers/specs/2026-12-24-embedded-nrepl-ffi-bridge-design.md`

## Global Constraints

- Preserve PID 25763 and its loaded library.
- Keep `mc_step` and `mc_inspect` exports for compatibility.
- No reload/filewatch dependency in `jl-minecraft`.
- Default embedded server port is 0 with `.nrepl-port` written.

## Review Focus

- `bb repl --connect` sends multiple evals and receives streamed `out` chunks before the eval finishes.
- Controls changing from held to one-shot pending and back to held must still reach Goose on the exact frame.
- Wrong-thread/closed-session checks keep their existing error data.
- The static binary works from a directory without `../gs/libminecraft.dylib`.
- Existing live PID 25763 stays alive while `gs/libminecraft.dylib` is replaced.

## Task 1: Fast runtime bridge

**Files:**
- Modify: `../gs/minecraft.goose`
- Modify: `src/goose/minecraft/runtime.clj`
- Modify: `src/goose/minecraft.clj`
- Test: `test/goose/minecraft_test.clj`

- [ ] Add `mc_step_ptr` and `mc_inspect_ptr` exports taking pointer inputs and writing FrameState through an out reference, keeping existing exports.
- [ ] In runtime, bind pointer exports, cache last controls map identity, skip `ffi/write` when identical, and use pointer calls.
- [ ] Mark canonical controls maps from `normalize-controls` and fast-path them.
- [ ] Rebuild dynamic library atomically, run minecraft tests and bridge microbenchmark.

## Task 2: Shared control and embedded server

**Files:**
- Create: `src/goose/minecraft/control.clj`
- Modify: `src/goose/minecraft/repl.clj`
- Create: `src/goose/minecraft/server.clj`
- Test: `test/goose/minecraft_test.clj`

- [ ] Move atoms/control/loop helpers into `goose.minecraft.control`; keep reload wrappers in `repl.clj`.
- [ ] Implement `server/start!`, `server/serve-tasks!`, and CLI parser with ephemeral nREPL default.
- [ ] Add tests for canonical controls, cached writes, and no-reload server + nREPL evals.

## Task 3: Static binary and end-to-end verification

**Files:**
- Modify: `scripts/build_minecraft_opt.sh`
- Modify: `README.md`
- Modify: `deps.edn`

- [ ] Build `goose.minecraft.server` in `jl-minecraft`.
- [ ] Rebuild and verify with `bb repl --connect` streaming evals and game control.
- [ ] Run full `jolt minecraft-test`, `jolt opt`, and verify PID 25763 remains alive.
