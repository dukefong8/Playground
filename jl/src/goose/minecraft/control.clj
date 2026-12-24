(ns goose.minecraft.control
  "Shared live control state and frame loop for the Minecraft host session.

   The frame loop runs on the thread that opened Goose. nREPL evals on other
   threads only update control atoms or submit work with run-on-main!."
  (:refer-clojure :exclude [run!])
  (:require [goose.minecraft :as mc])
  (:import [java.util.concurrent LinkedBlockingQueue]))

(def ^:private max-pending-tasks 64)
(def ^:private max-tasks-per-frame 8)
(def ^:private max-nanos-per-frame 2000000)

(defonce ^:private live-session (atom nil))
(defonce latest-state (atom nil))
(defonce latest-error (atom nil))
(defonce active? (atom false))
(defonce ^:private current-run (atom nil))
(defonce held-controls (atom nil))
(defonce pending-controls (atom nil))

(def ^:private held-control-fields
  [:w :a :s :d :jump :run :sneak
   :look-left :look-right :look-up :look-down :e-down
   :pointer-x :pointer-y :pointer-active
   :mouse-left-down :mouse-right-down :mouse-middle-down])

(defn hold!
  "Set the persistent Clojure controls applied on every frame. Accepts nil,
   held-key tokens like #{:w :shift}, or a controls map. Only held fields
   persist: movement, jump/run/sneak, arrow look, E held, pointer and
   mouse-button down states. Use send! for one-shot actions, mouse look
   deltas, wheel, slot selection, and mouse pressed edges. Returns nil."
  [controls]
  (let [normalized (mc/normalize-controls controls)
        default (mc/normalize-controls nil)]
    (reset! held-controls
            (mc/normalize-controls
             (merge default (select-keys normalized held-control-fields)))))
  nil)

(defn send!
  "Send one-frame Clojure controls applied to the next game frame only,
   merged over any held controls. Accepts the same shapes as hold!. Typical
   uses are pressed actions like {:pressed #{:h :c :escape :3}}, mouse
   deltas/wheel like {:mouse {:dx 100.0 :dy -40.0}} or {:mouse {:wheel 1.0}},
   and mouse button pressed edges. Returns nil."
  [controls]
  (let [normalized (mc/normalize-controls controls)
        default (mc/normalize-controls nil)
        delta (into {} (remove (fn [[k v]] (= v (get default k))) normalized))]
    (swap! pending-controls #(merge % delta)))
  nil)

(defn- start-run!
  []
  (let [run {:owner (Thread/currentThread)
             :queue (LinkedBlockingQueue. max-pending-tasks)
             :closed? (atom false)
             :previous @current-run}]
    (reset! current-run run)
    run))

(defn- fail-task!
  [task error]
  (deliver (:result task) {:error error}))

(defn- close-run!
  [run]
  (when (compare-and-set! (:closed? run) false true)
    (let [error (ex-info "game loop is closed" {:error :session-closed})]
      (loop []
        (when-let [task (.poll (:queue run))]
          (fail-task! task error)
          (recur))))
    (when (identical? run @current-run)
      (reset! current-run (:previous run)))))

(defn- execute-main-task!
  [task]
  (if @(:cancelled? task)
    (fail-task! task (ex-info "task was cancelled" {:error :cancelled}))
    (deliver (:result task)
             (try
               {:value ((:f task))}
               (catch Throwable t
                 {:error t})))))

(defn- drain-main-tasks!
  [run]
  (let [deadline (+ (System/nanoTime) max-nanos-per-frame)]
    (loop [n 0]
      (when (and (< n max-tasks-per-frame)
                 (< (System/nanoTime) deadline)
                 (not @(:closed? run)))
        (when-let [task (.poll (:queue run))]
          (execute-main-task! task)
          (recur (inc n)))))))

(defn run-on-main!
  "Run thunk f on the game loop's owner thread and return its value. If
   already on that thread, runs f immediately; otherwise queues a cancellable
   task for the running game loop or serve-tasks! loop. Throws ex-info with
   :no-main-loop, :session-closed, or :queue-full when the task cannot run."
  [f]
  (let [run @current-run]
    (when-not run
      (throw (ex-info "no active game loop" {:error :no-main-loop})))
    (when @(:closed? run)
      (throw (ex-info "game loop is closed" {:error :session-closed})))
    (if (identical? (:owner run) (Thread/currentThread))
      (f)
      (let [result (promise)
            task {:f f
                  :result result
                  :cancelled? (atom false)}
            queue (:queue run)]
        (when-not (.offer queue task)
          (throw (ex-info "main-thread task queue is full" {:error :queue-full})))
        (when @(:closed? run)
          (try (.remove queue task) (catch Throwable _ nil))
          (throw (ex-info "game loop is closed" {:error :session-closed})))
        (try
          (let [{:keys [value error]} (deref result)]
            (if error
              (throw error)
              value))
          (catch InterruptedException e
            (reset! (:cancelled? task) true)
            (try (.remove queue task) (catch Throwable _ nil))
            (throw e)))))))

(defn serve-tasks!
  "Service run-on-main! tasks on this thread until interrupted. Optional
   :on-start hook runs once the task loop is registered as active."
  ([] (serve-tasks! {}))
  ([{:keys [on-start]}]
   (let [run (start-run!)]
     (try
       (when on-start (on-start))
       (loop []
         (let [task (.take (:queue run))]
           (execute-main-task! task)
           (recur)))
       (catch InterruptedException _ nil)
       (finally
         (close-run! run))))))

(defn running?
  "True while the frame loop in this process is running."
  []
  @active?)

(defn state
  "The latest FrameState map observed by the frame loop, or nil."
  []
  @latest-state)

(defn last-error
  "The last error thrown by a game step that the loop recovered from, or nil
   after a successful step."
  []
  @latest-error)

(defn stop!
  "Stop the running frame loop by closing its session on the main thread.
   Returns nil."
  []
  (try
    (run-on-main!
     (fn []
       (when-let [s @live-session]
         (mc/close-session! s))))
    (catch clojure.lang.ExceptionInfo e
      (when-not (#{:no-main-loop :session-closed} (:error (ex-data e)))
        (throw e))))
  nil)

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
        (println "minecraft step! failed (continuing):"
                 (or (ex-message t) (str (class t)))
                 (if-let [d (ex-data t)] (pr-str d) ""))
        (let [pw (java.io.PrintWriter. *err*)]
          (.printStackTrace t pw)
          (.flush pw))))))

