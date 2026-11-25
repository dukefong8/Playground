# goose guard vs oracle — validation against ~/github/goose/

Fix under review: `src/goose/guard.clj` (`claim-lib!`, process-global
first-wins claim, same-path idempotent, different second lib throws
`ex-info :second-goose-lib` before any native call), wired at
`src/mcbot/ffi_defs.clj:15` (claim before `ffi/load-library` at :17) and
`test/goose/export_abi.clj:67` (claim before load at :70).
Incident it prevents: two goose `.dylib`s in one Jolt host, `goose_init`
on lib A, then any lib B export → `goose runtime error: goose_init must
be called before exported functions`, exit 1, nREPL server dead.

## (a) How init state resolves with two libs in one process — NUANCED

Oracle facts:

- Every generated image carries **its own** init flags:
  `static int gs_program_initialized;` (`src/codegen_emit.h:988`) and
  `static GS_TLS int gs_entry_state;` (`src/codegen_emit.h:994`,
  comment :989-993 defines 0/1/2). Own globals struct too
  (`gs_gl = &gs_globals_main`, `codegen_emit.h:1028`).
- `--shared` **implies `--standalone** (`src/main.cpp:803-805`), and
  standalone means "one translation unit holds it all, and everything
  the runtime defines is static" (`src/runtime_inline.h:30-31`). Two
  `--shared` libs therefore do **not** share runtime state either —
  each has private copies of `gs_regions`, queues, globals.
- The "second program" guard people expect —
  `if (gs_regions) gs_panic("a program is already started in this
  process: call its goose_exit first")`
  (`src/runtime_inline.h:3096-3097`, mirrored for the separate-runtime
  build at `src/runtime/runtime_impl.h:1597`) — fires only
  **"where programs share a runtime object"**
  (`docs/goose_spec.md:3558-3560`). Two standalone `.dylib`s don't, so
  this guard is irrelevant to the libmcbot + libexport_abi case.
- The actual failure is simpler and per-image: B's export wrapper reads
  **B's own** `gs_program_initialized`, which is 0 because nothing ever
  initialized B (the host called A's `goose_init` symbol — see below).
  First branch of `gs_export_refused` fires (`codegen_emit.h:1101-1102`).

"First wins" is **host loader semantics, not a goose semantic.** Both
libs export the same global symbols (`goose_init`, `goose_exit`, …);
a by-name bind resolves to whichever image the loader saw first. The
oracle never states first-wins; it only guarantees per-image flags plus
the shared-runtime single-started-program rule. The guard's docstring
("goose_init resolves to the first library loaded") is consistent with
observed behavior but should be attributed to symbol interposition,
not to goose.

Verdict: **nuanced-confirmed.** The crash mechanism the guard assumes
is real, but the oracle model is "independent per-image state," not
"process-global first-wins." The guard's process-global claim is a
sound *host-side* approximation, not a restatement of oracle state.

## (b) The init-guard check and its failure mode — CONFIRMED

- Gate, emitted per export (`src/codegen_emit.h:1109-1114`):
  `if (gs_entry_state != 1) gs_export_refused(…reentrancy msg…)` with
  `gs_entry_state = 2` around the call body and `= 1` on return
  (:1114-1136).
- Refusal dispatch (`src/codegen_emit.h:1100-1107`):
  `!gs_program_initialized` →
  `"goose_init must be called before exported functions"`;
  `!gs_entry_state` → `"exported functions must be called on the thread
  the program started on (goose_init's)"`; else reentrancy panic.
  Literal string matches the incident report byte-for-byte.
- Second primary witness: checked-in generated code
  `hs-ffi/cbits/ffi_lib.c:5825-5831` — identical guard, identical strings.
- Failure mode: `gs_panic` prints `goose runtime error: %s` then
  `gs_end(1)` (`src/runtime_inline.h:1424-1427`); `gs_end` is
  `_Exit(1)` on the first thread (`runtime_inline.h:2050-2061`) —
  **no return, no exception, uncatchable in-process** (contained-worker
  and JIT paths excepted). Test oracle agrees: `test/codegen/export_host.c:14-18`
  calls an export before init; `test/expected/export_host_early.stderr:1`
  holds the exact line; the empty `.aborts` marker file means "nonzero
  exit expected" (`test/run_tests.py:579-588`, documented :7-11).

Verdict: **confirmed.** "Aborts the host, exit 1, uncatchable" and the
exact string are oracle-accurate. Throwing `ex-info` *before any native
call* is the only clean interception point — the oracle offers no
catchable error here.

## (c) Thread-ownership enforcement — CONFIRMED, with one correction

- Spec: "Initialization is idempotent on the initializing thread;
  exported calls and mutable Goose globals are not thread-safe and must
  remain on that thread… In a program that starts threads, a call on a
  thread other than the initializing one is a runtime error too"
  (`docs/goose_spec.md:3535-3543`); same in `docs/reference.md:4220-4223`.
- Mechanism: `gs_entry_state` is `GS_TLS` (`codegen_emit.h:994`), so any
  non-init thread reads 0 → the second `gs_export_refused` branch. The
  `!= 1` gate also refuses re-entrant calls from Goose-called C
  (state 2).
- Correction: the oracle has **no value-vs-heap distinction.** Every
  export, including pure-scalar ones, goes through the identical wrapper
  guard. `export_abi.clj:86-98`'s "value-only vs heap exports" split is
  a probe taxonomy, not an oracle category — off the init thread, even
  `sc_add` aborts. (Related: the probe's fallback regex
  `"must be called on the thread|invalid memory reference"` at
  `export_abi.clj:338` — only the first alternative is the oracle
  string; the second is empirical Jolt/Chez behavior. Fine as a probe,
  not as a spec claim.)

Verdict: **confirmed** (abort off init thread, all exports equally);
drop or re-label the value/heap framing if it implies oracle backing.

## (d) goose_exit, re-init, and exit-then-switch — REFUTES "forever"

The oracle explicitly supports ending one program and starting the
same **or another build** in the same process:

- Codegen comment: "so that `goose_init` can start a program in the
  process again: this one, or another build of it that a host reloads"
  (`src/codegen_emit.h:1030-1035`); `goose_exit` releases regions,
  frees stacks, `gs_qfree`s each queue, clears the flag (:1043-1051).
- Spec: `goose_exit` "releases what `goose_init` set up…, after which
  `goose_init` may start a program in the process again, this one or
  another build of it, as a host that reloads a library does"
  (`docs/goose_spec.md:3550-3560`); same at `docs/reference.md:4225-4227`.
- Idempotence both ways: double `goose_init` is a no-op (spec :3535-3536,
  `codegen_emit.h:1010,1040`); `goose_exit` before init is a no-op
  (spec :3557, `codegen_emit.h:1044`, exercised at
  `test/threads/host_exit.c:16`).
- Exercised by oracle tests: `host_exit.c:17-24` starts/uses/ends the
  program three times, globals and queues fresh each round
  (`test/expected/host_exit*.out`); `host_exit_live` proves the one hard
  constraint — exiting while a worker runs aborts:
  `goose runtime error: goose_exit: a thread program is still running`
  (`test/expected/host_exit_live.stderr:1`, from
  `runtime_inline.h:3970-3976`). Exit must also run on the initializing
  thread (spec :3554-3555).

The guard never releases its claim, so it forbids a sequence the oracle
blesses (exit A → init B). Verdict: **the "one lib per process, forever"
model is stricter than the oracle.** Safe today, but a documented
deviation, not oracle semantics.

## Verdict on the fix

The guard matches the oracle on everything load-bearing: the failure it
prevents is real, uncatchable, and exactly the cited string; claiming
before `load-library` is the correct and only interception point; and
per-process single-ownership is a sound conservative policy given
by-name FFI binding. No changes needed for correctness of the incident
fix. Adjustments to close the gaps:

1. **Add a release path** (e.g. `release-lib!` called alongside the
   owning lib's `goose_exit`, asserting caller-is-owner) so
   exit-then-switch — oracle-supported per (d) — becomes possible. If
   "forever" is deliberate, say so in the docstring as a deviation.
   Caveat: with by-name Jolt bindings, `goose_exit`/`goose_init` also
   resolve to the first lib's symbols, so a true cross-image switch
   additionally needs handle-specific lookup — outside the guard's scope,
   but worth a comment.
2. **Canonicalize the claim key.** `claim-lib!` compares raw path
   strings; the same file via different spellings (relative vs
   absolute, symlinked `gs/`) either spuriously throws or — worse, if a
   second spelling evades the check — lets the abort through. Compare
   canonical absolute paths (and note `lib-for`'s `:darwin`/`:linux`
   keys are per-OS, so a cross-OS string can never collide — fine).
3. **Fix attribution in comments.** `guard.clj:2-4` and
   `export_abi.clj:6-8` phrase first-wins as goose behavior; per (a) it
   is loader symbol interposition over per-image statics. One-line
   reword keeps the next reader from mis-citing the oracle.
4. **Demote the value/heap split** in `export_abi.clj:86-98` to probe
   organization (per (c)); the oracle guards all exports identically.
