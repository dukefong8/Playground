(ns goose.minecraft.server
  "Optimized standalone Minecraft entry with an embedded streaming nREPL server.

   No hot reload/filewatch support: the game loop and nREPL server run on the
   main and background threads respectively, with evals controlling the game
   through goose.minecraft.control."
  (:refer-clojure :exclude [run!])
  (:require [clojure.string :as str]
            [goose.minecraft.control :as control]
            [goose.minecraft.player]
            [goose.minecraft.world]
            [jolt.fs :as fs]
            [jolt.nrepl :as nrepl]))

(def hold! control/hold!)
(def send! control/send!)
(def run-on-main! control/run-on-main!)
(def running? control/running?)
(def state control/state)
(def last-error control/last-error)
(def stop! control/stop!)

(defn- main-thread?
  []
  (= "main" (.getName (Thread/currentThread))))

(defn run!
  "Open a session and run the frame loop on this thread without reload hooks.
   Returns the final FrameState."
  [opts]
  (control/run! (assoc opts :resolve-step? false)))

(defn start!
  "Start an nREPL server and run the game loop on this thread.
   Options: all goose.minecraft/open-session options plus :nrepl-port (default
   0 for an ephemeral port), and :nrepl-port-file (default \".nrepl-port\"; nil
   or false to skip writing the port file). Returns the final FrameState after
   the game stops and the nREPL server is stopped."
  [opts]
  (when-not (main-thread?)
    (throw (ex-info
            (str "start! must run on the main thread; run jl-minecraft and "
                 "connect with an nREPL client")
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
   until interrupted. Options: :nrepl-port (default 0), :nrepl-port-file
   (default \".nrepl-port\")."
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
  "jl-minecraft [addr] [--seed N] [--frames N] [--pause-on-blur]:
   start the game and an embedded nREPL server, write .nrepl-port, and block
   while the game runs. Connect with `bb repl --connect` or another nREPL
   client."
  [& args]
  (try
    (let [opts
          (loop [args (vec args)
                 opts {:nrepl-port 0 :pause-on-blur? false}]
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