(defn run!
  "Open a session with goose.minecraft/open-session and run the frame loop on
   this thread until the window closes, :frames is reached, stop! closes the
   session, or evaluation is interrupted. Options: goose.minecraft/open-session
   options plus :resolve-step? (resolve goose.minecraft/step! each frame for
   reload; default false), :on-start and :on-stop hooks run around the loop.
   Returns the final FrameState."
  [opts]
  (let [resolve-step? (boolean (:resolve-step? opts))
        open (if resolve-step?
               (requiring-resolve 'goose.minecraft/open-session)
               mc/open-session)
        close! (if resolve-step?
                 (requiring-resolve 'goose.minecraft/close-session!)
                 mc/close-session!)
        on-start (:on-start opts)
        on-stop (:on-stop opts)
        session (open (dissoc opts :reload-dirs :reload-output
                                   :resolve-step? :on-start :on-stop))]
    (reset! live-session session)
    (reset! latest-state nil)
    (let [run (start-run!)]
      (try
        (when on-start (on-start))
        (reset! held-controls (mc/normalize-controls nil))
        (reset! pending-controls nil)
        (reset! active? true)
        (let [reported (atom #{})
              direct-step! mc/step!]
          (loop []
            (drain-main-tasks! run)
            (let [pending (when @pending-controls
                            (let [[old _] (swap-vals! pending-controls (constantly nil))]
                              old))
                  held @held-controls
                  controls (if (seq pending)
                             (mc/normalize-controls
                              (merge (or held (mc/normalize-controls nil)) pending))
                             (or held (mc/normalize-controls nil)))
                  result (try
                           (let [step! (if resolve-step?
                                         (requiring-resolve 'goose.minecraft/step!)
                                         direct-step!)
                                 current (step! session controls)]
                             (reset! reported #{})
                             (reset! latest-error nil)
                             (reset! latest-state current)
                             current)
                           (catch Throwable t
                             ;; Keep one-shot controls for the retry when a
                             ;; recoverable step! error aborts the frame.
                             (when (seq pending)
                               (swap! pending-controls merge pending))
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
          (close-run! run)
          (try
            (when on-stop (on-stop))
            (finally
              (try
                (close! session)
                (finally
                  (when (identical? session @live-session)
                    (reset! live-session nil)))))))))))