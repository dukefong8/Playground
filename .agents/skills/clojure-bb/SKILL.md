---
name: clojure-bb
description: "Write idiomatic Babashka (bb) scripts, modules and bb.edn tasks. Covers task conventions (thin wrappers, report/strict pairs, offline gates, exit codes), babashka.fs, babashka.process, babashka.cli, babashka.http-client, REPL-loadable scripts, and browser ClojureScript with Scittle. Use whenever: writing or editing a bb script or module, adding or changing a bb.edn task, editing .clj files in a directory that has bb.edn or scripts/, automating a build/dev/release workflow with bb, working with application/x-scittle or client.cljs, installing or using Epupp Chrome extension userscripts, or inspecting and changing a live browser page through a Scittle or sci.nrepl REPL."
---

# Babashka (bb)

Babashka is a fast-starting Clojure interpreter for scripting, powered by SCI. It includes the Clojure macro system and differs from Clojure in the libraries, classes, and standard functions available. Use the REPL to check what exists: `(resolve 'foo)` or `(doc foo)`.

This skill covers project conventions for bb code and the invariants behind them. Check API signatures in the REPL.

## Principles

- Keep pure functions at the core and side effects at the edges.
- Define functions before use.
- Do not shadow built-in names such as `count`, `name`, `filter`, or `run!`.
- Prefer Babashka built-in namespaces over shelling out. Use `babashka.fs` instead of `rm`, `cp`, or `find`; `babashka.http-client` instead of `curl` or `wget`; and `babashka.http-server` instead of `python -m http.server`.

## REPL workflow

Before writing or planning Babashka code, get a live bb REPL and verify behavior there.

Use `brepl` for evaluation and `bb repl --connect` as the fallback. Use `clojure -M:attach` only for an interactive JVM REPL when requested. For non-interactive evaluation, send a quoted heredoc on stdin. Do not use `-e`, positional expressions, or `(load-file ...)` wrappers. One invocation evaluates one heredoc and exits.

```bash
bb nrepl-server 7888 &
brepl <<'EOF'
(require '[babashka.fs :as fs] :reload)
(fs/glob "." "**.clj")
EOF
```

`brepl` returns exit code 2 for evaluation errors and 1 for argument or connection failures. Check stdout and stderr.

To load an existing file as-is, use `brepl -f <file>`. It sends `load-file`, so the file must exist at that path on the server. Prefer absolute paths. If a file has unbalanced delimiters, preview a repair with `brepl balance <file> --dry-run`, review the diff, then run it without `--dry-run`.

Session state does not survive between one-shot invocations. Each `brepl` heredoc and each `bb repl --connect` heredoc clones a fresh session. Loaded namespaces, `def`s, and namespace aliases persist on the server, but `in-ns`, dynamic `binding`, `*1`, and `*e` do not. Put forms that share session state in one invocation or one interactive session.

If no REPL is available, say so, continue with the task, and treat API assumptions as unverified. Prefer code whose correctness you can check end to end.

## Writing modules

A module called by a task has three requirements.

1. It is REPL-loadable. Keep top-level I/O, `System/exit`, and side-effecting `def`s out of the namespace. Put behavior in functions.
2. Side effects sit at the edges. Gather input, transform it in pure functions, then perform the destructive action from a plan. The plan is the dry run.
3. Destructive work is previewable. The task can show what it will delete or write before it acts.

When a module also runs as a standalone command, keep REPL-loadability with the `*file*` gate:

```clojure
(ns my-script
  (:require [babashka.fs :as fs]))

(defn main! [args] (println "Running with" args))

(when (= *file* (System/getProperty "babashka.file"))
  (main! *command-line-args*))
```

Test destructive code against a temp tree (`fs/with-temp-dir`) rather than real data. Do not call `System/exit` inside lifecycle wrappers. Return the exit code, clean up, then exit once.

## Running commands

| Need | Use |
|---|---|
| Run a command, inherit I/O, fail on error | `(p/shell "cmd" "arg1" "arg2")` |
| Capture output for parsing | `(p/shell {:out :string} "cmd")` |
| Run a long-running background process | `(p/process ["cmd" "args"])` |
| Suppress the throw on a non-zero exit | `(p/shell {:continue true} "cmd")` |

`shell` inherits I/O and throws on a non-zero exit. `process` returns immediately and captures output into buffers.

- `:continue true` handles a non-zero exit but not a missing executable. A missing binary still throws `java.io.IOException`. Check with `fs/which` before shelling out.
- `shell` does not accept an argv vector. Use varargs or `(apply p/shell opts argv)`.
- Only the first string argument to `shell` is tokenized. Pass each argument as a separate string.

## CLI argument parsing

