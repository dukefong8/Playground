(ns goose.minecraft
  "Jolt wrapper around ../gs/minecraft.goose, a Goose block-world game.

   The game opens through start or open-session. The caller that opens a
   session owns its Goose runtime and must remain on that thread until close.
   It must be the only active session in the process and the only goose lib
   loaded in the process: a second lib aborts the host.

   Native handles and the active-session lock live in goose.minecraft.runtime
   so this namespace can be reloaded while a session is open."
  (:require [goose.minecraft.runtime :as rt]))

(def ^:private default-seed 2026)
(def ^:private max-n 2147483647)

(defn validate
  "Pure. Parsed args return {:ok {:mode :test/:frames/:play :seed :frames}} or {:error msg}."
  [{:keys [test seed frames] :as parsed}]
  (if (:error parsed)
    parsed
    (cond
      (and (some? seed) (or (neg? seed) (> seed max-n))) {:error "seed must be 0..2147483647"}
      (and (some? frames) (not= frames -1) (or (< frames 1) (> frames max-n)))
      {:error "frames must be 1..2147483647"}
      test {:ok {:mode :test :seed (or seed default-seed) :frames (or frames -1)}}
      (and (some? frames) (not= frames -1))
      {:ok {:mode :frames :seed (or seed default-seed) :frames frames}}
      :else {:ok {:mode :play :seed (or seed default-seed) :frames -1}})))

(defn- parse-int [s]
  (when (string? s)
    (parse-long s)))

(defn- require-int [flag s]
  (or (parse-int s)
      (throw (ex-info (str "invalid integer for " flag ": " (pr-str s))
                      {:error :invalid-flag :flag flag :value s}))))

(def ^:private normalized-key :goose.minecraft/normalized)

(def ^:private default-controls
  (with-meta
    {:look-dx 0.0 :look-dy 0.0 :wheel 0.0 :pointer-x 0.0 :pointer-y 0.0
     :slot 0
     :w false :a false :s false :d false
     :jump false :run false :sneak false
     :look-left false :look-right false :look-up false :look-down false
     :e-down false :e-pressed false
     :help-pressed false :pause-pressed false :craft-pressed false
     :save-pressed false :load-pressed false :screenshot-pressed false
     :pointer-active false
     :mouse-left-down false :mouse-left-pressed false
     :mouse-right-down false :mouse-right-pressed false
     :mouse-middle-down false :mouse-middle-pressed false
     :fly-pressed false}
    {normalized-key true}))

(def ^:private held-tokens
  {:w :w :a :a :s :s :d :d
   :space :jump :shift :run :ctrl :sneak
   :left :look-left :right :look-right :up :look-up :down :look-down
   :e :e-down})

(def ^:private pressed-tokens
  {:h :help-pressed :help :help-pressed
   :escape :pause-pressed :pause :pause-pressed
   :c :craft-pressed :craft :craft-pressed
   :f5 :save-pressed :save :save-pressed
   :f9 :load-pressed :load :load-pressed
   :f12 :screenshot-pressed :screenshot :screenshot-pressed
   :f :fly-pressed :fly :fly-pressed
   :e :e-pressed :place :e-pressed})

