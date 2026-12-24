(ns goose.minecraft-test-runner
  (:require [clojure.test :as t]
            [goose.minecraft-test]
            [goose.world-test]
            [goose.player-test]))

(defn -main
  [& _]
  (let [{:keys [fail error]} (t/run-tests 'goose.minecraft-test
                                          'goose.world-test
                                          'goose.player-test)]
    (System/exit (if (pos? (+ fail error)) 1 0))))
