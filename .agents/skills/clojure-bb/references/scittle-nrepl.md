# Browser scittle REPL (sci.nrepl)

Babashka can host a REPL for ClojureScript running in a browser page. Evaluation runs against the live page, its DOM, its state, and its loaded functions. One bb process serves an nREPL port for clients and a WebSocket port for the page.

Scittle runs ClojureScript through `scittle.js` and an `application/x-scittle` script. Confirm the app uses Scittle by looking for `scittle.js`, `application/x-scittle`, or `.cljs` browser scripts.

## Start the server

Start the server with the `bb -Sdeps` command in `SKILL.md`. Keep the process alive with `@(promise)`. `start!` starts the servers on their own threads and returns immediately. Without a blocker, bb exits and closes the ports. A long-lived REPL or task does not need it. `bb -e` does.

- `-Sdeps` merges as the last deps file. Run from a directory with no `bb.edn`, such as `$HOME` or `mktemp -d`, for a project-free server. Otherwise the local `bb.edn` still loads alongside it.
- If the project already depends on `io.github.babashka/sci.nrepl`, call `(browser/start! {...})` from a task or REPL that stays alive.
- A second server on the same ports fails to bind. Use another pair such as 1339 and 1340 when something already holds 3339 and 3340.

## Point the page at it

Scittle loads a page script with an `application/x-scittle` script tag:

```html
<script src="/client.cljs" type="application/x-scittle"></script>
```

Load the port global and the nREPL client in the page `<head>` after the scittle.js tag, with a matching version:

```html
<script>var SCITTLE_NREPL_WEBSOCKET_PORT = 3340;</script>
<script src="https://cdn.jsdelivr.net/npm/scittle@0.8.33/dist/scittle.nrepl.js" type="application/javascript"></script>
```

The client reads the port global when the script executes and connects immediately. Keep the port variable in its own script tag above the client script. No connect function call and no `DOMContentLoaded` handler is needed.

- `SCITTLE_NREPL_WEBSOCKET_HOST` overrides the host. The default is `location.hostname`, which works when the WebSocket server runs on the machine serving the page.
- The client uses `ws://`. An `https://` page blocks the connection as mixed content.

## Evaluate into the page

With a tab open on the page:

```bash
brepl -p 3339 <<'EOF'
(js/console.log "hi from the page")
EOF
```

Fallback: `bb repl --connect 3339` with the same stdin.

The form runs in the page's SCI environment, so it can read the DOM and call functions the page defined:

```clojure
{:title (.-title js/document)
 :items (.. js/document (querySelectorAll ".item") -length)
 :socket-open? (= 1 (.-readyState (.-ws_nrepl js/window)))}
```

- A tab must be open. The nREPL forwards to whichever page is connected.
- With no attached page, evaluation hangs. The client can connect to the nREPL port while the form waits for a page. In automation, run the probe under a timeout: GNU `timeout 5 brepl -p 3339`, or on macOS `perl -e 'alarm 5; exec @ARGV' brepl -p 3339`, with a heredoc on stdin. A timeout means no page is attached, or the page is on a different host than the WebSocket server.
- Restarting bb drops the page socket. Already-open pages may not reconnect on their own. Wait or reload the page, then confirm with a probe such as `{:href js/location.href :title js/document.title}`.
- Reloading the page reconnects the socket. Confirm the page is the intended one. A stale tab keeps the old code.
- Pass the port explicitly when the directory has its own `.nrepl-port` for a different bb nREPL: `brepl -p 3339`. Without it, the client detects that file and connects to the wrong server, where `js/...` fails with `Unable to resolve symbol`.

## Inspect and change the page

Inspect the live page before changing code. Query `js/location.href`, `js/document.title`, `querySelector`, and `querySelectorAll`. Prefer small stepwise probes over one large async script. After each action, read the DOM again and compare the actual state with the expected state. Test behavior through the live DOM, not only by fetching endpoints.

Read DOM state:

```bash
brepl -p 3339 <<'EOF'
{:title js/document.title
 :count (.. js/document (querySelectorAll "#todo-list li") -length)}
EOF
```

Trigger user-visible behavior by driving the real element in the page instead of calling internal functions:

```bash
brepl -p 3339 <<'EOF'
(let [input (.querySelector js/document "#todo-input")
      form (.closest input "form")]
  (set! (.-value input) "alpha")
  (.requestSubmit form))
EOF
```

