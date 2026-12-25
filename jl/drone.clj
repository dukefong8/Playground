(ns drone
  "Scripted drone camera for the live mini Minecraft session.

  Load this file inside the running game's nREPL process:

      brepl -p 1667 -f drone.clj

  Loading it flies the camera from the current player position into a high
  orbit around the tower at (80.5, 80.5), sweeps directly over the roof, comes
  back around the far side, and lands the player at the original pose. The
  drone moves the host-owned player memory on the main thread once per frame;
  it does not touch the world or the tower.

  Replay without reloading:

      brepl -p 1667 <<'EOF'
      (drone/fly-over!)
      EOF"
  (:require [goose.minecraft.control :as repl]
            [goose.minecraft.player :as player]
            [jolt.fs :as fs]))

(def ^:private eye-height 1.62)
(def ^:private tower-x 80.5)
(def ^:private tower-z 80.5)
(def ^:private look-y 30.0)

(def ^:private lift-seconds 2.5)
(def ^:private orbit-seconds 6.0)
(def ^:private overfly-seconds 4.5)
(def ^:private half-orbit-seconds 3.0)
(def ^:private return-seconds 2.5)
(def ^:private total-seconds
  (+ lift-seconds orbit-seconds overfly-seconds half-orbit-seconds return-seconds))

(defn- clamp [u] (max 0.0 (min 1.0 u)))
(defn- ease [u] (let [u (clamp u)] (* u u (- 3.0 (* 2.0 u)))))
(defn- lerp [a b u] (+ a (* (- b a) u)))
(defn- wrap-angle [a]
  (let [t (+ a Math/PI)] (- (mod t (* 2.0 Math/PI)) Math/PI)))
(defn- blend-angle [a b u]
  (wrap-angle (+ a (* (wrap-angle (- b a)) u))))

(defn- look-angles [ex ey ez tx ty tz]
  (let [dx (- tx ex) dy (- ty ey) dz (- tz ez)]
    {:yaw (Math/atan2 dx (- dz))
     :pitch (Math/atan2 dy (Math/sqrt (+ (* dx dx) (* dz dz))))}))

(defn- copy-screenshot! [dest]
  (try
    (fs/create-dirs "target")
    (when (fs/exists? "mini_minecraft.png")
      (when (fs/exists? dest) (fs/delete dest))
      (fs/copy "mini_minecraft.png" dest)
      true)
    (catch Throwable _ false)))

(defn- flight-state
  [{:keys [ix iy iz iyaw ipitch r0 theta0 rA yA] :as init} t]
  (let [p1-end lift-seconds
        p2-end (+ p1-end orbit-seconds)
        p3-end (+ p2-end overfly-seconds)
        p4-end (+ p3-end half-orbit-seconds)
        target [tower-x look-y tower-z]
        orbit-yaw0 (Math/atan2 (- (- tower-x (+ tower-x (* rA (Math/cos theta0)))))
                               (- (+ tower-z (* rA (Math/sin theta0))) tower-z))]
    (cond
      (< t p1-end)
      (let [u (/ t lift-seconds)
            e (ease u)
            r (lerp r0 rA e)
            ang theta0
            x (+ tower-x (* r (Math/cos ang)))
            z (+ tower-z (* r (Math/sin ang)))
            ey (lerp iy yA e)
            aim (look-angles x ey z tower-x look-y tower-z)
            blend (ease (clamp (/ u 0.35)))]
        {:phase :lift :u u :x x :eye-y ey :z z
         :yaw (blend-angle iyaw (:yaw aim) blend)
         :pitch (lerp ipitch (:pitch aim) blend)})

      (< t p2-end)
      (let [u (/ (- t p1-end) orbit-seconds)
            ang (+ theta0 (* 2.0 Math/PI u))
            r (- rA (* 2.0 (Math/sin (* Math/PI u))))
            x (+ tower-x (* r (Math/cos ang)))
            z (+ tower-z (* r (Math/sin ang)))
            ey (+ yA (* 5.0 (Math/sin (* Math/PI u))))
            aim (look-angles x ey z tower-x look-y tower-z)]
        {:phase :orbit :u u :x x :eye-y ey :z z
         :yaw (:yaw aim) :pitch (:pitch aim)})

      (< t p3-end)
      (let [u (/ (- t p2-end) overfly-seconds)
            off (* rA (- 1.0 (* 2.0 u)))
            x (+ tower-x (* off (Math/cos theta0)))
            z (+ tower-z (* off (Math/sin theta0)))
            ey (+ yA (* 9.0 (Math/sin (* Math/PI u))))
            aim0 (look-angles (+ tower-x (* rA (Math/cos theta0)))
                              yA
                              (+ tower-z (* rA (Math/sin theta0)))
                              tower-x look-y tower-z)
            yaw (wrap-angle (+ (:yaw aim0) (* Math/PI u)))
            pitch (+ (:pitch aim0) (* (- -1.5 (:pitch aim0))
                                     (Math/sin (* Math/PI u))))]
        {:phase :overfly :u u :x x :eye-y ey :z z
         :yaw yaw :pitch pitch})

      (< t p4-end)
      (let [u (/ (- t p3-end) half-orbit-seconds)
            ang (+ theta0 Math/PI (* Math/PI u))
            x (+ tower-x (* rA (Math/cos ang)))
            z (+ tower-z (* rA (Math/sin ang)))
            ey (+ yA (* 2.0 (Math/sin (* Math/PI u))))
            aim (look-angles x ey z tower-x look-y tower-z)]
        {:phase :half-orbit :u u :x x :eye-y ey :z z
         :yaw (:yaw aim) :pitch (:pitch aim)})

      :else
      (let [u (/ (- t p4-end) return-seconds)
            e (ease u)
            r (lerp rA r0 e)
            x (+ tower-x (* r (Math/cos theta0)))
            z (+ tower-z (* r (Math/sin theta0)))
            ey (lerp yA iy e)
            aim (look-angles x ey z tower-x look-y tower-z)
            blend (ease (clamp (/ (- u 0.5) 0.5)))]
        {:phase :return :u u :x x :eye-y ey :z z
         :yaw (blend-angle (:yaw aim) iyaw blend)
         :pitch (lerp (:pitch aim) ipitch blend)}))))

