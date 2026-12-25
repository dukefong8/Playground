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
             [:mouse-middle-down :bool] [:mouse-middle-pressed :bool]
             [:fly-pressed :bool]]]))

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

(def ^:private slice-layout
  (ffi/layout [:struct [[:data :pointer] [:len :int64]]]))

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
(ffi/defcfn ^:private mc-world-volume "mc_world_volume" [] :int64)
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
(ffi/defcfn ^:private mc-world-snapshot "mc_world_snapshot"
  [:pointer [:by-value [:struct [[:data :pointer] [:len :int64]]]] :pointer] :int64)
(ffi/defcfn ^:private mc-world-apply "mc_world_apply"
  [:pointer :int64
   [:by-value [:struct [[:data :pointer] [:len :int64]]]]
   [:by-value [:struct [[:data :pointer] [:len :int64]]]]] :int64)
(ffi/defcfn ^:private mc-player-fly "mc_player_fly"
  [:pointer :float :float :float :float :float] :int64)
(ffi/defcfn ^:private mc-player-land "mc_player_land" [:pointer] :int64)

(defonce ^:private active-session (atom false))
(defonce ^:private active-session-ref (atom nil))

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
                  frame (ffi/alloc a frame-layout)
                  s (->Session a ptr controls frame (Thread/currentThread)
                               (atom false) (atom ::none))]
              (reset! active-session-ref s)
              s))))
      (catch Throwable t
        (when @initialized?
          (when-let [exit-fn @exit!]
            (try (exit-fn) (catch Throwable _ nil))))
        (when-let [a @arena]
          (try (ffi/close-arena a) (catch Throwable _ nil)))
        (reset! active-session-ref nil)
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
                    (reset! active-session-ref nil)
                    (reset! active-session false))))))))))
  nil)

(defn- current-session!
  []
  (if-let [s @active-session-ref]
    (ensure-open! s)
    (throw (ex-info "no active minecraft session" {:error :no-active-session}))))

(defn- world-apply-error [code]
  (ex-info (str "world apply failed: code " code)
           {:error (case code
                     -1 :malformed-edits
                     -2 :world-out-of-bounds
                     -3 :invalid-block
                     -4 :stale-world
                     -5 :bedrock-floor
                     -6 :lamp-limit
                     -7 :player-blocked
                     -8 :too-many-edits
                     :world-apply-failed)
            :code code}))

(defn world-snapshot
  "Copy the full world block array and revision. Must run on the owner thread."
  []
  (let [s (current-session!)]
    (ffi/with-arena [a]
      (let [volume (mc-world-volume)
            buf (ffi/alloc a volume)
            rev-cell (ffi/alloc a 8)]
        (ffi/with-layout [sp slice-layout]
          (ffi/write-field sp slice-layout :data buf)
          (ffi/write-field sp slice-layout :len volume)
          (let [n (mc-world-snapshot (:ptr s) sp rev-cell)]
            (when (neg? n)
              (throw (ex-info "world snapshot failed"
                              {:error :world-snapshot-failed :code n})))
            [(ffi/read rev-cell :int64 0)
             (ffi/read-array buf volume)]))))))

(defn world-apply!
  "Apply a validated batch on the owner thread. Returns the new revision."
  [expected-revision xyz blocks]
  (let [s (current-session!)
        n (alength xyz)
        m (alength blocks)]
    (ffi/with-arena [a]
      (let [xyz-ptr (ffi/alloc a (max 4 (* 4 n)))
            blocks-ptr (ffi/alloc a (max 1 m))]
        (when (pos? n) (ffi/write-array xyz-ptr :int32 xyz))
        (when (pos? m) (ffi/write-array blocks-ptr :byte blocks))
        (ffi/with-layout [xsp slice-layout]
          (ffi/write-field xsp slice-layout :data xyz-ptr)
          (ffi/write-field xsp slice-layout :len n)
          (ffi/with-layout [bsp slice-layout]
            (ffi/write-field bsp slice-layout :data blocks-ptr)
            (ffi/write-field bsp slice-layout :len m)
            (let [result (mc-world-apply (:ptr s) expected-revision xsp bsp)]
              (if (neg? result)
                (throw (world-apply-error result))
                result))))))))

(defn player-fly!
  "Set the externally controlled flying pose on the owner thread."
  [x y z yaw pitch]
  (let [s (current-session!)
        code (mc-player-fly (:ptr s)
                            (double x) (double y) (double z)
                            (double yaw) (double pitch))]
    (when (neg? code)
      (throw (ex-info "invalid flight pose"
                      {:error :invalid-pose :code code})))
    nil))

(defn player-land!
  "Clear flight mode and leave walk physics in charge on the owner thread."
  []
  (let [s (current-session!)
        code (mc-player-land (:ptr s))]
    (when (neg? code)
      (throw (ex-info "invalid flight state"
                      {:error :invalid-pose :code code})))
    nil))
