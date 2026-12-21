(ns goose.minecraft-test
  (:require [babashka.classpath :as cp]
            [babashka.ffi :as ffi]
            [babashka.filewatcher :as fw]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [goose.minecraft :as mc]
            [goose.minecraft.repl :as repl]))

(deftest validate-opts
  (testing "defaults and accepted options"
    (is (= {:ok {:mode :play :seed 2026 :frames -1}}
           (mc/validate {:test false})))
    (is (= {:ok {:mode :frames :seed 10 :frames 2}}
           (mc/validate {:test false :seed 10 :frames 2})))
    (is (= {:ok {:mode :test :seed 2026 :frames -1}}
           (mc/validate {:test true})))
    (is (= {:ok {:mode :play :seed 10 :frames -1}}
           (mc/validate {:test false :seed 10 :frames -1}))))
  (testing "rejected ranges"
    (is (= {:error "seed must be 0..2147483647"}
           (mc/validate {:test false :seed -1})))
    (is (= {:error "seed must be 0..2147483647"}
           (mc/validate {:test false :seed 2147483648})))
    (is (= {:error "frames must be 1..2147483647"}
           (mc/validate {:test false :frames 0})))
    (is (= {:error "frames must be 1..2147483647"}
           (mc/validate {:test false :frames 2147483648})))))

(deftest layout-sizes
  (is (= 52 (ffi/sizeof @(ns-resolve 'goose.minecraft.runtime 'controls-layout))))
  (is (= 56 (ffi/sizeof @(ns-resolve 'goose.minecraft.runtime 'frame-layout)))))

(deftest inspect-does-not-advance
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (let [a (mc/inspect s)
            b (mc/inspect s)]
        (is (= 0 (:frame a)))
        (is (true? (get-in a [:flags :running])))
        (is (= a b)))
      (finally
        (mc/close-session! s)))))

(deftest step-returns-frame-map
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (let [state (mc/step! s nil)]
        (is (= 1 (:frame state)))
        (is (true? (get-in state [:flags :running])))
        (is (= #{:x :y :z :yaw :pitch :velocity}
               (set (keys (:pose state)))))
        (is (integer? (:selected state)))
        (is (integer? (:tool state))))
      (finally
        (mc/close-session! s)))))

(deftest explicit-infinite-frames-opens-session
  (let [s (mc/open-session {:seed 10 :frames -1 :pause-on-blur? false})]
    (try
      (is (= 0 (:frame (mc/inspect s))))
      (let [state (mc/step! s nil)]
        (is (= 1 (:frame state)))
        (is (true? (get-in state [:flags :running]))))
      (finally
        (mc/close-session! s)))))