(defn fly-over!
  "Fly the drone tour and restore the player's original pose. Returns a map
  summarising the flight and captured screenshots."
  ([] (fly-over! {}))
  ([{:keys [capture?] :or {capture? true}}]
   (let [st (repl/state)
         flags (:flags st)
         pose (:pose st)
         _ (when-not (and (:running flags) (not (:paused flags)) (not (:crafting flags)))
             (throw (ex-info "game must be running and playing for the drone"
                             {:flags flags})))
         ix (:x pose)
         iy (+ (:y pose) eye-height)
         iz (:z pose)
         iyaw (:yaw pose)
         ipitch (:pitch pose)
         dx (- ix tower-x)
         dz (- iz tower-z)
         r0 (Math/sqrt (+ (* dx dx) (* dz dz)))
         theta0 (if (> r0 0.1) (Math/atan2 dz dx) 0.75)
         rA 16.0
         yA 44.0
         init {:ix ix :iy iy :iz iz :iyaw iyaw :ipitch ipitch
               :r0 r0 :theta0 theta0 :rA rA :yA yA}
         t0 (System/currentTimeMillis)
         shots (atom {})
         _ (repl/hold! nil)
         _ (println :drone :takeoff (select-keys pose [:x :y :z])
                    :seconds total-seconds
                    :tower [tower-x tower-z])]
     (loop []
       (let [now (System/currentTimeMillis)
             elapsed (- now t0)
             t (/ elapsed 1000.0)]
         (if (>= t total-seconds)
           (do
             (player/fly! (select-keys pose [:x :y :z :yaw :pitch]))
             (player/land!)
             (Thread/sleep 120)
             (let [end-pose (repl/state)]
               (println :drone :landed (select-keys (:pose end-pose) [:x :y :z :yaw :pitch])
                        :shots @shots)
               {:seconds total-seconds
                :start (select-keys pose [:x :y :z :yaw :pitch])
                :end (select-keys (:pose end-pose) [:x :y :z :yaw :pitch])
                :shots @shots}))
           (let [{:keys [phase u x eye-y z yaw pitch]} (flight-state init t)]
             (player/fly! {:x x :y (- eye-y eye-height) :z z
                           :yaw yaw :pitch pitch})
             (when capture?
               (let [milestone (cond
                                 (and (= phase :orbit) (>= u 0.5) (not (get-in @shots [:orbit :sent])))
                                 [:orbit "target/drone-orbit.png"]
                                 (and (= phase :overfly) (>= u 0.5) (not (get-in @shots [:overfly :sent])))
                                 [:overfly "target/drone-over-tower.png"]
                                 :else nil)]
                 (when milestone
                   (let [[k dest] milestone]
                     (repl/send! {:screenshot-pressed true})
                     (swap! shots assoc k {:sent now :dest dest}))))
               (doseq [[k v] @shots
                       :when (and (:sent v) (not (:copied v))
                                  (>= (- now (:sent v)) 180))]
                 (when (copy-screenshot! (:dest v))
                   (swap! shots assoc k (assoc v :copied true)))))
             (when (zero? (mod (long elapsed) 2000))
               (println :drone phase (format "u=%.2f" u)
                        :eye [x eye-y z]))
             (recur))))))))

;; Loading this file with `brepl -f drone.clj` starts the tour immediately.
(fly-over!)
