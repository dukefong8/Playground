(ns goose.minecraft
  "Jolt wrapper around ../gs/minecraft.goose, a Goose block-world game.

   The game opens through start, or with jolt -m goose.minecraft, which
   runs goose on the calling thread. It must be the only goose lib in
   the process: a second lib aborts the host."
  (:require [jolt.ffi :as ffi]))

(def ^:private default-seed 2026)
(def ^:private max-n 2147483647)

(defn validate
  "Pure: parsed args -> {:ok {:mode :test/:frames/:play :seed :frames}} or {:error msg}."
  [{:keys [test seed frames] :as parsed}]
  (if (:error parsed)
    parsed
    (cond
      (and (some? seed) (or (neg? seed) (> seed max-n))) {:error "seed must be 0..2147483647"}
      (and (some? frames) (or (< frames 1) (> frames max-n))) {:error "frames must be 1..2147483647"}
      test {:ok {:mode :test :seed (or seed default-seed) :frames (or frames -1)}}
      (some? frames) {:ok {:mode :frames :seed (or seed default-seed) :frames frames}}
      :else {:ok {:mode :play :seed (or seed default-seed) :frames -1}})))

(ffi/defcfn goose-init "goose_init" [:int :pointer] :void)
(ffi/defcfn goose-exit "goose_exit" [] :void)
(ffi/defcfn run-game "run_game" [:uint32 :int64] :void)

(defn- parse-int [s]
  (try (Long/parseLong s) (catch Exception _ nil)))

(defn start
  "Loads libminecraft in this process and runs the game on the calling
   thread, which becomes the goose owner: init, blocking window, exit.
   Requiring this namespace loads nothing; only an explicit open! call
   binds the lib. It must be the only goose lib in the process: a second
   lib aborts the host. Validates through validate, so a bad seed or
   frame count throws ex-info with no side effects. Returns nil."
  [{:keys [seed frames] :as opts}]
  (let [v (validate {:test false :seed seed :frames frames})]
    (when (:error v)
      (throw (ex-info (str "invalid game opts: " (:error v))
                      {:error :invalid-opts :opts opts})))
    (let [{ok-seed :seed ok-frames :frames} (:ok v)]
      (ffi/load-library {:darwin "../gs/libminecraft.dylib"
                         :linux  "../gs/libminecraft.so"})
      (goose-init 0 ffi/null)
      (try
        (run-game ok-seed ok-frames)
        nil
        (finally
          (goose-exit))))))

(defn -main
  "jolt -m goose.minecraft [--seed S] [--frames N]: opens the game in
   this process. Frames -1 (the default) plays until the window closes."
  [& args]
  (try
    (let [[seed frames]
          (loop [args (vec args) seed nil frames nil]
            (if (empty? args)
              [seed frames]
              (let [[a b & more] args]
                (cond (= a "--seed") (recur more (parse-int b) frames)
                      (= a "--frames") (recur more seed (parse-int b))
                      :else (throw (ex-info (str "unknown flag: " a)
                                            {:error :unknown-flag}))))))]
      (start {:seed seed :frames frames})
      (System/exit 0))
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*] (println (ex-message e)))
      (System/exit 1))))

;; (start {:seed 10 :frames 10})
