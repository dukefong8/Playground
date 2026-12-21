(ns goose.minecraft.repl
  "Run the block-world game with clj-reload and an nREPL server.

   start! must run on the main thread: it starts an nREPL server on a
   background thread, writes the port to a file for `bb repl --connect`,
   and runs the game frame loop on this thread. The nREPL REPL is served
   from worker threads, so it stays responsive while the game runs.

   (state) returns the latest FrameState and (running?) reports whether the
   frame loop is active. Hot reload watches source files in both this process
   and the game loop.

   For manual frame-driven control without nREPL, use
   goose.minecraft/open-session together with watch! and step!, or call run!
   directly. That call blocks the calling thread."
  (:refer-clojure :exclude [run!])
  (:require [babashka.filewatcher :as fw]
            [babashka.nrepl.server :as nrepl]
            [clj-reload.core :as rr]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(defonce ^:private watcher (atom nil))
(defonce ^:private live-session (atom nil))
(defonce ^:private latest-state (atom nil))
(defonce ^:private latest-error (atom nil))
(defonce ^:private active? (atom false))
(defonce ^:private main-tasks (LinkedBlockingQueue.))
(defonce ^:private held-controls (atom nil))
(defonce ^:private pending-controls (atom nil))

(def ^:private held-control-fields
  [:w :a :s :d :jump :run :sneak
   :look-left :look-right :look-up :look-down :e-down
   :pointer-x :pointer-y :pointer-active
   :mouse-left-down :mouse-right-down :mouse-middle-down])

(defn- normalize-controls*
  []
  (requiring-resolve 'goose.minecraft/normalize-controls))

(defn hold!
  "Set the persistent Clojure controls applied on every frame. Accepts nil,
   held-key tokens like #{:w :shift}, or a controls map. Only held fields
   persist: movement, jump/run/sneak, arrow look, E held, pointer and
   mouse-button down states. Use send! for one-shot actions, mouse look
   deltas, wheel, slot selection, and mouse pressed edges. Returns nil."
  [controls]
  (let [normalize (normalize-controls*)
        normalized (normalize controls)
        default (normalize nil)]
    (reset! held-controls
            (merge default (select-keys normalized held-control-fields))))
  nil)

(defn send!
  "Send one-frame Clojure controls applied to the next game frame only,
   merged over any held controls. Accepts the same shapes as hold!. Typical
   uses are pressed actions like {:pressed #{:h :c :escape :3}}, mouse
   deltas/wheel like {:mouse {:dx 100.0 :dy -40.0}} or {:mouse {:wheel 1.0}},
   and mouse button pressed edges. Returns nil."
  [controls]
  (let [normalize (normalize-controls*)
        normalized (normalize controls)
        default (normalize nil)
        delta (into {} (remove (fn [[k v]] (= v (get default k))) normalized))]
    (swap! pending-controls #(merge % delta)))
  nil)

(defn- default-controls []
  ((normalize-controls*) nil))

(defn- main-thread?
  []
  (= "main" (.getName (Thread/currentThread))))

(defn- execute-main-task! [[result f]]
  (deliver result
           (try
             {:value (f)}
             (catch Throwable t
               {:error t}))))

(defn- drain-main-tasks!
  []
  (loop []
    (when-let [task (.poll main-tasks)]
      (execute-main-task! task)
      (recur))))

(defn run-on-main!
  "Run thunk f on the process main thread and return its value. If already on
   the main thread, runs f immediately; otherwise queues it for the running
   game loop or serve-tasks! main loop. The caller receives any exception."
  [f]
  (if (main-thread?)
    (f)
    (let [result (promise)]
      (.put main-tasks [result f])
      (let [{:keys [value error]} (deref result)]
        (if error
          (throw error)
          value)))))

(defn watching?
  "True when a source watcher is active in this process."
  []
  (some? @watcher))

(defn running?
  "True while the frame loop in this process is running."
  []
  @active?)

(defn session
  "The active Session record owned by the game loop, or nil. Safe to read
   from nREPL for inspection; native Session calls still require the main
   thread."
  []
  @live-session)

(defn state
  "The latest FrameState map observed by the frame loop, or nil."
  []
  @latest-state)

(defn last-error
  "The last error thrown by a game step that the loop recovered from, or nil
   after a successful step."
  []
  @latest-error)

(defn- reload-config
  [dirs output]
  {:dirs (vec dirs)
   :no-reload '#{goose.minecraft.runtime goose.minecraft.repl}
   :no-unload '#{goose.minecraft}
   :output output})

;; clj-reload auto-inits without our protections; re-init at load time so the
;; scan baseline predates edits and reload! works before watch!.
(defonce ^:private reload-configured
  (do (rr/init (reload-config ["src"] :quieter)) true))

(defn- describe-error
  "Message for t, falling back to its class because clj-reload's parse errors
   throw a bare NullPointerException with no message."
  [t]
  (or (ex-message t) (str (class t))))

(defn reload!
  "Reload changed namespaces in this process now with clj-reload."
  []
  (try
    (rr/reload)
    (catch Throwable t
      (if (some? (ex-message t))
        (throw t)
        (throw (ex-info "clj-reload failed to reload changed namespaces (see parse error above)"
                        {:error :reload-failed}
                        t))))))

(defn stop-watch!
  "Stop this process's source watcher, if any. Returns nil."
  []
  (when-let [w @watcher]
    (reset! watcher nil)
    (fw/close w))
  nil)

(defn watch!
  "Initialize clj-reload and watch dirs for .clj/.cljc changes. dirs defaults
   to [\"src\"]. goose.minecraft is reloaded on top of its live namespace so a
   running frame loop keeps its namespace/vars across reloads.
   goose.minecraft.runtime and this namespace stay loaded so an active
   session survives reloads. Note: vars deleted from a reloaded namespace
   are not removed (loaded on top) - they persist until restart."
  [{:keys [dirs output]
    :or {dirs ["src"] output :quieter}}]
  (stop-watch!)
  (let [dirs (vec dirs)]
    (rr/init (reload-config dirs output))
    (let [ready (promise)
          failure (atom nil)
          w (fw/watch
             dirs
             (fn [event]
               (case (:type event)
                 :ready (deliver ready :ready)
                 :error (if (realized? ready)
                          (binding [*out* *err*]
                            (println "file watcher error:"
                                     (or (some-> event :error ex-message)
                                         (pr-str event))))
                          (do (reset! failure event)
                              (deliver ready :error)))
                 (when (and (realized? ready)
                            (nil? @failure)
                            (#{:add :change :unlink} (:type event)))
                   (let [path (str (:path event))]
                     (when (or (str/ends-with? path ".clj")
                               (str/ends-with? path ".cljc"))
                       (try
                         (rr/reload)
                         (catch Throwable t
                           (binding [*out* *err*]
                             (println "clj-reload failed:" (describe-error t))))))))))
             {:recursive true
              :delay-ms 50
              :await-write-finish {:stability-threshold 100
                                   :poll-interval 20}})
          status (deref ready 5000 ::timeout)]
      (cond
        (= :ready status)
        (do (reset! watcher w) w)

        (= :error status)
        (let [event @failure]
          (try (fw/close w) (catch Throwable _ nil))
          (throw (ex-info (str "file watcher failed: "
                               (or (some-> event :error ex-message)
                                   (pr-str event)))
                          {:error :watcher-error :event event})))

        :else
        (do
          (try (fw/close w) (catch Throwable _ nil))
          (throw (ex-info "file watcher did not become ready within 5000ms"
                          {:error :watcher-timeout})))))))

(defn- unrecoverable?
  [t]
  (or (instance? Error t)
      (instance? InterruptedException t)
      (= :wrong-thread (:error (ex-data t)))))

(defn- report-step-error!
  "Log t once per distinct class/message until the next successful frame."
  [reported t]
  (let [key [(class t) (ex-message t)]]
    (when-not (contains? @reported key)
      (swap! reported conj key)
      (binding [*out* *err*]
        (println "minecraft step! failed (continuing):" (describe-error t)
                 (if-let [d (ex-data t)] (pr-str d) ""))
        (let [pw (java.io.PrintWriter. *err*)]
          (.printStackTrace t pw)
          (.flush pw))))))

(defn stop!
  "Stop the running frame loop by closing its session on the main thread.
   Returns nil."
  []
  (run-on-main!
   (fn []
     (when-let [s @live-session]
       ((requiring-resolve 'goose.minecraft/close-session!) s))))
  nil)

(defn run!
  "Open a session with goose.minecraft/open-session, enable clj-reload, and
   run the frame loop on this thread until the window closes, :frames is
   reached, stop! closes the session, or evaluation is interrupted. A
   permanent step! failure (closed session, wrong thread) also ends the loop.
   Keeps (state) updated each frame and (running?) true while looping.
   Returns the final FrameState."
  [opts]
  (let [dirs (vec (or (:reload-dirs opts) ["src"]))
        output (or (:reload-output opts) :quieter)
        open (requiring-resolve 'goose.minecraft/open-session)
        close! (requiring-resolve 'goose.minecraft/close-session!)
        session (open (dissoc opts :reload-dirs :reload-output))]
    (reset! live-session session)
    (reset! latest-state nil)
    (try
      (watch! {:dirs dirs :output output})
      (reset! held-controls (default-controls))
      (reset! pending-controls nil)
      (reset! active? true)
      (let [reported (atom #{})]
        (loop []
          (drain-main-tasks!)
          ;; Resolve step! each frame so reloaded code runs immediately, and
          ;; keep looping if step! throws so a fixed save resumes without
          ;; losing the session/watcher/nREPL.
          (let [result (try
                         (let [step! (requiring-resolve 'goose.minecraft/step!)
                               pending @pending-controls
                               controls (merge (or @held-controls (default-controls))
                                               pending)
                               current (step! session controls)]
                           (when pending
                             (compare-and-set! pending-controls pending nil))
                           (reset! reported #{})
                           (reset! latest-error nil)
                           (reset! latest-state current)
                           current)
                         (catch Throwable t
                           (when (unrecoverable? t)
                             (throw t))
                           (if (= :closed-session (:error (ex-data t)))
                             ::closed
                             (do
                               (reset! latest-error t)
                               (report-step-error! reported t)
                               (Thread/sleep 50)
                               ::step-failed))))]
            (cond
              (identical? result ::step-failed) (recur)
              (identical? result ::closed) @latest-state
              (get-in result [:flags :running]) (recur)
              :else result))))
      (finally
        (reset! active? false)
        (try
          (stop-watch!)
          (finally
            (try
              (close! session)
              (finally
                (when (identical? session @live-session)
                  (reset! live-session nil))))))))))

(defn start!
  "Start an nREPL server thread and run the game loop on this thread.
   Options: all goose.minecraft/open-session options plus :reload-dirs
   (default [\"src\"]), :reload-output (default :quieter), :nrepl-port
   (default 0 for an ephemeral port), and :nrepl-port-file (default
   \".nrepl-port\"; nil or false to skip writing the port file).

   Must be called on the main thread because the graphics window requires
   it. Stop a running game with stop!. Returns the final FrameState after
   the game stops and the nREPL server is stopped."
  [opts]
  (when-not (= "main" (.getName (Thread/currentThread)))
    (throw (ex-info
            (str "start! must run on the main thread; run `bb nrepl-server` "
                 "and connect with `bb repl --connect`")
            {:error :wrong-thread})))
  (let [port (or (:nrepl-port opts) 0)
        port-file (:nrepl-port-file opts ".nrepl-port")
        server (nrepl/start-server! {:port port})]
    (try
      (when port-file
        (spit (str port-file) (str (:port server))))
      (run! (dissoc opts :nrepl-port :nrepl-port-file))
      (finally
        (when port-file
          (try
            (.delete (java.io.File. (str port-file)))
            (catch Throwable _ nil)))
        (nrepl/stop-server! server)))))

(defn serve-tasks!
  "Start an nREPL server thread and service run-on-main! tasks on this main
   thread until interrupted. Used for test and automation sessions that need
   graphics calls on the main thread without running the game loop.
   Options: :nrepl-port (default 0), :nrepl-port-file (default \".nrepl-port\")."
  [opts]
  (when-not (main-thread?)
    (throw (ex-info "serve-tasks! must run on the main thread"
                    {:error :wrong-thread})))
  (let [port (or (:nrepl-port opts) 0)
        port-file (if (contains? opts :nrepl-port-file)
                    (:nrepl-port-file opts)
                    ".nrepl-port")
        server (nrepl/start-server! {:port port})]
    (try
      (when port-file
        (spit (str port-file) (str (:port server))))
      (loop []
        (execute-main-task! (.take main-tasks))
        (recur))
      (finally
        (when port-file
          (try
            (.delete (java.io.File. (str port-file)))
            (catch Throwable _ nil)))
        (nrepl/stop-server! server)))))

(defn- parse-int [s]
  (try
    (Long/parseLong s)
    (catch Exception _ nil)))

(defn- require-int [flag s]
  (or (parse-int s)
      (throw (ex-info (str "invalid integer for " flag ": " (pr-str s))
                      {:error :invalid-flag :flag flag :value s}))))

(defn -main
  "bb nrepl-server [addr] [--seed N] [--frames N] [--pause-on-blur]:
   start the game and an nREPL server, write .nrepl-port, and block while
   the game runs. Connect with `bb repl --connect`."
  [& args]
  (try
    (let [opts
          (loop [args (vec args)
                 opts {:nrepl-port 1667 :pause-on-blur? false}]
            (if (empty? args)
              opts
              (let [a (first args)
                    more (subvec args (min 1 (count args)))]
                (cond
                  (= a "--no-game")
                  (recur more (assoc opts :no-game? true))

                  (= a "--pause-on-blur")
                  (recur more (assoc opts :pause-on-blur? true))

                  (or (= a "--seed") (= a "--frames")
                      (= a "--port") (= a "--nrepl-port")
                      (= a "--port-file"))
                  (let [b (first more)]
                    (when (or (nil? b) (str/starts-with? b "--"))
                      (throw (ex-info (str "missing value for " a)
                                      {:error :missing-value})))
                    (recur (subvec more 1)
                           (case a
                             "--seed" (assoc opts :seed (require-int a b))
                             "--frames" (assoc opts :frames (require-int a b))
                             "--port" (assoc opts :nrepl-port (require-int a b))
                             "--nrepl-port" (assoc opts :nrepl-port (require-int a b))
                             "--port-file" (assoc opts :nrepl-port-file b))))

                  (str/starts-with? a "--")
                  (throw (ex-info (str "unknown flag: " a)
                                  {:error :unknown-flag}))

                  :else
                  (recur more
                         (assoc opts
                                :nrepl-port
                                (require-int "port" (last (str/split a #":")))))))))]
      (if (:no-game? opts)
        (serve-tasks! (dissoc opts :no-game?))
        (start! opts))
      (System/exit 0))
    (catch Throwable t
      (binding [*out* *err*]
        (println (or (ex-message t) (str t))))
      (System/exit 1))))
