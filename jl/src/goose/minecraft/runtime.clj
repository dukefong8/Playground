(ns goose.minecraft.runtime
  "Stable native/FFI runtime for the Goose block-world game.

   Keep this namespace out of reloads: its delay holds the loaded library and
   its active-session atom owns the process-global Goose runtime."
  (:require [jolt.ffi :as ffi]))

(def ^:private library-candidates
  {:darwin "../gs/libminecraft.dylib"
   :linux "../gs/libminecraft.so"})

;; The generated header packs every struct, but the natural Jolt layouts below
;; have the same sizes and field offsets as the packed C structs (52 bytes for
;; Controls, 56 for FrameState, verified by goose.minecraft-test/layout-sizes).
(def ^:private controls-layout
  (ffi/layout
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
             [:mouse-middle-down :bool] [:mouse-middle-pressed :bool]]]))

(def ^:private frame-layout
  (ffi/layout
   [:struct [[:frame :int64]
             [:pose [:struct [[:x :float] [:y :float] [:z :float]
                              [:yaw :float] [:pitch :float] [:velocity :float]]]]
             [:selected :int32]
             [:tool :int32]
             [:progress :float]
             [:flags [:struct [[:running :bool] [:grounded :bool]
                               [:crafting :bool] [:paused :bool] [:help :bool]]]]]]))

(defonce ^:private library
  (delay
    ;; A built binary can link the Goose library statically: its symbols are
    ;; already in the process, so opening the shared library beside the sources
    ;; is neither needed nor wanted. Interpreted runs resolve nothing here and
    ;; load the shared library as before.
    (when-not (ffi/find-symbol "mc_open")
      (try
        (ffi/load-library library-candidates)
        (catch Throwable t
          (throw (ex-info (str "cannot load library: " (or (ex-message t) (str t)))
                          {:library library-candidates}
                          t)))))))

;; jolt.ffi/defcfn resolves each C symbol when it is called, so these bindings
;; can be declared before the library is loaded in open-session.
(ffi/defcfn ^:private goose-init "goose_init" [:int :pointer] :void)
(ffi/defcfn ^:private goose-exit "goose_exit" [] :void)
(ffi/defcfn ^:private session-bytes "mc_session_bytes" [] :int64)
(ffi/defcfn ^:private mc-open "mc_open"
  [:pointer :uint32 :int64 :uint8] :uint8)
;; Pointer/in-out exports avoid marshalling the packed structs by value
;; through Chez on every frame. The controls buffer is written only when the
;; canonical controls map changes.
(ffi/defcfn ^:private mc-step-ptr "mc_step_ptr"
  [:pointer :pointer :pointer] :void)
(ffi/defcfn ^:private mc-inspect-ptr "mc_inspect_ptr"
  [:pointer :pointer] :void)
(ffi/defcfn ^:private mc-close "mc_close" [:pointer] :void)

(defonce ^:private active-session (atom false))

(defrecord Session [arena ptr controls frame thread closed? last-controls])

(defn- c-argv
  [a args]
  (let [ptr-size (ffi/sizeof :pointer)
        argv (ffi/alloc a (* (inc (count args)) ptr-size))]
    (doseq [[i s] (map-indexed vector args)]
      (ffi/write argv :pointer (ffi/string->ptr a (str s)) (* i ptr-size)))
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
      (let [_ @library
            a (ffi/confined-arena)]
        (reset! exit! goose-exit)
        (reset! arena a)
        (let [args ["mini_minecraft" "--host"]
              argv (c-argv a args)]
          (goose-init (count args) argv)
          (reset! initialized? true)
          (let [n (session-bytes)
                ptr (ffi/alloc a n)]
            (when (zero? (mc-open ptr seed frames (if pause-on-blur? 1 0)))
              (throw (ex-info "game open failed" {:error :open-failed})))
            (let [controls (ffi/alloc a controls-layout)
                  frame (ffi/alloc a frame-layout)]
              (->Session a ptr controls frame (Thread/currentThread)
                         (atom false) (atom ::none))))))
      (catch Throwable t
        (when @initialized?
          (when-let [exit-fn @exit!]
            (try (exit-fn) (catch Throwable _ nil))))
        (when-let [a @arena]
          (try (ffi/close-arena a) (catch Throwable _ nil)))
        (reset! active-session false)
        (throw t)))))

(defn step!
  "Advance a session by one frame with a canonical Controls map."
  [session controls]
  (let [s (ensure-open! session)]
    (when-not (identical? controls @(:last-controls s))
      (ffi/write (:controls s) controls-layout controls)
      (reset! (:last-controls s) controls))
    (mc-step-ptr (:ptr s) (:controls s) (:frame s))
    (ffi/read (:frame s) frame-layout)))

(defn inspect
  "Return the current FrameState map without advancing the session."
  [session]
  (let [s (ensure-open! session)]
    (mc-inspect-ptr (:ptr s) (:frame s))
    (ffi/read (:frame s) frame-layout)))

(defn close-session!
  "Release a session. Repeated calls return nil without calling Goose again."
  [session]
  (when-not @(:closed? session)
    (ensure-owner! session)
    (when (compare-and-set! (:closed? session) false true)
      (let [ptr (:ptr session)
            arena (:arena session)]
        (try
          (mc-close ptr)
          (finally
            (try
              (goose-exit)
              (finally
                (try
                  (ffi/close-arena arena)
                  (finally
                    (reset! active-session false))))))))))
  nil)
