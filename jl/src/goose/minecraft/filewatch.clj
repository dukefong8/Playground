(ns goose.minecraft.filewatch
  "Small polling watcher for Jolt, which has no OS file-watch library.

   Watches .clj and .cljc files under each directory and invokes on-change
   when a file is added, removed, or changes size or modification time."
  (:require [jolt.fs :as fs]))

(def ^:private poll-ms 50)

(defn- source-snapshot
  [dirs]
  (into {}
        (for [dir dirs
              pattern ["**.clj" "**.cljc"]
              p (fs/glob dir pattern)]
          [(str p)
           [(str (fs/last-modified-time (str p)))
            (fs/size (str p))]])))

(defn- watch-loop!
  [dirs snapshot stopped? on-change]
  (try
    (loop []
      (when-not @stopped?
        (Thread/sleep poll-ms)
        (when-not @stopped?
          (let [next (try
                       (source-snapshot dirs)
                       (catch Throwable t
                         (binding [*out* *err*]
                           (println "file watcher scan failed:"
                                    (or (ex-message t) (str t))))
                         @snapshot))]
            (when (not= next @snapshot)
              (reset! snapshot next)
              (try
                (on-change)
                (catch Throwable t
                  (binding [*out* *err*]
                    (println "reload failed:"
                             (or (ex-message t) (str t)))))))))
        (recur)))
    (catch InterruptedException _ nil)
    (catch Throwable t
      (when-not @stopped?
        (binding [*out* *err*]
          (println "file watcher loop failed:"
                   (or (ex-message t) (str t))))))))

(defn watch
  "Start watching dirs for source changes. Calls (on-change) after a change.
   Throws ex-info when a directory cannot be watched. Returns a handle for
   close."
  [dirs on-change]
  (let [dirs (vec dirs)]
    (doseq [d dirs]
      (when-not (fs/directory? d)
        (throw (ex-info (str "watch dir not found: " d) {:dir d}))))
    (let [snapshot (atom (source-snapshot dirs))
          stopped? (atom false)
          fut (future (watch-loop! dirs snapshot stopped? on-change))]
      {:dirs dirs :stopped? stopped? :future fut})))

(defn close
  "Stop a watcher returned by watch. Returns nil."
  [watcher]
  (when watcher
    (reset! (:stopped? watcher) true)
    (future-cancel (:future watcher)))
  nil)
