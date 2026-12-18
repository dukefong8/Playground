(ns goose.minecraft.runtime
  "Stable native/FFI runtime for the Goose block-world game.

   Keep this namespace out of clj-reload reloads: its delays hold the loaded
   library and its active-session atom owns the process-global Goose runtime."
  (:require [babashka.ffi :as ffi]))

(def ^:private controls-layout
  [:struct [[:look-dx :float] [:look-dy :float] [:wheel :float]
            [:pointer-x :float] [:pointer-y :float]
            [:slot :int32]
            [:w :bool] [:a :bool] [:s :bool] [:d :bool]
            [:jump :bool] [:run :bool] [:sneak :bool]
            [:look-left :bool] [:look-right :bool]
            [:look-up :bool] [:look-down :bool]
            [:e-down :bool] [:e-pressed :bool]
            [:help-pressed :bool] [:pause-pressed :bool] [:craft-pressed :bool]
            [:save-pressed :bool] [:load-pressed :bool] [:screenshot-pressed :bool]
            [:pointer-active :bool]
            [:mouse-left-down :bool] [:mouse-left-pressed :bool]
            [:mouse-right-down :bool] [:mouse-right-pressed :bool]
            [:mouse-middle-down :bool] [:mouse-middle-pressed :bool]]])

(def ^:private pose-layout
  [:struct [[:x :float] [:y :float] [:z :float]
            [:yaw :float] [:pitch :float] [:velocity :float]]])

(def ^:private frame-flags-layout
  [:struct [[:running :bool] [:grounded :bool]
            [:crafting :bool] [:paused :bool] [:help :bool]]])

(def ^:private frame-layout
  [:struct [[:frame :int64]
            [:pose pose-layout]
            [:selected :int32]
            [:tool :int32]
            [:progress :float]
            [:flags frame-flags-layout]]])

(def ^:private library
  (delay
    (ffi/load-library {:mac "../gs/libminecraft.dylib"
                       :linux "../gs/libminecraft.so"})))

(def ^:private api
  (delay
    (let [lib @library]
      {:goose-init (ffi/cfn lib "goose_init" [:int :pointer] :void)
       :goose-exit (ffi/cfn lib "goose_exit" [] :void)
       :session-bytes (ffi/cfn lib "mc_session_bytes" [] :int64)
       :open (ffi/cfn lib "mc_open" [:pointer :uint32 :int64 :uint8] :bool)
       :step (ffi/cfn lib "mc_step" [:pointer controls-layout] frame-layout)
       :inspect (ffi/cfn lib "mc_inspect" [:pointer] frame-layout)
       :close (ffi/cfn lib "mc_close" [:pointer] :void)})))

(def ^:private active-session (atom false))

(defrecord Session [arena ptr thread closed?])

(defn- c-argv
  "Write args into arena a as a NULL-terminated char**."
  [a args]
  (let [ptr-size (ffi/sizeof :pointer)
        argv (ffi/alloc a (* (inc (count args)) ptr-size))]
    (doseq [[i s] (map-indexed vector args)]
      (let [bytes (.getBytes (str s) "UTF-8")
            p (ffi/alloc a (inc (count bytes)))]
        (ffi/write-string p (str s))
        (ffi/write argv :pointer p (* i ptr-size))))
    argv))

(defn- ensure-owner! [session]
  (when-not (identical? (:thread session) (Thread/currentThread))
    (throw (ex-info "session used on wrong thread"
                    {:error :wrong-thread}))))

(defn- ensure-open! [session]
  (when @(:closed? session)
    (throw (ex-info "session is closed" {:error :closed-session})))
  (ensure-owner! session)
  session)

(defn open-session
  "Allocate a host-owned Goose session for validated options."
  [{:keys [seed frames pause-on-blur?]}]
  (when-not (compare-and-set! active-session false true)
    (throw (ex-info "a minecraft session is already active"
                    {:error :session-active})))
  (let [arena (atom nil)
        initialized? (atom false)
        exit! (atom nil)]
    (try
      (let [{:keys [goose-init goose-exit session-bytes open]} @api
            a (ffi/confined-arena)]
        (reset! exit! goose-exit)
        (reset! arena a)
        (let [args ["mini_minecraft" "--host"]
              argv (c-argv a args)]
          (goose-init (count args) argv)
          (reset! initialized? true)
          (let [n (session-bytes)
                ptr (ffi/alloc a n)]
            (when-not (open ptr seed frames (if pause-on-blur? 1 0))
              (throw (ex-info "game open failed" {:error :open-failed})))
            (->Session a ptr (Thread/currentThread) (atom false)))))
      (catch Throwable t
        (when @initialized?
          (when-let [exit-fn @exit!]
            (try (exit-fn) (catch Throwable _ nil))))
        (when-let [a @arena]
          (try (.close a) (catch Throwable _ nil)))
        (reset! active-session false)
        (throw t)))))

(defn step!
  "Advance a session by one frame with a canonical Controls map."
  [session controls]
  (let [s (ensure-open! session)]
    ((:step @api) (:ptr s) controls)))

(defn inspect
  "Return the current FrameState map without advancing the session."
  [session]
  ((:inspect @api) (:ptr (ensure-open! session))))

(defn close-session!
  "Release a session. Repeated calls return nil without calling Goose again."
  [session]
  (when-not @(:closed? session)
    (ensure-owner! session)
    (when (compare-and-set! (:closed? session) false true)
      (let [{:keys [close goose-exit]} @api
            ptr (:ptr session)
            arena (:arena session)]
        (try
          (close ptr)
          (finally
            (try
              (goose-exit)
              (finally
                (try
                  (.close arena)
                  (finally
                    (reset! active-session false))))))))))
  nil)