(def ^:private float-fields
  #{:look-dx :look-dy :wheel :pointer-x :pointer-y})

(def ^:private bool-fields
  (disj (set (keys default-controls))
        :look-dx :look-dy :wheel :pointer-x :pointer-y :slot))

(def ^:private mouse-number-fields
  {:x :pointer-x :y :pointer-y :dx :look-dx :dy :look-dy :wheel :wheel})

(def ^:private mouse-button-fields
  {:left [:mouse-left-down :mouse-left-pressed]
   :right [:mouse-right-down :mouse-right-pressed]
   :middle [:mouse-middle-down :mouse-middle-pressed]})

(defn- slot-number [x]
  (cond
    (and (integer? x) (<= 1 x 8)) (int x)
    (and (keyword? x) (re-matches #"[1-8]" (name x))) (parse-long (name x))
    :else nil))

(defn- assoc-button [m value fields]
  (when-not (map? value)
    (throw (ex-info "invalid controls"
                    {:error :invalid-controls :mouse-button value})))
  (when-not (every? #{:down :pressed} (keys value))
    (throw (ex-info "invalid controls"
                    {:error :invalid-controls :mouse-button value})))
  (doseq [[k _] value]
    (when-not (boolean? (get value k))
      (throw (ex-info "invalid controls"
                      {:error :invalid-controls :mouse-button value}))))
  (let [[down-field pressed-field] fields]
    (cond-> m
      (contains? value :down) (assoc down-field (:down value))
      (contains? value :pressed) (assoc pressed-field (:pressed value)))))

(defn normalize-controls
  "Normalize control input to the canonical Controls map layout.

   Accepts nil, a set/sequence of held key tokens, or a map with optional
   :held, :pressed and :mouse groups plus any direct canonical field."
  [controls]
  (cond
    (get (meta controls) normalized-key) controls
    (nil? controls) default-controls
    :else
    (with-meta
      (let [invalid! #(throw (ex-info "invalid controls"
                                      {:error :invalid-controls :controls controls}))]
        (cond
          (or (set? controls) (sequential? controls))
      (reduce (fn [m token]
                (if-let [field (get held-tokens token)]
                  (assoc m field true)
                  (invalid!)))
              default-controls
              controls)

      (map? controls)
      (do
        (when-not (every? (into #{:held :pressed :mouse} (keys default-controls))
                          (keys controls))
          (invalid!))
        (let [state
              (cond-> default-controls
                (contains? controls :held)
                (as-> m
                  (let [tokens (:held controls)]
                    (when-not (or (set? tokens) (sequential? tokens))
                      (invalid!))
                    (reduce (fn [m token]
                              (if-let [field (get held-tokens token)]
                                (assoc m field true)
                                (invalid!)))
                            m tokens)))

                (contains? controls :pressed)
                (as-> m
                  (let [tokens (:pressed controls)]
                    (when-not (or (set? tokens) (sequential? tokens))
                      (invalid!))
                    (reduce (fn [m token]
                              (if-let [n (slot-number token)]
                                (if (zero? (:slot m))
                                  (assoc m :slot n)
                                  (invalid!))
                                (if-let [field (get pressed-tokens token)]
                                  (assoc m field true)
                                  (invalid!))))
                            m tokens)))

                (contains? controls :mouse)
                (as-> m
                  (let [mouse (:mouse controls)]
                    (when-not (map? mouse) (invalid!))
                    (when-not (every? (into #{:active? :left :right :middle}
                                            (keys mouse-number-fields))
                                      (keys mouse))
                      (invalid!))
                    (reduce-kv
                     (fn [m k v]
                       (case k
                         :active?
                         (do (when-not (boolean? v) (invalid!))
                             (assoc m :pointer-active v))
                         :left (assoc-button m v (mouse-button-fields :left))
                         :right (assoc-button m v (mouse-button-fields :right))
                         :middle (assoc-button m v (mouse-button-fields :middle))
                         (let [field (get mouse-number-fields k)]
                           (if (and field (number? v))
                             (assoc m field (double v))
                             (invalid!)))))
                     m mouse))))]
          (reduce-kv
           (fn [m k v]
             (cond
               (#{:held :pressed :mouse} k) m
               (contains? float-fields k)
               (if (number? v) (assoc m k (double v)) (invalid!))
               (= k :slot)
               (if (and (integer? v) (<= 0 v 8)) (assoc m k (int v)) (invalid!))
               (contains? bool-fields k)
               (if (boolean? v) (assoc m k v) (invalid!))
               :else (invalid!)))
           state controls)))

          :else (invalid!)))
      {normalized-key true})))

(defn open-session
  "Validate opts and allocate a host-owned Goose session for
   {:seed :frames :pause-on-blur?}. pause-on-blur? defaults to true; false
   keeps the simulation running when the game window loses focus. The
   returned Session must be stepped, inspected, and closed on this thread."
  [{:keys [seed frames pause-on-blur?] :or {pause-on-blur? true} :as opts}]
  (let [v (validate {:test false :seed seed :frames frames})]
    (when (:error v)
      (throw (ex-info (str "invalid game opts: " (:error v))
                      {:error :invalid-opts :opts opts})))
    (when-not (boolean? pause-on-blur?)
      (throw (ex-info "invalid game opts: pause-on-blur? must be true or false"
                      {:error :invalid-opts :opts opts})))
    (let [{ok-seed :seed ok-frames :frames} (:ok v)]
      (rt/open-session {:seed ok-seed
                        :frames ok-frames
                        :pause-on-blur? pause-on-blur?}))))

(defn step!
  "Advance a session by one frame. The controls argument accepts nil, a set or
   sequence of held keys, or a controls map with :held, :pressed, and :mouse
   groups."
  [session controls]
  (rt/step! session (normalize-controls controls)))

(defn inspect
  "Return the current FrameState map without advancing the session."
  [session]
  (rt/inspect session))

(defn close-session!
  "Release a session. Repeated calls return nil without calling Goose again."
  [session]
  (rt/close-session! session))

(defn start
  "Open the game with opts {:seed S :frames N}, step it until it stops, and
   close it. Frames -1 runs until the window closes. Returns nil."
  [opts]
  (let [session (open-session opts)]
    (try
      (loop []
        (when (get-in (step! session nil) [:flags :running])
          (recur)))
      nil
      (finally
        (close-session! session)))))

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
                (cond (= a "--seed") (recur more (require-int a b) frames)
                      (= a "--frames") (recur more seed (require-int a b))
                      :else (throw (ex-info (str "unknown flag: " a)
                                            {:error :unknown-flag}))))))]
      (start {:seed seed :frames frames})
      (System/exit 0))
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*] (println (ex-message e)))
      (System/exit 1))))
