(ns goose.world-test
  (:require [clojure.test :refer [deftest is testing]]
            [goose.minecraft.control :as control]
            [goose.minecraft.world :as world]))

(defn- with-running-game
  [f]
  (let [result (promise)
        worker (future
                 (try
                   (loop [n 0]
                     (when (and (< n 2000) (not (control/running?)))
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

(defn- error-data
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-data e))))

(deftest world-dimensions
  (is (= 160 world/width))
  (is (= 64 world/height))
  (is (= 160 world/depth))
  (is (= 1638400 world/volume)))

(deftest snapshot-pure-helpers
  (with-running-game
    (fn []
      (let [snap (world/snapshot)
            region (world/region snap 10 5 10 3 4 5)]
        (is (= 1638400 (alength ^bytes (:blocks snap))))
        (is (integer? (:revision snap)))
        (is (= (class (byte-array 0)) (class (:blocks snap))))
        (is (keyword? (world/block-at snap 10 5 10)))
        (is (= :bedrock (world/block-at snap 0 0 0)))
        (is (keyword? (world/block-at snap 159 63 159)))
        (is (= :bedrock (world/block-at snap 159 0 159)))
        (is (integer? (world/surface-y snap 159 159)))
        (is (nil? (world/block-at snap -1 0 0)))
        (is (nil? (world/block-at snap 160 0 0)))
        (is (nil? (world/block-at snap 0 64 0)))
        (is (nil? (world/block-at snap 0 0 160)))
        (is (integer? (world/surface-y snap 80 80)))
        (is (>= (world/surface-y snap 80 80) 0))
        (is (nil? (world/surface-y snap -1 0)))
        (is (nil? (world/surface-y snap 160 0)))
        (is (nil? (world/surface-y snap 0 160)))
        (is (= (world/block-at snap 10 5 10)
               (world/block-at region 10 5 10)))
        (is (nil? (world/block-at region 9 5 10)))))))

(deftest apply-edits-validates-and-returns-new-revision
  (with-running-game
    (fn []
      (let [snap (world/snapshot)
            rev (:revision snap)
            r1 (world/apply-edits! rev [{:x 10 :y 5 :z 10 :block :stone}])]
        (is (= (inc rev) r1))
        (is (= :stale-world
               (:error (error-data
                        #(world/apply-edits! rev [{:x 11 :y 5 :z 10 :block :stone}])))))
        (is (= :stone (world/block-at (world/snapshot) 10 5 10)))
        (is (= :bedrock-floor
               (:error (error-data
                        #(world/apply-edits! r1 [{:x 0 :y 0 :z 0 :block :air}])))))
        (is (= :invalid-block
               (:error (error-data
                        #(world/apply-edits! r1 [{:x 10 :y 5 :z 10 :block :nope}])))))
        (doseq [edit [{:x 160 :y 5 :z 10 :block :stone}
                      {:x 10 :y 64 :z 10 :block :stone}
                      {:x 10 :y 5 :z 160 :block :stone}
                      {:x -1 :y 5 :z 10 :block :stone}]]
          (is (= :world-out-of-bounds
                 (:error (error-data #(world/apply-edits! r1 [edit]))))
              (str edit)))
        (let [r2 (world/apply-edits! r1 [{:x 159 :y 63 :z 159 :block :stone}])]
          (is (= (inc r1) r2))
          (is (= :stone (world/block-at (world/snapshot) 159 63 159))))
        (is (= :too-many-edits
               (:error (error-data
                        #(world/apply-edits! r1
                                             (vec (repeat 4097
                                                          {:x 10 :y 5 :z 10 :block :stone})))))))))))

(deftest duplicate-edits-and-lamp-cap
  (with-running-game
    (fn []
      (let [snap (world/snapshot)
            rev (:revision snap)
            lamps (vec (for [x (range 1 18)]
                         {:x x :y 36 :z 36 :block :lamp}))]
        (is (= :lamp-limit
               (:error (error-data #(world/apply-edits! rev lamps)))))
        (is (= rev (:revision (world/snapshot))))
        (let [dup-rev (world/apply-edits!
                       rev [{:x 20 :y 36 :z 20 :block :stone}
                            {:x 20 :y 36 :z 20 :block :planks}])
              net-rev (world/apply-edits!
                       dup-rev [{:x 21 :y 36 :z 21 :block :lamp}
                                {:x 21 :y 36 :z 21 :block :air}])]
          (is (= (inc rev) dup-rev))
          (is (= :planks (world/block-at (world/snapshot) 20 36 20)))
          (is (= (inc dup-rev) net-rev))
          (is (= :air (world/block-at (world/snapshot) 21 36 21))))))))
