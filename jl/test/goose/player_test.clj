(ns goose.player-test
  (:require [clojure.test :refer [deftest is]]
            [goose.minecraft.control :as control]
            [goose.minecraft.player :as player]))

(defn- with-running-game
  [f]
  (let [result (promise)
        worker (future
                 (try
                   (loop [n 0]
                     (when (and (< n 2000)
                                (or (not (control/running?))
                                    (nil? (:pose (control/state)))))
                       (Thread/sleep 1)
                       (recur (inc n))))
                   (deliver result {:value (f)})
                   (catch Throwable t
                     (deliver result {:error t}))
                   (finally
                     (control/stop!))))]
    (control/run! {:seed 10 :frames 1000000 :pause-on-blur? false
                   :resolve-step? false})
    (let [outcome (deref result 20000 :timeout)]
      (when-not (map? outcome)
        (throw (ex-info "test worker did not finish" {:outcome outcome})))
      (when-let [error (:error outcome)]
        (throw error))
      (:value outcome))))

(defn- wait-until
  [pred timeout-ms]
  (loop [elapsed 0]
    (cond
      (pred) true
      (>= elapsed timeout-ms) false
      :else (do (Thread/sleep 10)
                (recur (+ elapsed 10))))))

(defn- approx=
  [a b tol]
  (< (Math/abs (double (- a b))) tol))

(deftest fly-suspends-walk-and-land-restores-physics
  (with-running-game
    (fn []
      (let [pose0 (:pose (control/state))]
        (player/fly! {:x (:x pose0) :y 60.0 :z (:z pose0)
                      :yaw 0.0 :pitch -0.2})
        (control/hold! nil)
        (is (wait-until
             #(let [p (:pose (control/state))]
                (and p (approx= 60.0 (:y p) 0.01)))
             1000))
        (let [frame1 (:frame (control/state))]
          (Thread/sleep 100)
          (let [state (control/state)
                pose (:pose state)]
            (is (> (:frame state) frame1))
            (is (approx= 60.0 (:y pose) 0.01))
            (is (approx= (:x pose0) (:x pose) 0.01))
            (is (approx= (:z pose0) (:z pose) 0.01))
            (is (false? (get-in state [:flags :grounded])))))
        ;; Held movement controls fly instead of walking.
        (control/hold! #{:space :w})
        (is (wait-until
             #(let [p (:pose (control/state))]
                (and p (> (:y p) 60.5)))
             1500))
        (let [pose (:pose (control/state))]
          (is (> (:y pose) 60.5))
          (is (approx= (:x pose0) (:x pose) 0.05))
          (is (< (:z pose) (- (:z pose0) 0.5)))
          (is (false? (get-in (control/state) [:flags :grounded]))))
        (control/hold! nil)
        (Thread/sleep 50)
        (let [before (:pose (control/state))]
          (Thread/sleep 80)
          (let [after (:pose (control/state))]
            (is (approx= (:x before) (:x after) 0.05))
            (is (approx= (:y before) (:y after) 0.05))
            (is (approx= (:z before) (:z after) 0.05))))
        (let [peak (:y (:pose (control/state)))]
          (player/land!)
          (is (wait-until
               #(let [p (:pose (control/state))]
                  (and p (< (:y p) (- peak 0.5))))
               2000)))
        (player/fly! {:x (:x pose0) :y (:y pose0) :z (:z pose0)
                      :yaw (:yaw pose0) :pitch (:pitch pose0)})
        (Thread/sleep 50)
        (player/land!)
        (is (wait-until
             #(get-in (control/state) [:flags :grounded])
             2000))))))

(deftest fly-accepts-top-of-envelope
  (with-running-game
    (fn []
      (player/fly! {:x 40.5 :y 192.0 :z 40.5 :yaw 0.0 :pitch 0.0})
      (is (wait-until
           #(let [p (:pose (control/state))]
              (and p (approx= 192.0 (:y p) 0.01)))
           1000))
      (player/land!))))

(deftest fly-rejects-invalid-pose
  (with-running-game
    (fn []
      (doseq [bad [{:x 40.5 :y 193.0 :z 40.5 :yaw 0.0 :pitch 0.0}
                   {:x 40.5 :y 60.0 :z 40.5 :yaw 0.0 :pitch 1.6}
                   {:x 160.0 :y 60.0 :z 40.5 :yaw 0.0 :pitch 0.0}
                   {:x 40.5 :y 60.0 :z 160.0 :yaw 0.0 :pitch 0.0}
                   {:x ##NaN :y 60.0 :z 40.5 :yaw 0.0 :pitch 0.0}]]
        (let [data (try
                     (player/fly! bad)
                     nil
                     (catch clojure.lang.ExceptionInfo e
                       (ex-data e)))]
          (is (= :invalid-pose (:error data)) (str bad)))))))

(deftest public-session-accessors-are-gone
  (is (nil? (ns-resolve 'goose.minecraft.control 'session)))
  (is (nil? (ns-resolve 'goose.minecraft.repl 'session)))
  (is (nil? (some-> (find-ns 'goose.minecraft.server) (ns-resolve 'session)))))