(deftest controls-accept-nil-set-and-map
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (is (= 1 (:frame (mc/step! s nil))))
      (is (= 2 (:frame (mc/step! s #{:w}))))
      (is (= 3 (:frame (mc/step! s {:w true :a false :s false :d false}))))
      (finally
        (mc/close-session! s)))))

(deftest invalid-controls-rejected
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (doseq [controls [#{:x} {:w 1} 42 [:w :x]
                        {:held #{:x}} {:pressed #{:x}}
                        {:mouse {:bogus true}} {:pressed #{1 2}}]]
        (let [e (try
                  (mc/step! s controls)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
          (is (= :invalid-controls (:error (ex-data e)))
              (str "controls " (pr-str controls)))))
      (is (= 0 (:frame (mc/inspect s))))
      (finally
        (mc/close-session! s)))))

(def ^:private default-controls-map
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
   :mouse-middle-down false :mouse-middle-pressed false})

(deftest normalize-controls-covers-all-inputs
  (let [normalize @(ns-resolve 'goose.minecraft 'normalize-controls)]
    (is (= default-controls-map (normalize nil)))
    (is (= (assoc default-controls-map :w true :d true)
           (normalize {:w true :a false :s false :d true})))
    (is (= (-> default-controls-map
               (assoc :w true :d true :jump true :run true :sneak true
                      :look-left true :look-right true :look-up true :look-down true
                      :e-down true :e-pressed true
                      :help-pressed true :pause-pressed true :craft-pressed true
                      :save-pressed true :load-pressed true :screenshot-pressed true
                      :slot 3
                      :look-dx 5.0 :look-dy -2.0 :wheel 1.0
                      :pointer-x 100.0 :pointer-y 200.0 :pointer-active true
                      :mouse-left-down true :mouse-left-pressed true
                      :mouse-right-pressed true
                      :mouse-middle-down true))
           (normalize {:held #{:w :d :space :shift :ctrl :left :right :up :down :e}
                       :pressed #{:e :h :escape :c :f5 :f9 :f12 :3}
                       :mouse {:active? true :x 100.0 :y 200.0
                               :dx 5.0 :dy -2.0 :wheel 1.0
                               :left {:down true :pressed true}
                               :right {:down false :pressed true}
                               :middle {:down true :pressed false}}})))
    (is (= (assoc default-controls-map :w true)
           (normalize #{:w})))))

(defn- approx= [a b tol]
  (< (Math/abs (double (- a b))) tol))

(deftest keyboard-modifier-and-look-controls
  (testing "jump"
    (let [s (mc/open-session {:seed 10 :frames 120 :pause-on-blur? false})]
      (try
        (dotimes [_ 5] (mc/step! s nil))
        (let [start (:pose (mc/inspect s))
              peak (atom (:y start))]
          (dotimes [_ 40]
            (let [y (:y (:pose (mc/step! s {:held #{:space}})))]
              (swap! peak max y)))
          (is (> @peak (+ (:y start) 0.3))))
        (finally
          (mc/close-session! s)))))
  (testing "run is faster than walk, sneak is slower"
    (let [distance (fn [held]
                     (let [s (mc/open-session {:seed 10 :frames 60 :pause-on-blur? false})]
                       (try
                         (let [{:keys [x z]} (:pose (mc/inspect s))]
                           (dotimes [_ 10] (mc/step! s {:held held}))
                           (let [end (:pose (mc/inspect s))
                                 dx (- (:x end) x)
                                 dz (- (:z end) z)]
                             (Math/sqrt (+ (* dx dx) (* dz dz)))))
                         (finally
                           (mc/close-session! s)))))
          walk (distance #{:w})
          run (distance #{:w :shift})
          sneak (distance #{:w :ctrl})]
      (is (> walk 0.05))
      (is (> run walk))
      (is (< sneak walk))))
  (testing "arrow and mouse look"
    (let [s (mc/open-session {:seed 10 :frames 120 :pause-on-blur? false})]
      (try
        (let [p0 (:pose (mc/inspect s))
              _ (dotimes [_ 5] (mc/step! s {:held #{:right :up}}))
              p1 (:pose (mc/inspect s))]
          (is (> (:yaw p1) (+ (:yaw p0) 0.1)))
          (is (> (:pitch p1) (+ (:pitch p0) 0.08)))
          (let [p2 (:pose (mc/step! s {:mouse {:dx 100.0 :dy -40.0}}))]
            (is (approx= (+ (:yaw p1) 0.3) (:yaw p2) 1.0e-4))
            (is (approx= (+ (:pitch p1) 0.12) (:pitch p2) 1.0e-4))))
        (let [before (:pose (mc/inspect s))]
          (dotimes [_ 5] (mc/step! s {:held #{:left :down}}))
          (let [after (:pose (mc/inspect s))]
            (is (< (:yaw after) (:yaw before)))
            (is (< (:pitch after) (:pitch before)))))
        (finally
          (mc/close-session! s))))))

(deftest key-actions-mouse-buttons-wheel-and-slots
  (testing "help, craft, escape pause, and left-click resume"
    (let [s (mc/open-session {:seed 10 :frames 120 :pause-on-blur? false})]
      (try
        (is (true? (get-in (mc/inspect s) [:flags :help])))
        (is (false? (get-in (mc/step! s {:pressed #{:h}}) [:flags :help])))
        (is (true? (get-in (mc/step! s {:pressed #{:c}}) [:flags :crafting])))
        (is (false? (get-in (mc/step! s {:pressed #{:c}}) [:flags :crafting])))
        (is (true? (get-in (mc/step! s {:pressed #{:escape}}) [:flags :paused])))
        (is (false? (get-in (mc/step! s {:mouse {:left {:down true :pressed true}}})
                            [:flags :paused])))
        (finally
          (mc/close-session! s)))))
  (testing "wheel and number keys select slots"
    (let [s (mc/open-session {:seed 10 :frames 120 :pause-on-blur? false})]
      (try
        (is (= 0 (:selected (mc/inspect s))))
        (is (= 7 (:selected (mc/step! s {:mouse {:wheel 1.0}}))))
        (is (= 0 (:selected (mc/step! s {:mouse {:wheel -1.0}}))))
        (is (= 2 (:selected (mc/step! s {:pressed #{:3}}))))
        (finally
          (mc/close-session! s))))))

(deftest second-open-rejected
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (let [e (try
                (mc/open-session {:seed 11 :frames 30})
                nil
                (catch clojure.lang.ExceptionInfo e e))]
        (is (= :session-active (:error (ex-data e)))))
      (mc/close-session! s)
      (let [s2 (mc/open-session {:seed 11 :frames 30})]
        (try
          (is (= 0 (:frame (mc/inspect s2))))
          (finally
            (mc/close-session! s2))))
      (finally
        (mc/close-session! s)))))

(deftest wrong-thread-rejected
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (let [p (promise)]
        (future
          (deliver p (try
                       (mc/step! s nil)
                       nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (is (= {:error :wrong-thread} @p)))
      (let [p (promise)]
        (future
          (deliver p (try
                       (mc/inspect s)
                       nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (is (= {:error :wrong-thread} @p)))
      (is (= 0 (:frame (mc/inspect s))))
      (finally
        (mc/close-session! s)))))

(deftest closed-session-is-rejected
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (mc/close-session! s)
    (mc/close-session! s)
    (doseq [f [mc/inspect #(mc/step! % nil)]]
      (let [e (try
                (f s)
                nil
                (catch clojure.lang.ExceptionInfo e e))]
        (is (= :closed-session (:error (ex-data e))))))))

(defn- sh
  ([args] (sh (System/getProperty "user.dir") args))
  ([dir args]
   (let [proc (p/process args
                         {:dir dir
                          :extra-env {"GOOSE_GFX_HEADLESS" "1"}
                          :out :string
                          :err :string})
         exit (deref (future (.waitFor (:proc proc))) 30000 ::timeout)]
     (if (= exit ::timeout)
       (do (p/destroy-tree proc)
           {:exit ::timeout :out "" :err "timeout"})
       {:exit exit :out (str @(:out proc)) :err (str @(:err proc))}))))

(defn- preserve-png [f]
  (let [png (java.io.File. "mini_minecraft.png")
        existed? (.exists png)
        bytes (when existed?
                (java.nio.file.Files/readAllBytes (.toPath png)))]
    (try
      (f)
      (finally
        (if existed?
          (java.nio.file.Files/write
            (.toPath png) bytes (make-array java.nio.file.OpenOption 0))
          (.delete png))))))

(deftest wasd-moves-in-expected-direction
  (doseq [k [:w :s :a :d]]
    (let [s (mc/open-session {:seed 10 :frames 60})]
      (try
        (let [start (:pose (mc/inspect s))
              yaw (:yaw start)
              _ (dotimes [_ 12] (mc/step! s #{k}))
              end (:pose (mc/inspect s))
              dx (- (:x end) (:x start))
              dz (- (:z end) (:z start))
              ahead (+ (* dx (Math/sin yaw)) (* dz (- (Math/cos yaw))))
              right (+ (* dx (Math/cos yaw)) (* dz (Math/sin yaw)))]
          (is (> (+ (* dx dx) (* dz dz)) 0.04) (str "displacement for " k))
          (case k
            :w (is (> ahead 0.2) "W moves forward")
            :s (is (< ahead -0.2) "S moves backward")
            :d (is (> right 0.2) "D strafes right")
            :a (is (< right -0.2) "A strafes left")))
        (finally
          (mc/close-session! s))))))

(deftest frame-limit-stops-and-freezes-inspect
  (preserve-png
    (fn []
      (let [s (mc/open-session {:seed 10 :frames 2})]
        (try
          (let [a (mc/step! s nil)
                b (mc/step! s nil)]
            (is (= 1 (:frame a)))
            (is (= 2 (:frame b)))
            (is (false? (get-in b [:flags :running])))
            (is (= b (mc/inspect s)))
            (is (= b (mc/step! s nil))))
          (finally
            (mc/close-session! s)))))))

(deftest repeated-open-close-works
  (dotimes [_ 2]
    (let [s (mc/open-session {:seed 10 :frames 30})]
      (try
        (is (= 0 (:frame (mc/inspect s))))
        (is (= 1 (:frame (mc/step! s nil))))
        (finally
          (mc/close-session! s))))))

(deftest standalone-cli-runs-headless
  (preserve-png
    (fn []
      (let [{:keys [exit out err]}
            (sh ["bb" "-m" "goose.minecraft" "--seed" "10" "--frames" "1"])]
        (is (zero? exit) (str "stderr: " err))
        (is (re-find #"drew 1 frames; saved mini_minecraft.png: true" out)
            (str "stdout: " out " stderr: " err))))))

(defn- gfx-inject-focus!
  [focused?]
  (let [lib @(ns-resolve 'goose.minecraft.runtime 'library)
        inject-focus (ffi/cfn lib "gs_gfx_inject_focus" [:uint8] :uint8)]
    (inject-focus (if focused? 1 0))))

(defn- gfx-mouse-relative?
  []
  (let [lib @(ns-resolve 'goose.minecraft.runtime 'library)
        mouse-relative (ffi/cfn lib "gs_gfx_mouse_relative" [] :uint8)]
    (not (zero? (mouse-relative)))))

(deftest pause-on-blur-defaults-to-pausing-unfocused
  (let [s (mc/open-session {:seed 10 :frames 60})]
    (try
      (gfx-inject-focus! false)
      (let [state (mc/step! s nil)]
        (is (true? (get-in state [:flags :paused])))
        (is (true? (get-in state [:flags :running]))))
      (finally
        (mc/close-session! s)))))

(deftest pause-on-blur-false-runs-unfocused
  (let [s (mc/open-session {:seed 10 :frames 60 :pause-on-blur? false})]
    (try
      (gfx-inject-focus! false)
      (let [start (:pose (mc/inspect s))
            _ (dotimes [_ 12] (mc/step! s #{:w}))
            state (mc/inspect s)
            end (:pose state)
            dx (- (:x end) (:x start))
            dz (- (:z end) (:z start))]
        (is (false? (get-in state [:flags :paused])))
        (is (true? (get-in state [:flags :running])))
        (is (> (+ (* dx dx) (* dz dz)) 0.04)
            "W moves while the window is unfocused"))
      (finally
        (mc/close-session! s)))))

(deftest pause-on-blur-false-recaptures-mouse-after-focus-gain
  (let [s (mc/open-session {:seed 10 :frames 60 :pause-on-blur? false})]
    (try
      (is (gfx-mouse-relative?) "focused session starts with captured mouse")
      (gfx-inject-focus! false)
      (mc/step! s nil)
      (is (not (gfx-mouse-relative?)) "focus loss releases capture")
      (gfx-inject-focus! true)
      (mc/step! s nil)
      (is (gfx-mouse-relative?) "focus gain restores capture while playing")
      (finally
        (mc/close-session! s)))))

(deftest invalid-pause-on-blur-rejected
  (let [e (try
            (mc/open-session {:seed 10 :frames 30 :pause-on-blur? :yes})
            nil
            (catch clojure.lang.ExceptionInfo e e))]
    (is (= :invalid-opts (:error (ex-data e)))))
  (let [s (mc/open-session {:seed 10 :frames 30})]
    (try
      (is (= 0 (:frame (mc/inspect s))))
      (finally
        (mc/close-session! s)))))

(defn- delete-tree! [f]
  (when (.isDirectory f)
    (doseq [child (.listFiles f)]
      (delete-tree! child)))
  (.delete f))

(deftest repl-run-runs-the-game-loop
  (preserve-png
    (fn []
      (let [dir "target/mc_hot_reload_test"
            dir-file (java.io.File. dir)
            run! @(requiring-resolve 'goose.minecraft.repl/run!)
            watching? @(requiring-resolve 'goose.minecraft.repl/watching?)
            stop! @(requiring-resolve 'goose.minecraft.repl/stop-watch!)]
        (try
          (delete-tree! dir-file)
          (.mkdirs dir-file)
          (let [state (run! {:seed 10 :frames 4 :pause-on-blur? false
                             :reload-dirs [dir] :reload-output :quiet})]
            (is (= 4 (:frame state)))
            (is (false? (get-in state [:flags :running])))
            (is (false? (watching?))))
          (finally
            (stop!)
            (delete-tree! dir-file)))))))

(deftest repl-run-survives-source-reloads-while-running
  (preserve-png
    (fn []
      (let [dir "target/mc_hot_reload_loop"
            dir-file (java.io.File. dir)
            fixture (str dir "/driver.clj")
            marker (str dir "/reloaded.txt")
            source (java.io.File. "src/goose/minecraft.clj")
            original-mtime (.lastModified source)
            run! @(requiring-resolve 'goose.minecraft.repl/run!)
            watching? @(requiring-resolve 'goose.minecraft.repl/watching?)
            stop! @(requiring-resolve 'goose.minecraft.repl/stop-watch!)
            watched (promise)
            helper (future
                     (loop [n 0]
                       (when (and (< n 400) (not (watching?)))
                         (Thread/sleep 5)
                         (recur (inc n))))
                     (deliver watched (watching?))
                     (Thread/sleep 30)
                     (spit fixture
                           (str "(ns target.mc-hot-reload-loop.driver)\n"
                                "(defn version [] 2)\n"
                                "(defn after-ns-reload [] "
                                "  (spit \"" marker "\" \"ok\"))\n"))
                     (dotimes [i 3]
                       (Thread/sleep 80)
                       (.setLastModified source
                                         (+ (System/currentTimeMillis)
                                            (* 1000 (inc i)))))
                     :done)]
        (try
          (delete-tree! dir-file)
          (.mkdirs dir-file)
          (spit fixture "(ns target.mc-hot-reload-loop.driver)\n(defn version [] 1)\n")
          (require 'target.mc-hot-reload-loop.driver)
          (let [state (run! {:seed 10 :frames 5000 :pause-on-blur? false
                             :reload-dirs ["src" dir] :reload-output :quiet})]
            (is (= :done (deref helper 10000 :helper-timeout)))
            (is (true? (deref watched 0 false)))
            (is (= 2 ((resolve 'target.mc-hot-reload-loop.driver/version))))
            (is (.exists (java.io.File. marker)))
            (is (= 5000 (:frame state)))
            (is (false? (get-in state [:flags :running]))))
          (finally
            (future-cancel helper)
            (stop!)
            (.setLastModified source original-mtime)
            (delete-tree! dir-file)
            (remove-ns 'target.mc-hot-reload-loop.driver)))))))

(deftest repl-start-requires-main-thread
  (let [start! @(requiring-resolve 'goose.minecraft.repl/start!)
        result (future
                 (try
                   (start! {:seed 10 :frames 1 :nrepl-port-file false})
                   nil
                   (catch clojure.lang.ExceptionInfo e e)))]
    (is (= :wrong-thread (:error (ex-data (deref result 5000 :timeout)))))))

(defn- nrepl-eval
  [client code timeout-ms]
  (let [done (promise)
        values (atom [])]
    ((:eval client) code
     (fn [reply]
       (when (contains? reply :value)
         (swap! values conj (:value reply)))
       (when (some #{"done"} (:status reply))
         (deliver done true))))
    (when (not= true (deref done timeout-ms ::timeout))
      (throw (ex-info (str "nREPL eval timed out: " code) {:timeout true})))
    (last @values)))

(deftest repl-start-serves-nrepl-while-game-runs
  (preserve-png
    (fn []
      (let [dir "target/mc_nrepl_reload"
            dir-file (java.io.File. dir)
            fixture (str dir "/driver.clj")
            port-file (str dir "/port")
            port-file-obj (java.io.File. port-file)
            connect @(requiring-resolve 'babashka.nrepl.impl.client/connect)
            start! @(requiring-resolve 'goose.minecraft.repl/start!)
            watching? @(requiring-resolve 'goose.minecraft.repl/watching?)
            state @(requiring-resolve 'goose.minecraft.repl/state)
            session @(requiring-resolve 'goose.minecraft.repl/session)
            running? @(requiring-resolve 'goose.minecraft.repl/running?)
            helper
            (future
              (let [client (atom nil)]
                (try
                  (loop [n 0]
                    (when (and (< n 1000)
                               (or (not (.exists port-file-obj))
                                   (str/blank? (slurp port-file-obj))))
                      (Thread/sleep 10)
                      (recur (inc n))))
                  (let [port (Long/parseLong (str/trim (slurp port-file)))
                        c (connect {:host "127.0.0.1" :port port})]
                    (reset! client c)
                    (nrepl-eval c "(require '[goose.minecraft.repl :as repl])" 5000)
                    (let [frame (fn []
                                  (let [s (nrepl-eval
                                           c
                                           "(get-in (goose.minecraft.repl/state) [:frame])"
                                           5000)]
                                    (when (not= "nil" s)
                                      (Long/parseLong s))))
                          frame1 (loop [n 0]
                                   (let [f (frame)]
                                     (if (or (and f (> f 0)) (>= n 1000))
                                       f
                                       (do (Thread/sleep 5)
                                           (recur (inc n))))))
                          _ (Thread/sleep 60)
                          frame2 (frame)
                          _ (spit fixture
                                  "(ns target.mc-nrepl-reload.driver)\n(defn version [] 2)\n")
                          version (loop [n 0]
                                    (let [v (Long/parseLong
                                             (nrepl-eval c
                                                         "(target.mc-nrepl-reload.driver/version)"
                                                         5000))]
                                      (if (or (= 2 v) (>= n 200))
                                        v
                                        (do (Thread/sleep 20)
                                            (recur (inc n))))))
                          _ (nrepl-eval c
                                        "(do (goose.minecraft.repl/send! {:pressed #{:h}}) true)"
                                        5000)
                          help (loop [n 0]
                                 (let [v (nrepl-eval c
                                                     "(get-in (goose.minecraft.repl/state) [:flags :help])"
                                                     5000)]
                                   (if (or (= "false" v) (>= n 200))
                                     v
                                     (do (Thread/sleep 10)
                                         (recur (inc n))))))
                          _ (nrepl-eval c
                                        "(do (goose.minecraft.repl/send! {:pressed #{:3}}) true)"
                                        5000)
                          selected (loop [n 0]
                                     (let [v (Long/parseLong
                                              (nrepl-eval c
                                                          "(:selected (goose.minecraft.repl/state))"
                                                          5000))]
                                       (if (or (= 2 v) (>= n 200))
                                         v
                                         (do (Thread/sleep 10)
                                             (recur (inc n))))))
                          _ (nrepl-eval c
                                        "(do (goose.minecraft.repl/hold! #{:w :shift}) true)"
                                        5000)
                          pose1 (edn/read-string
                                 (nrepl-eval c
                                             "(select-keys (:pose (goose.minecraft.repl/state)) [:x :z])"
                                             5000))
                          _ (Thread/sleep 80)
                          pose2 (edn/read-string
                                 (nrepl-eval c
                                             "(select-keys (:pose (goose.minecraft.repl/state)) [:x :z])"
                                             5000))
                          _ (nrepl-eval c "(goose.minecraft.repl/hold! nil)" 5000)
                          dx (- (:x pose2) (:x pose1))
                          dz (- (:z pose2) (:z pose1))
                          session-ok (nrepl-eval
                                      c
                                      (str "(let [s (goose.minecraft.repl/session)] "
                                           "(boolean (and s (:ptr s) (:arena s) "
                                           "(= \"main\" (.getName (:thread s))) "
                                           "(not @(:closed? s)))))")
                                      5000)
                          running (nrepl-eval c "(goose.minecraft.repl/running?)" 5000)]
                      {:frame1 frame1 :frame2 frame2
                       :version version :running running
                       :session session-ok
                       :help help :selected selected
                       :distance (Math/sqrt (+ (* dx dx) (* dz dz)))}))
                  (catch Throwable t
                    {:error (str t)})
                  (finally
                    (when-let [c @client]
                      (try ((:close c)) (catch Throwable _ nil)))))))]
        (try
          (delete-tree! dir-file)
          (.mkdirs dir-file)
          (spit fixture "(ns target.mc-nrepl-reload.driver)\n(defn version [] 1)\n")
          (require 'target.mc-nrepl-reload.driver)
          (let [final (start! {:seed 10 :frames 12000 :pause-on-blur? false
                               :nrepl-port 0 :nrepl-port-file port-file
                               :reload-dirs ["src" dir] :reload-output :quiet})
                result (deref helper 15000 :helper-timeout)]
            (is (map? result) (str "helper: " result))
            (is (nil? (:error result)) (str "helper: " result))
            (is (> (:frame1 result) 0) (str "result: " result))
            (is (> (:frame2 result) (:frame1 result)) (str "result: " result))
            (is (= 2 (:version result)) (str "result: " result))
            (is (= "true" (:running result)) (str "result: " result))
            (is (= "true" (:session result)) (str "result: " result))
            (is (= "false" (:help result)) (str "result: " result))
            (is (= 2 (:selected result)) (str "result: " result))
            (is (> (:distance result) 0.05) (str "result: " result))
            (is (= 12000 (:frame final)))
            (is (= 12000 (:frame (state))))
            (is (nil? (session)))
            (is (false? (running?)))
            (is (false? (watching?)))
            (is (not (.exists port-file-obj))))
          (finally
            (delete-tree! dir-file)
            (remove-ns 'target.mc-nrepl-reload.driver)
            (when-let [stop! (requiring-resolve 'goose.minecraft.repl/stop-watch!)]
              (stop!))))))))

(deftest reloading-goose-minecraft-keeps-session-alive
  (let [form (str "(require '[goose.minecraft :as mc] '[clj-reload.core :as rr]) "
                  "(rr/init {:dirs [\"src\"] "
                  ":no-reload '#{goose.minecraft.runtime goose.minecraft.repl} "
                  ":output :quiet}) "
                  "(let [s (mc/open-session {:seed 10 :frames 60 :pause-on-blur? false})] "
                  "  (try "
                  "    (let [res (rr/reload {:only :all}) "
                  "          step! (resolve 'goose.minecraft/step!) "
                  "          inspect (resolve 'goose.minecraft/inspect) "
                  "          state (step! s #{:w})] "
                  "      (println :reloaded (contains? (set (:loaded res)) 'goose.minecraft)) "
                  "      (println :frame (:frame state) :inspect (:frame (inspect s)))) "
                  "    (finally ((resolve 'goose.minecraft/close-session!) s))))")
        {:keys [exit out err]} (sh ["bb" "-e" form])]
    (is (zero? exit) (str "stderr: " err " stdout: " out))
    (is (re-find #":reloaded true" out) out)
    (is (re-find #":frame 1 :inspect 1" out) out)))

(deftest watch-reports-startup-error-and-closes
  (let [watch! @(requiring-resolve 'goose.minecraft.repl/watch!)
        watching? @(requiring-resolve 'goose.minecraft.repl/watching?)
        stop! @(requiring-resolve 'goose.minecraft.repl/stop-watch!)
        closed (atom [])
        event {:type :error :error (ex-info "simulated watcher failure" {})}]
    (try
      (with-redefs [fw/watch (fn [_dirs cb _opts]
                               (cb event)
                               :fake-watcher)
                    fw/close (fn [w] (swap! closed conj w))]
        (let [e (try (watch! {:dirs ["src"] :output :quiet})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :watcher-error (:error (ex-data e)))
              (str "expected watcher error, got: " (pr-str e)))
          (is (= [:fake-watcher] @closed))
          (is (false? (watching?)))))
      (finally
        (stop!)))))

(deftest reload-before-watch-loads-prior-edits
  (let [dir "target/mc_reload_before_watch"
        dir-file (java.io.File. dir)
        fixture (str dir "/src/tnc/reload_probe.clj")
        script (str dir "/run.clj")]
    (try
      (delete-tree! dir-file)
      (.mkdirs (java.io.File. (str dir "/src/tnc")))
      (spit fixture "(ns tnc.reload-probe)\n(defn version [] 1)\n")
      (spit script
            (str "(require '[goose.minecraft.repl :as repl])\n"
                 "(require 'tnc.reload-probe)\n"
                 "(spit \"src/tnc/reload_probe.clj\"\n"
                 "      (str \"(ns tnc.reload-probe)\" (char 10)\n"
                 "           \"(defn version [] 2)\" (char 10)))\n"
                 "(Thread/sleep 20)\n"
                 "(println :before (tnc.reload-probe/version))\n"
                 "(repl/reload!)\n"
                 "(println :after (tnc.reload-probe/version))\n"))
      (let [{:keys [exit out err]}
            (sh dir ["bb" "-cp" (str "src" java.io.File/pathSeparator
                                     (cp/get-classpath))
                     "run.clj"])]
        (is (zero? exit) (str "stderr: " err " stdout: " out))
        (is (re-find #":before 1" out) (str "stdout: " out))
        (is (re-find #":after 2" out) (str "stdout: " out)))
      (finally
        (delete-tree! dir-file)))))

(deftest run-recovers-from-step-errors-and-keeps-pending-controls
  (let [dir "target/mc_step_error_recovery"
        dir-file (java.io.File. dir)
        calls (atom 0)
        seen (atom [])
        states (atom [])
        err (java.io.StringWriter.)]
    (try
      (delete-tree! dir-file)
      (.mkdirs dir-file)
      (with-redefs [mc/open-session (fn [_] :fake-session)
                    mc/close-session! (fn [_] nil)
                    mc/step! (fn [_ controls]
                               (swap! seen conj controls)
                               (let [n (swap! calls inc)]
                                 (swap! states conj (repl/state))
                                 (cond
                                   (= n 1)
                                   (do (repl/send! {:pressed #{:f5}})
                                       {:frame 1 :flags {:running true}})
                                   (<= n 3)
                                   (throw (ex-info "boom" {:error :boom}))
                                   :else
                                   {:frame n :flags {:running false}})))]
        (binding [*err* err]
          (let [final (repl/run! {:reload-dirs [dir] :reload-output :quiet})]
            (is (= {:frame 4 :flags {:running false}} final))
            (is (= 1 (:frame (nth @states 2))))
            (is (true? (:save-pressed (nth @seen 3))))
            (is (nil? (repl/last-error)))
            (is (= 1 (count (re-seq #"minecraft step! failed" (str err))))))))
      (finally
        (delete-tree! dir-file)))))

(deftest closed-session-ends-run-with-last-frame
  (let [dir "target/mc_closed_session_exit"
        dir-file (java.io.File. dir)
        calls (atom 0)
        closes (atom 0)]
    (try
      (delete-tree! dir-file)
      (.mkdirs dir-file)
      (with-redefs [mc/open-session (fn [_] :fake-session)
                    mc/close-session! (fn [_] (swap! closes inc))
                    mc/step! (fn [_ _]
                               (if (= 1 (swap! calls inc))
                                 {:frame 1 :flags {:running true}}
                                 (throw (ex-info "session is closed"
                                                 {:error :closed-session}))))]
        (let [final (repl/run! {:reload-dirs [dir] :reload-output :quiet})]
          (is (= 1 (:frame final)))
          (is (false? (repl/running?)))
          (is (nil? (repl/session)))
          (is (false? (repl/watching?)))
          (is (= 1 @closes))))
      (finally
        (delete-tree! dir-file)))))

(deftest stop-closes-session-and-ends-the-loop
  (let [dir "target/mc_stop_test"
        dir-file (java.io.File. dir)
        closed (atom false)
        frames (atom 0)]
    (try
      (delete-tree! dir-file)
      (.mkdirs dir-file)
      (with-redefs [mc/open-session (fn [_] :fake-session)
                    mc/close-session! (fn [_] (reset! closed true))
                    mc/step! (fn [_ _]
                               (when @closed
                                 (throw (ex-info "session is closed"
                                                 {:error :closed-session})))
                               {:frame (swap! frames inc)
                                :flags {:running true}})]
        (let [stopper (future
                        (loop [n 0]
                          (when (and (zero? @frames) (< n 1000))
                            (Thread/sleep 5)
                            (recur (inc n))))
                        (repl/stop!))
              final (repl/run! {:reload-dirs [dir] :reload-output :quiet})]
          (is (nil? (deref stopper 2000 :timeout)))
          (is @closed)
          (is (pos? (:frame final)))
          (is (false? (repl/running?)))
          (is (nil? (repl/session)))))
      (finally
        (delete-tree! dir-file)))))

(deftest failed-library-load-releases-session-lock
  (let [dir "target/mc_preinit_lock"
        dir-file (java.io.File. dir)
        src (str (System/getProperty "user.dir") "/src")
        form (str "(require '[goose.minecraft :as mc]) "
                  "(dotimes [i 2] "
                  "  (try (mc/open-session {:seed 1 :frames 2}) "
                  "       (catch Throwable t "
                  "         (println :attempt i (pr-str (ex-data t)) (ex-message t)))))")]
    (try
      (delete-tree! dir-file)
      (.mkdirs dir-file)
      (let [{:keys [exit out err]} (sh dir ["bb" "-cp" src "-e" form])]
        (is (zero? exit) (str "stderr: " err " stdout: " out))
        (is (not (re-find #":session-active" out)) (str "stdout: " out))
        (is (= 2 (count (re-seq #":attempt [01] \{:library" out)))
            (str "stdout: " out))
        (is (= 2 (count (re-seq #"cannot load library" out)))
            (str "stdout: " out)))
      (finally
        (delete-tree! dir-file)))))

(deftest cli-rejects-invalid-numeric-flags
  (preserve-png
    (fn []
      (let [{:keys [exit out err]}
            (sh ["bb" "-m" "goose.minecraft" "--seed" "abc" "--frames" "1"])]
        (is (not (zero? exit)) (str "stdout: " out " stderr: " err))
        (is (re-find #"invalid integer for --seed" (str out err))
            (str "stdout: " out " stderr: " err)))
      (let [{:keys [exit out err]}
            (sh ["bb" "-m" "goose.minecraft" "--seed" "--frames" "1"])]
        (is (not (zero? exit)) (str "stdout: " out " stderr: " err))
        (is (re-find #"invalid integer for --seed" (str out err))
            (str "stdout: " out " stderr: " err)))
      (let [target-dir (java.io.File. "target")
            port-file (str "target/mc_cli_port_" (System/nanoTime))]
        (.mkdirs target-dir)
        (try
          (let [{:keys [exit out err]}
                (sh ["bb" "nrepl-server" "--port" "abc" "--frames" "1"
                     "--port-file" port-file])]
            (is (not (zero? exit)) (str "stdout: " out " stderr: " err))
            (is (re-find #"invalid integer for --port" (str out err))
                (str "stdout: " out " stderr: " err)))
          (finally
            (.delete (java.io.File. port-file))))))))

(deftest failed-open-is-clean
  (let [form (str "(require '[goose.minecraft :as mc]) "
                  "(try (mc/open-session {:seed 1 :frames 2}) "
                  "(catch clojure.lang.ExceptionInfo e "
                  "(println (:error (ex-data e)))))")
        proc (p/process ["bb" "-e" form]
                        {:dir (System/getProperty "user.dir")
                         :extra-env {"GOOSE_GFX_HEADLESS" "1"
                                     "SDL_VIDEO_DRIVER" "invalid_driver_test"}
                         :out :string
                         :err :string})
        exit (deref (future (.waitFor (:proc proc))) 30000 ::timeout)]
    (if (= exit ::timeout)
      (do (p/destroy-tree proc)
          (is false "failed-open child timed out"))
      (let [out (str @(:out proc))
            err (str @(:err proc))]
        (is (zero? exit) (str "stderr: " err))
        (is (re-find #":open-failed" out) (str "stdout: " out " stderr: " err))))))