`babashka.cli` has two behaviors that affect callers.

- `parse-opts` ignores bare positional arguments. Use `parse-args` to get `{:opts {...} :args [...]}`.
- Without `:restrict`, unknown flags are ignored and the task runs with defaults. Use `cli/parse-opts args {:restrict true}` for destructive or gating tasks. Add `:restrict-args true` to reject stray positional arguments.

`cli/parse-opts` coerces values by default, `:coerce []` collects repeated flags, and `cli/format-opts` renders help from a flat spec. See [One CLI spec per module](#one-cli-spec-per-module).

## bb.edn tasks

Tasks are the project's CLI. Write the task file as an interface: a reader should run `bb tasks`, read the list, and find what they need without opening `bb.edn`.

### bb.edn is read as EDN, not Clojure

Task bodies are data until Babashka evaluates them. The EDN reader rejects Clojure literals such as `#"..."`, `@a`, and `#(...)`. Use `re-pattern`, `deref`, and `(fn [x] ...)` in both `:task` and `:init` bodies.

### Namespaces must arrive before analysis

A task body is analyzed as a whole before it runs. A `require` inside `:task` is too late and fails with `Unable to resolve symbol`. Put namespaces in `:requires` at the top of the `:tasks` map, or require them in `:init` when you also need `def` or `defn`.

```clojure
{:tasks
 {:requires ([babashka.fs :as fs])
  build {:doc "Check that the build directory exists"
         :task (println (fs/exists? "."))}}}
```

`:paths` only adds a directory to the classpath. It does not load namespaces, so a task calling `my-module/fn` still needs a `require` in `:init` or `:requires`.

### Task listing and grouping

`bb tasks` lists tasks in `bb.edn` order. It aligns the doc column to the widest task name. The `:doc` string is the only help text, so write it for someone who has opened the project and include argument syntax, for example `"Demo reel: every example N seconds each (default 15): bb run-all [secs]"`.

Group related tasks with `group:action` names such as `lsp:format` or `hooks:install`. Keep the groups in the same order in a comment at the top of the task map.

`:init` does not run for `bb tasks`, so the listing stays fast and dependency-free.

### Thin wrapper, module holds logic

```text
bb.edn                          scripts/*.clj
  :paths ["scripts"]              (ns my-module (:require ...))
  :init (require '[my-module])    (defn start! [opts] ...)
  my-task                         pure helpers first,
    {:doc "..."                   side effects at the edge
     :task (my-module/start! ...)}
```

The `:task` body should read as wiring. Put validation, branching, error handling, and shared logic in a module. A task body past about three lines belongs in a module.

Use the project's existing source root. A project using `src/` should put the module in `src/my_module.clj` without adding `scripts/` to `:paths`.

```clojure
;; scripts/my_module.clj
(defn- validate-args [opts]
  (let [errors (cond-> []
                 (not (:port opts)) (conj "Missing --port")
                 (not (fs/exists? (:dir opts "."))) (conj "Directory not found"))]
    {:valid? (empty? errors) :errors errors :config (merge {:port 8080} opts)}))

(defn start! [opts]
  (let [{:keys [valid? errors config]} (validate-args opts)]
    (if valid?
      (p/shell "my-server" "--port" (str (:port config)))
      (do (doseq [e errors]
            (binding [*out* *err*] (println "Error:" e)))
          (System/exit 1)))))
```

### `:init` for shared helpers

`:init` runs in a fresh process before every task invocation, but not for `bb tasks`. Use it to load modules, resolve external commands, and define helpers shared across tasks. Keep it silent because anything on stdout appears in every task's output.

```clojure
{:paths ["scripts"]
 :tasks
 {:init (do
          (require '[babashka.fs :as fs]
                   '[clojure.string :as str]
                   '[my-registry :as reg])
          (def kondo-dep "{:deps {clj-kondo/clj-kondo {:mvn/version \"2025.02.20\"}}}")
          (defn kondo-argv []
            (if (fs/which "clj-kondo")
              ["clj-kondo"]
              ["clojure" "-Sdeps" kondo-dep "-M" "-m" "clj-kondo.main"])))
  lint {:doc "Run clj-kondo over src"
        :task (run-kondo (kondo-argv) false)}}}
```

`bb tasks` succeeds without evaluating `:init` or `:requires`, so a task file can list tasks while loading a missing namespace. Run the task to verify it.

For alias-only access, put `:requires` at the top of the `:tasks` map, not at the top level of `bb.edn`. Use `:init` when you also need `def` or `defn`.

### Report-only and strict pairs

Run one check under two policies. The default task reports findings and always exits 0. A `:strict` twin exits non-zero for CI and hooks. The second name keeps the first name as its stem so the relationship appears in `bb tasks`.

```clojure
lint        {:doc "Run clj-kondo over src (report only, always exits 0); CI gates with: bb lint:strict"
             :task (run-kondo false)}
lint:strict {:doc "Run clj-kondo over src and exit non-zero when findings exist"
             :task (run-kondo true)}
```

Name the twin and the exit-code promise in `:doc`. A task that claims it always exits 0 must keep that promise in every branch, including when the tool is missing.

There are two distinct pairings:

| Pair | What differs | Naming |
|---|---|---|
| Mutation and dry run | One writes, one does not | `lsp:format` and `lsp:format-check` |
| Report-only and gating | Both read, only one fails | `lint` and `lint:strict` |

### Exit codes

The exit code makes tasks composable in hooks, CI, and `&&` chains.

- A task's return value is discarded. `{:task 3}` exits 0. Use `(System/exit code)` or `throw (ex-info "..." {:babashka/exit code})`.
- Propagate the tool's real exit code with `(System/exit (:exit res))`. Do not replace it with a hand-rolled table.
- Call `(p/shell {:continue true} ...)` before inspecting `:exit`. Without `:continue true`, `shell` throws on a non-zero exit.
- Do not call `System/exit` inside a cleanup wrapper. Return the code and exit after cleanup.

### Arguments: parse or forward, not both

When you own the CLI, parse with a spec:

```clojure
my-task {:task (my/start! (cli/parse-opts *command-line-args*
                                         {:coerce {:port :int} :alias {:p :port}}))}
```

When a wrapped tool owns the CLI, forward `*command-line-args*` verbatim:

```clojure
render {:task (let [{:keys [exit]} (apply shell {:continue true}
                                           "my-tool" "render"
                                           "--manifest" "scripts/manifest.edn"
                                           *command-line-args*)]
                 (System/exit exit))}
```

Forwarding keeps the wrapped tool's `--help` accurate and avoids maintaining a second option list. Pass configuration to a subprocess through the environment when it is an implementation detail: `(shell {:extra-env {"MY_TOOL_TIMEOUT_MS" ms}} ...)`.

- Put operands first and forwarded arguments last. Greedy flags consume what follows, so `tool --disable A B file.md` gives `file.md` to `--disable`.
- `bb my-task --fix -- file.md` passes `("--fix" "--" "file.md")`. Drop a leading `--` before forwarding to the tool.
- Test the pass-through with an input known to fail, not only with `--help`.

### One CLI spec per module

Define the CLI spec in the module and let `bb.edn` reference it:

```clojure
;; scripts/my_module.clj
(def cli-spec
  {:download {:coerce :string :desc "Download a ref"}
   :use      {:coerce :string :desc "Switch to a ref"}
   :status   {:coerce :boolean :alias :s}})

(defn exec! [opts] ...)

;; bb.edn
my-task {:doc "Manage versions [--download <ref> | --use <ref> | --status]"
         :task (my-module/exec! (cli/parse-opts *command-line-args* {:spec my-module/cli-spec}))}
```

Use the flat per-option style. `format-opts` generates help only from that form. Keep the `:doc` argument summary in sync with the spec.

### Results an agent can read

When a task produces a large report, write it to a file under `.tmp/` and mention the file in `:doc` and stdout. A human reads the terminal summary and an agent reads the file without re-running the task.

### Resolving external commands

Check `fs/which` before calling an external binary. A pinned local fallback such as `clojure -Sdeps ... -M -m tool.main` is reproducible offline. Do not fetch a tool version from the network at task-run time for a gate, because the verdict changes with the registry and the missing-tool branch never runs. When no route works, print the missing tool and install instructions to stderr and exit 1.

### Offline gates for registration drift

Some project facts must agree across several files: a new example needs a source namespace, a `deps.edn` alias, a `require` in the compile check, and a task. A compile check only loads the namespaces named in its own require list, so a missing registration still passes compilation.

Write a separate gate that reads the registration points as data and compares them. It needs only bb and the files.

```clojure
check:registration
{:doc "Source, deps.edn alias, compile check, and task agree"
 :task (let [probs (reg/problems root reg/examples)]
         (if (seq probs)
           (do (binding [*out* *err*]
                 (doseq [[n what] probs] (println (str "  " n ": " what))))
               (System/exit 1))
           (println (str "registration ok, " (count reg/examples) " examples"))))}
```

- Derive expected values from a source of truth or from the files. Do not hardcode a count.
- Keep each mapping in one file and check everything else against it.
- Compare what each entry points at, not only whether the entry exists.
- Do not maintain an ignore list for the gate. Tighten what counts as an entry instead.
- Gitignore files the gate writes.

If a number matters, derive it or gate it.

### Project-local config directories

A gate gives the same verdict for developers and CI only when both read the same config. Tools that walk up from the working directory pick up ancestor config files and can lint the same bytes differently in two checkouts. Give the project its own config directory.

For clj-kondo, create `.clj-kondo` before importing dependency configs:

```bash
mkdir -p .clj-kondo
CP=$(clojure -Spath)
clj-kondo --copy-configs --dependencies --lint "$CP"
```

Once `.clj-kondo` exists, clj-kondo keeps its cache there and stops searching parent directories.

### Git hooks

Offer a fast pre-commit hook and a full variant. Print the `git commit --no-verify` escape hatch and ship an uninstall task.

```clojure
hooks:install
{:doc "Install fast pre-commit hook (lint and format dry run)"
 :task (let [hook ".git/hooks/pre-commit"]
         (spit hook (str "#!/bin/bash\n" ...))
         (shell "chmod" "+x" hook)
         (println "pre-commit hook installed")
         (println "Skip once with: git commit --no-verify"))}
```

Long-running and server tasks such as `bb nrepl` block forever. State that in the `:doc`.

### Changing an existing task

Renaming or repointing a task breaks callers, including hooks and scripts. When a destructive task becomes safe by default, make the old name fail with a message that names the new task. Do not let the old name become a silent no-op. Additive changes are safe.

### Output vocabulary

Pick a small set of markers and reuse them: `>` for starting, `ok` and `fail` for outcomes, and `.` for something checked and absent. Write diagnostics to stderr with `(binding [*out* *err*] ...)` so stdout stays parseable.

### Comments carry the why

Use comments for reasons the code cannot show: measured tool behavior, dates, and symptoms. State what changed and what failed.

## Script dependencies

For a script that needs libraries, use a script-adjacent `bb.edn` (bb 1.3.177 and later):

```clojure
;; ~/bin/my-script.clj
;; ~/bin/bb.edn
{:deps {medley/medley {:mvn/version "1.3.0"}}}
```

## Browser scittle REPL (sci.nrepl)

Babashka can host a REPL for ClojureScript running in a browser page. Use it when the code you are working on is the page itself: its DOM, its state, and the functions it has loaded.

```bash
bb -Sdeps '{:deps {io.github.babashka/sci.nrepl {:mvn/version "0.0.2"}}}' \
   -e "(require '[sci.nrepl.browser-server :as b]) (b/start! {:nrepl-port 3339 :websocket-port 3340}) @(promise)"
```

Run this from a directory with no `bb.edn`, such as `$HOME` or a temp directory. `-Sdeps` merges with any `bb.edn` it finds.

Scittle runs ClojureScript in the page through `scittle.js` and an `application/x-scittle` script. The page needs `SCITTLE_NREPL_WEBSOCKET_PORT` and `scittle.nrepl.js` loaded after `scittle.js`.

Then `brepl -p 3339` (fallback `bb repl --connect 3339`) evaluates in the page's SCI environment. Pass the port explicitly. The browser environment and the project's own bb nREPL are different targets, and `js/...` resolves only in the browser environment. Use the same stdin discipline as above. Load files through stdin rather than `-f`.

Use the browser REPL to inspect the live DOM, drive real elements, and debug event timing. Restarting the bb process drops existing page WebSockets. An already-open page may not reconnect on its own, and `brepl` hangs while no page is attached. Wait or reload the page, then probe with a timeout.

Epupp is a Chrome extension that runs Scittle in any page and exposes a live REPL for editors and AI agents. See [references/scittle-nrepl.md](references/scittle-nrepl.md) for the page snippet, Epupp setup, DOM inspection patterns, the file-serving pattern, and SCI interop details.

## Source material

- **Babashka Book**: https://book.babashka.org/ and **Tasks**: https://book.babashka.org/#tasks
- **babashka.fs**: [README](https://github.com/babashka/fs/blob/master/README.md) and [API](https://github.com/babashka/fs/blob/master/API.md)
- **babashka.process**: [README](https://github.com/babashka/process/blob/master/README.md) and [API](https://github.com/babashka/process/blob/master/API.md)
- **babashka.cli**: [README](https://github.com/babashka/cli/blob/main/README.md) and [API](https://github.com/babashka/cli/blob/main/API.md)
- **babashka.http-client**: [README](https://github.com/babashka/http-client/blob/main/README.md) and [API](https://github.com/babashka/http-client/blob/main/API.md)
- **Pods**: [docs](https://github.com/babashka/pods) and [registry](https://github.com/babashka/pod-registry)
- **Examples**: [README](https://github.com/babashka/babashka/blob/master/examples/README.md)
