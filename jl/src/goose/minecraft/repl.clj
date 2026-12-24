(ns goose.minecraft.repl
  "Run the block-world game with jolt.reload and an nREPL server.

   start! must run on the main thread: it starts an nREPL server on a
   background thread, writes the port to a file for nREPL clients, and runs
   the game frame loop on this thread. The nREPL REPL is served from worker
   threads, so it stays responsive while the game runs.

   (state) returns the latest FrameState and (running?) reports whether the
   frame loop is active. Hot reload watches source files in both this process
   and the game loop.

   For manual frame-driven control without nREPL, use
   goose.minecraft/open-session together with watch! and step!, or call run!
   directly. That call blocks the calling thread."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [goose.minecraft.control :as control]
            [goose.minecraft.filewatch :as fw]
            [jolt.fs :as fs]
            [jolt.nrepl :as nrepl]
            [jolt.reload :as rr]))

(def hold! control/hold!)
(def send! control/send!)
(def run-on-main! control/run-on-main!)
(def running? control/running?)
(def state control/state)
(def last-error control/last-error)
(def stop! control/stop!)

(defonce ^:private watcher (atom nil))

(defn- main-thread?
  []
  (= "main" (.getName (Thread/currentThread))))

(defn watching?
  "True when a source watcher is active in this process."
  []
  (some? @watcher))

(defn- reload-config
  [dirs output]
  {:dirs (vec dirs)
   :no-reload '#{goose.minecraft.runtime goose.minecraft.repl}
   ;; Load every namespace on top of its live state, like jolt watch: an
   ;; unload-then-load window would make concurrent evals see a missing
   ;; namespace while the watcher reloads a file.
   :no-unload (constantly true)
   :output output})

;; jolt.reload auto-inits without our protections; re-init at load time so the
;; scan baseline predates edits and reload! works before watch!.
(defonce ^:private reload-configured
  (do (rr/init (reload-config ["src"] :quieter)) true))

(defn- describe-error
  "Message for t, falling back to its class because reload parse errors
   can carry no message."
  [t]
  (or (ex-message t) (str (class t))))

(defn reload!
  "Reload changed namespaces in this process now with jolt.reload."
  []
  (try
    (rr/reload)
    (catch Throwable t
      (if (some? (ex-message t))
        (throw t)
        (throw (ex-info "reload failed to reload changed namespaces (see parse error above)"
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
  "Initialize jolt.reload and watch dirs for .clj/.cljc changes. dirs defaults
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
    (try
      (let [w (fw/watch dirs
                        (fn []
                          (try
                            (reload!)
                            (catch Throwable t
                              (binding [*out* *err*]
                                (println "clj-reload failed:" (describe-error t)))))))]
        (reset! watcher w)
        w)
      (catch Throwable t
        (reset! watcher nil)
        (throw (ex-info (str "file watcher failed: " (describe-error t))
                        {:error :watcher-error}
                        t))))))

(defn run!
  "Open a session with goose.minecraft/open-session, enable jolt.reload, and
   run the frame loop on this thread until the window closes, :frames is
   reached, stop! closes the session, or evaluation is interrupted. A
   permanent step! failure (closed session, wrong thread) also ends the loop.
   Keeps (state) updated each frame and (running?) true while looping.
   Returns the final FrameState."
  [opts]
  (let [dirs (vec (or (:reload-dirs opts) ["src"]))
        output (or (:reload-output opts) :quieter)
        user-on-start (:on-start opts)
        user-on-stop (:on-stop opts)]
    (control/run!
     (assoc opts
            :resolve-step? true
            :on-start (fn []
                        (watch! {:dirs dirs :output output})
                        (when user-on-start (user-on-start)))
            :on-stop (fn []
                       (try
                         (when user-on-stop (user-on-stop))
                         (finally
                           (stop-watch!))))))))

(defn start!
  "Start an nREPL server and run the game loop on this thread.
   Options: all goose.minecraft/open-session options plus :reload-dirs
   (default [\"src\"]), :reload-output (default :quieter), :nrepl-port
   (default 0 for an ephemeral port), and :nrepl-port-file (default
   \".nrepl-port\"; nil or false to skip writing the port file).

   Must be called on the main thread because the graphics window requires
   it. Stop a running game with stop!. Returns the final FrameState after
   the game stops and the nREPL server is stopped."
  [opts]
  (when-not (main-thread?)
    (throw (ex-info
            (str "start! must run on the main thread; run `jolt nrepl-server` "
                 "or `jolt -m goose.minecraft.repl` and connect with an nREPL client")
            {:error :wrong-thread})))
  (let [port (or (:nrepl-port opts) 0)
        port-file (:nrepl-port-file opts ".nrepl-port")
        write-port? (boolean port-file)
        stop-server (nrepl/start port [] {:port-file nil})
        bound-port (-> stop-server meta :port)
        user-on-start (:on-start opts)
        on-start (fn []
                   (when write-port?
                     (spit (str port-file) (str bound-port)))
                   (when user-on-start (user-on-start)))]
    (try
      (run! (assoc (dissoc opts :nrepl-port :nrepl-port-file)
                   :on-start on-start))
      (finally
        (when write-port?
          (try (fs/delete-if-exists (str port-file))
               (catch Throwable _ nil)))
        (stop-server)))))

(defn serve-tasks!
  "Start an nREPL server and service run-on-main! tasks on this main thread
   until interrupted. Used for test and automation sessions that need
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
        write-port? (boolean port-file)
        stop-server (nrepl/start port [] {:port-file nil})
        bound-port (-> stop-server meta :port)]
    (try
      (control/serve-tasks!
       {:on-start (fn []
                    (when write-port?
                      (spit (str port-file) (str bound-port))))})
      (finally
        (when write-port?
          (try (fs/delete-if-exists (str port-file))
               (catch Throwable _ nil)))
        (stop-server)))))

(defn- parse-int [s]
  (when (string? s)
    (parse-long s)))

(defn- require-int [flag s]
  (or (parse-int s)
      (throw (ex-info (str "invalid integer for " flag ": " (pr-str s))
                      {:error :invalid-flag :flag flag :value s}))))

(defn -main
  "jolt nrepl-server [addr] [--seed N] [--frames N] [--pause-on-blur]:
   start the game and an nREPL server, write .nrepl-port, and block while
   the game runs. Connect with an nREPL client."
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
