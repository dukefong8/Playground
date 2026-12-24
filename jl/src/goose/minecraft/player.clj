(ns goose.minecraft.player
  "Observation and flight-mode pose control for the live Minecraft session."
  (:require [goose.minecraft.control :as control]
            [goose.minecraft.runtime :as runtime]))

(defn pose
  "Latest observed FrameState pose map, or nil before the first frame."
  []
  (:pose (control/state)))

(defn fly!
  "Enter or update flight mode at {:x :y :z :yaw :pitch}. Runs on the game
   loop owner thread; throws ex-info {:error :invalid-pose} when invalid."
  [pose]
  (when-not (and (map? pose)
                 (every? #(number? (get pose %)) [:x :y :z :yaw :pitch]))
    (throw (ex-info "fly! expects {:x :y :z :yaw :pitch}"
                    {:error :invalid-pose :pose pose})))
  (let [{:keys [x y z yaw pitch]} pose]
    (control/run-on-main!
     (fn [] (runtime/player-fly! x y z yaw pitch))))
  nil)

(defn land!
  "Leave flight mode and return to normal walk physics."
  []
  (control/run-on-main! runtime/player-land!)
  nil)