Attach listeners to the page to debug events:

```bash
brepl -p 3339 <<'EOF'
(.addEventListener js/document.body "htmx:beforeRequest"
  (fn [evt]
    (js/console.log "htmx beforeRequest" (.. evt -detail -pathInfo -requestPath))))
EOF
```

Use `js/setTimeout` or promise chains for async timing, then re-read DOM state.

- Prefer `querySelector` and `querySelectorAll` over assumptions about markup.
- When a one-shot browser script gets flaky, switch to step-by-step probing.
- Normalize rendered text for assertions because controls such as delete buttons can add glyphs.
- Synthetic events may differ from real user interaction for some libraries.
- Browser state can change after HTMX swaps, so stale element references are common.
- Inspect the current HTML first and derive selectors from the live page.

## Load a whole file through stdin

A REPL client's file argument does not reach the page. Pipe the code through stdin instead. This works with every client and reloads an edited file in the live page without restarting the server.

```bash
bb repl --connect 3339 < client.cljs
bb repl --connect 3339 <<'EOF'
(js/console.log "just a form")
EOF
```

The text streams to the nREPL and the browser evaluates it as written. The file's `(ns ...)` runs first, then every form in order, including any final render or `console.log`. To check that a file is live, load it and read the page state back.

`bb repl --connect` ignores file arguments and `-e` expressions. Its `-f` flag is read as a filename, and `load-file` is unresolved in browser SCI. Use stdin instead.

`bb repl --connect` takes the port alone (`3339` means `127.0.0.1:3339`). It writes the connection banner and prompt to stderr and stdout, so strip the prompt when parsing output.

## Develop a file, not an inline tag

An inline `<script type="application/x-scittle">` works for a prototype but cannot be edited in an editor. Serve the source as a file and load it by URL so the editor buffer and the page use the same source.

Start the file with `(ns client)` so the nREPL session uses that namespace and the REPL can call the file's functions by name.

Serve the file with `babashka.http-server` or the app's own routes. Send `application/x-scittle` and disable caching while iterating so a reload fetches the current file.

## Epupp Chrome extension

Epupp is a Chrome extension that runs Scittle in any page and exposes a live REPL for editors and AI agents.

1. Install Epupp from the Chrome Web Store.
2. Pin Epupp to the toolbar and navigate away from the extension store page.
3. Open DevTools and select the Epupp panel to edit and evaluate userscripts. Use `Save Script` to store a script and the popup Play button to run it.
4. For live REPL use, open the Epupp popup and copy the `browser-nrepl` relay command. Run that command in a terminal, then click Connect in the popup.
5. Connect your editor or nREPL client to the relay port shown in the popup. The default port is 3339.

The `my-epupp-hq` template provides `bb browser-nrepl` and editor configuration for this workflow.

## Gotchas

| Symptom | Cause and fix |
|---|---|
| `Unable to resolve symbol: doseq` (or `map`, `filter`, `vec`, `println`) in a script that looks fine | Scittle evaluates each x-scittle script in the namespace left current by the previous script. An earlier script's `(:refer-clojure :exclude [...])` applies to later scripts. Start every x-scittle file with its own `(ns ...)`. |
| `(.classList el)` or `(.parentElement el)` throws "Function.prototype.apply was called on ..." | In SCI, `.-prop` reads a property and `(.method obj ...)` calls a method. Write `(.-classList el)` and `(.-parentElement el)`. |
| `^:export` on a `defn` does not create a global | `^:export` is Scittle's API, not user code. Export with `(aset js/window "name" f)` and call it qualified. |
| `goog/typeOf` or `goog.object/*` is unresolved | A browser SCI environment has no Closure library. Use plain interop: `js/Object.keys` and `(.-x obj)`. |
| Evals return nothing or hang | No page is connected, including a page that has not reconnected after a bb restart, or the tab is on a different host than the WebSocket server. Reload or wait for the page, and wrap automation probes in a timeout. |

## Resources

- https://babashka.org/scittle/
- https://github.com/babashka/scittle
- https://github.com/PEZ/epupp
- https://github.com/PEZ/my-epupp-hq
- https://chromewebstore.google.com/detail/bfcbpnmgefiblppimmoncoflmcejdbei
