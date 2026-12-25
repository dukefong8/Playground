(ns goose.minecraft-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [goose.minecraft :as mc]
            [goose.minecraft.control :as control]
            [goose.minecraft.filewatch :as fw]
            [goose.minecraft.repl :as repl]
            [goose.minecraft.runtime :as rt]
            [jolt.ffi :as ffi]
            [jolt.fs :as fs]
            [jolt.process :as p]
            [nrepl.core :as nrepl]))

;; C helpers exported by the gfx runtime inside libminecraft. The library is
;; loaded lazily by goose.minecraft.runtime/open-session; defcfn resolves the
;; symbols when these functions are called after a session is opened.
(ffi/defcfn ^:private gfx-inject-focus "gs_gfx_inject_focus" [:uint8] :uint8)
(ffi/defcfn ^:private gfx-mouse-relative "gs_gfx_mouse_relative" [] :uint8)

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
   :mouse-middle-down false :mouse-middle-pressed false
   :fly-pressed false})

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
    (is (= (assoc default-controls-map :fly-pressed true)
           (normalize {:pressed #{:f}})))
    (is (= (assoc default-controls-map :fly-pressed true)
           (normalize {:pressed #{:fly}})))
    (is (= (assoc default-controls-map :fly-pressed true)
           (normalize {:fly-pressed true})))
    (is (= (assoc default-controls-map :w true)
           (normalize #{:w})))))

(deftest hold-drops-one-shot-flight-toggle
  (let [held-atom (var-get (ns-resolve 'goose.minecraft.control 'held-controls))
        pending-atom (var-get (ns-resolve 'goose.minecraft.control 'pending-controls))
        old-held @held-atom
        old-pending @pending-atom]
    (try
      (control/hold! nil)
      (control/hold! {:fly-pressed true})
      (is (false? (:fly-pressed @held-atom)))
      (control/hold! {:pressed #{:f}})
      (is (false? (:fly-pressed @held-atom)))
      (reset! pending-atom nil)
      (control/send! {:pressed #{:f}})
      (is (true? (:fly-pressed @pending-atom)))
      (finally
        (reset! held-atom old-held)
        (reset! pending-atom old-pending)))))

(deftest normalize-controls-canonical-fast-path
  (let [normalize @(ns-resolve 'goose.minecraft 'normalize-controls)
        canonical (normalize #{:w})]
    (is (identical? canonical (normalize canonical)))))

(deftest step-skips-unchanged-controls-write
  (let [s (mc/open-session {:seed 10 :frames 30 :pause-on-blur? false})
        controls (mc/normalize-controls nil)
        writes (atom 0)
        write! ffi/write]
    (try
      (mc/step! s nil)
      (with-redefs [ffi/write (fn [& args]
                                (swap! writes inc)
                                (apply write! args))]
        (dotimes [_ 5] (rt/step! s controls))
        (is (= 0 @writes))
        (rt/step! s (assoc controls :w true))
        (is (= 1 @writes)))
      (finally
        (mc/close-session! s)))))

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

(deftest f-toggles-flight-with-held-movement-and-look
  (let [s (mc/open-session {:seed 10 :frames 600 :pause-on-blur? false})]
    (try
      (dotimes [_ 10] (mc/step! s nil))
      (let [start (:pose (mc/inspect s))]
        (is (true? (get-in (mc/inspect s) [:flags :grounded])))
        (mc/step! s {:pressed #{:f}})
        (let [p0 (:pose (mc/inspect s))]
          (is (= start p0))
          (dotimes [_ 30] (mc/step! s {:held #{:space :w}}))
          (let [state (mc/inspect s)
                pose (:pose state)
                dx (- (:x pose) (:x p0))
                dz (- (:z pose) (:z p0))
                yaw (:yaw p0)
                ahead (+ (* dx (Math/sin yaw)) (* dz (- (Math/cos yaw))))]
            (is (> (- (:y pose) (:y p0)) 1.5) "Space ascends while flying")
            (is (> ahead 0.5) "W moves forward while flying")
            (is (false? (get-in state [:flags :grounded]))))
          ;; Mouse look and slot selection stay active while flying.
          (let [p1 (:pose (mc/inspect s))
                p2 (:pose (mc/step! s {:mouse {:dx 100.0 :dy -40.0}}))]
            (is (approx= (+ (:yaw p1) 0.3) (:yaw p2) 1.0e-4))
            (is (approx= (+ (:pitch p1) 0.12) (:pitch p2) 1.0e-4)))
          (is (= 2 (:selected (mc/step! s {:pressed #{:3}}))))
          ;; F toggles flight off and gravity resumes.
          (let [peak (:y (:pose (mc/inspect s)))]
            (mc/step! s {:pressed #{:f}})
            (dotimes [_ 120] (mc/step! s nil))
            (let [state (mc/inspect s)]
              (is (< (:y (:pose state)) (- peak 1.0))
                  "player falls after landing")
              (is (true? (get-in state [:flags :grounded])))))))
      (finally
        (mc/close-session! s)))))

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
       {:exit exit :out (deref (:out proc) 30000 "") :err (deref (:err proc) 30000 "")}))))

(defn- preserve-png [f]
  (let [png "mini_minecraft.png"
        existed? (fs/exists? png)
        bytes (when existed? (fs/read-all-bytes png))]
    (try
      (f)
      (finally
        (if existed?
          (fs/write-bytes png bytes)
          (fs/delete-if-exists png))))))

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
            (sh ["jolt" "-m" "goose.minecraft" "--seed" "10" "--frames" "1"])]
        (is (zero? exit) (str "stderr: " err))
        (is (re-find #"drew 1 frames; saved mini_minecraft.png: true" out)
            (str "stdout: " out " stderr: " err))))))

(defn- gfx-inject-focus!
  [focused?]
  (gfx-inject-focus (if focused? 1 0)))

(defn- gfx-mouse-relative?
  []
  (not (zero? (gfx-mouse-relative))))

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

(defn- delete-tree! [dir]
  (when (fs/exists? dir)
    (fs/delete-tree dir)))

(deftest repl-run-runs-the-game-loop
  (preserve-png
    (fn []
      (let [dir "test/target/mc_hot_reload_test"]
        (try
          (delete-tree! dir)
          (fs/create-dirs dir)
          (let [state (repl/run! {:seed 10 :frames 4 :pause-on-blur? false
                                  :reload-dirs [dir] :reload-output :quiet})]
            (is (= 4 (:frame state)))
            (is (false? (get-in state [:flags :running])))
            (is (false? (repl/watching?))))
          (finally
            (repl/stop-watch!)
            (delete-tree! dir)))))))

(deftest repl-run-survives-source-reloads-while-running
  (preserve-png
    (fn []
      (let [dir "test/target/mc_hot_reload_loop"
            fixture (str dir "/driver.clj")
            marker (str dir "/reloaded.txt")
            source (java.io.File. "src/goose/minecraft.clj")
            original-mtime (.lastModified source)
            watched (promise)
            helper (future
                     (loop [n 0]
                       (when (and (< n 400) (not (repl/watching?)))
                         (Thread/sleep 5)
                         (recur (inc n))))
                     (deliver watched (repl/watching?))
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
          (delete-tree! dir)
          (fs/create-dirs dir)
          (spit fixture "(ns target.mc-hot-reload-loop.driver)\n(defn version [] 1)\n")
          (require 'target.mc-hot-reload-loop.driver)
          (let [state (repl/run! {:seed 10 :frames 5000 :pause-on-blur? false
                                  :reload-dirs ["src" dir] :reload-output :quiet})]
            (is (= :done (deref helper 10000 :helper-timeout)))
            (is (true? (deref watched 0 false)))
            (is (= 2 ((resolve 'target.mc-hot-reload-loop.driver/version))))
            (is (fs/exists? marker))
            (is (= 5000 (:frame state)))
            (is (false? (get-in state [:flags :running]))))
          (finally
            (future-cancel helper)
            (repl/stop-watch!)
            (.setLastModified source original-mtime)
            (delete-tree! dir)
            (remove-ns 'target.mc-hot-reload-loop.driver)))))))

(deftest run-on-main-without-loop-fails-fast
  (let [task (future
               (try (control/run-on-main! (fn [] :wrong))
                    :returned
                    (catch clojure.lang.ExceptionInfo e (ex-data e))))
        result (deref task 500 :timeout)]
    (is (= {:error :no-main-loop} result))))

(deftest main-thread-identity-not-name
  (let [entered (promise)
        release (promise)
        owner (atom nil)
        step-n (atom 0)]
    (with-redefs [mc/open-session (fn [_] (reset! owner (Thread/currentThread)) :fake-session)
                  mc/close-session! (fn [_] nil)
                  mc/step! (fn [_ _]
                             (let [n (swap! step-n inc)]
                               (if (= n 1)
                                 (do (deliver entered true)
                                     @release
                                     {:frame 1 :flags {:running true}})
                                 {:frame n :flags {:running false}})))]
      (let [loop-fut (future (control/run! {:seed 10 :frames 2}))]
        (is (deref entered 1000 false))
        (let [attempting (promise)
              worker (future
                       (try
                         (deliver attempting true)
                         (.setName (Thread/currentThread) "main")
                         (control/run-on-main! (fn [] (Thread/currentThread)))
                         (catch Throwable t t)))]
          (is (deref attempting 1000 false))
          (Thread/sleep 80)
          (deliver release true)
          (let [ran-on (deref worker 2000 :timeout)]
            (is (identical? ran-on @owner))
            (is (not (identical? ran-on (Thread/currentThread))))
            (is (not= :timeout (deref loop-fut 2000 :timeout)))))))))

(deftest queued-task-cancelled-on-interrupt
  (let [entered (promise)
        release (promise)
        ran (atom false)
        step-n (atom 0)]
    (with-redefs [mc/open-session (fn [_] :fake-session)
                  mc/close-session! (fn [_] nil)
                  mc/step! (fn [_ _]
                             (let [n (swap! step-n inc)]
                               (if (= n 1)
                                 (do (deliver entered true)
                                     @release
                                     {:frame 1 :flags {:running true}})
                                 {:frame n :flags {:running false}})))]
      (let [loop-fut (future (control/run! {:seed 10 :frames 2}))]
        (is (deref entered 1000 false))
        (let [attempting (promise)
              outcome (promise)
              worker (Thread.
                      (fn []
                        (deliver attempting true)
                        (deliver outcome
                                 (try
                                   (control/run-on-main! (fn [] (reset! ran true) :ok))
                                   (catch InterruptedException e :interrupted)
                                   (catch Throwable t t)))))]
          (.start worker)
          (is (deref attempting 1000 false))
          (Thread/sleep 80)
          (.interrupt worker)
          (is (= :interrupted (deref outcome 1000 :timeout)))
          (deliver release true)
          (deref loop-fut 2000 :timeout)
          (is (false? @ran)))))))

(deftest loop-shutdown-fails-pending-tasks-and-clears-queue
  (let [entered (promise)
        release (promise)
        ran (atom false)
        step-n (atom 0)]
    (with-redefs [mc/open-session (fn [_] :fake-session)
                  mc/close-session! (fn [_] nil)
                  mc/step! (fn [_ _]
                             (let [n (swap! step-n inc)]
                               (if (= n 1)
                                 (do (deliver entered true)
                                     @release
                                     {:frame 1 :flags {:running false}})
                                 {:frame n :flags {:running false}})))]
      (let [loop-fut (future (control/run! {:seed 10 :frames 1}))
            _ (future
                (when (deref entered 1000 false)
                  (Thread/sleep 100)
                  (deliver release true)))]
        (is (deref entered 1000 false))
        (is (= {:error :session-closed}
               (try
                 (control/run-on-main! (fn [] (reset! ran true) :ok))
                 (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (deref loop-fut 2000 :timeout)
        (with-redefs [mc/open-session (fn [_] :fake-session)
                      mc/close-session! (fn [_] nil)
                      mc/step! (fn [_ _] {:frame 1 :flags {:running false}})]
          (control/run! {:seed 10 :frames 1}))
        (is (false? @ran))))))

(deftest drain-budget-leaves-tasks-for-next-frame
  (let [entered (promise)
        release (promise)
        events (atom [])
        step-sizes (atom [])
        step-n (atom 0)]
    (with-redefs [mc/open-session (fn [_] :fake-session)
                  mc/close-session! (fn [_] nil)
                  mc/step! (fn [_ _]
                             (let [n (swap! step-n inc)]
                               (if (= n 1)
                                 (do (deliver entered true)
                                     @release
                                     {:frame 1 :flags {:running true}})
                                 (do (swap! step-sizes conj (count @events))
                                     {:frame n :flags {:running (< n 4)}}))))]
      (let [loop-fut (future (control/run! {:seed 10 :frames 100}))
            _ (is (deref entered 1000 false))
            workers (vec (for [i (range 20)]
                           (future
                             (control/run-on-main!
                              (fn [] (swap! events conj i))))))]
        (Thread/sleep 100)
        (deliver release true)
        (deref loop-fut 5000 :timeout)
        (doseq [w workers] (deref w 2000 :timeout))
        (is (= [8 16 20] @step-sizes))
        (is (= 20 (count @events)))))))

(deftest public-session-accessors-are-gone
  (is (nil? (ns-resolve 'goose.minecraft.control 'session)))
  (is (nil? (ns-resolve 'goose.minecraft.repl 'session)))
  (is (nil? (some-> (find-ns 'goose.minecraft.server) (ns-resolve 'session)))))

(deftest repl-start-requires-main-thread
  (let [result (future
                 (try
                   (repl/start! {:seed 10 :frames 1 :nrepl-port-file false})
                   nil
                   (catch clojure.lang.ExceptionInfo e e)))]
    (is (= :wrong-thread (:error (ex-data (deref result 5000 :timeout)))))))

(defn- nrepl-eval
  [client session code timeout-ms]
  (let [done (future
               (try
                 {:responses (nrepl/message client
                                            (cond-> {:op "eval" :code code}
                                              session (assoc :session session)))}
                 (catch Throwable t {:error t})))
        result (deref done timeout-ms ::timeout)]
    (when (= result ::timeout)
      (throw (ex-info (str "nREPL eval timed out: " code) {:timeout true})))
    (when-let [e (:error result)]
      (throw e))
    (let [responses (:responses result)
          err (some (fn [r]
                      (when (some #{"eval-error" "error"} (:status r))
                        r))
                    responses)]
      (when err
        (throw (ex-info (str "nREPL eval failed: " code)
                        {:response err})))
      (last (nrepl/response-values responses)))))

(deftest server-start-serves-streaming-nrepl
  (preserve-png
    (fn []
      (let [dir "test/target/mc_server_nrepl"
            port-file (str dir "/port")
            helper
            (future
              (let [client (atom nil)]
                (try
                  (loop [n 0]
                    (when (and (< n 1000)
                               (or (not (fs/exists? port-file))
                                   (str/blank? (slurp port-file))))
                      (Thread/sleep 10)
                      (recur (inc n))))
                  (let [port (parse-long (str/trim (slurp port-file)))
                        c (nrepl/connect "127.0.0.1" port)
                        session (nrepl/new-session c)]
                    (reset! client c)
                    (let [server-ok (nrepl-eval
                                     c session
                                     "(do (require '[goose.minecraft.server :as server]) true)"
                                     5000)
                          _ (nrepl-eval c session
                                        "(do (goose.minecraft.server/hold! nil) true)"
                                        5000)
                          pose-fn #(nrepl-eval
                                    c session
                                    "(select-keys (:pose (goose.minecraft.server/state)) [:x :z])"
                                    5000)
                          _ (loop [n 0]
                              (when (and (< n 200) (empty? (pose-fn)))
                                (Thread/sleep 10)
                                (recur (inc n))))
                          _ (nrepl-eval c session
                                        "(do (goose.minecraft.server/hold! #{:w :shift}) true)"
                                        5000)
                          pose1 (pose-fn)
                          _ (Thread/sleep 100)
                          pose2 (pose-fn)
                          responses (nrepl/message
                                     c {:op "eval" :session session
                                        :code (str "(do (print :chunk-a) (flush) "
                                                    "(Thread/sleep 80) "
                                                    "(print :chunk-b) (flush) :done)")})
                          outs (str/join "" (map #(or (:out %) "") responses))
                          value (last (nrepl/response-values responses))
                          _ (nrepl-eval c session
                                        "(do (goose.minecraft.server/hold! nil) true)"
                                        5000)
                          running (nrepl-eval c session
                                              "(goose.minecraft.server/running?)"
                                              5000)]
                      {:ok server-ok :pose1 pose1 :pose2 pose2
                       :outs outs :value value :running running}))
                  (catch Throwable t
                    {:error (str t)})
                  (finally
                    (when-let [c @client]
                      (try (nrepl/close c) (catch Throwable _ nil)))))))]
        (try
          (delete-tree! dir)
          (fs/create-dirs dir)
          (let [start! @(requiring-resolve 'goose.minecraft.server/start!)
                final (start! {:seed 10 :frames 20000 :pause-on-blur? false
                               :nrepl-port 0 :nrepl-port-file port-file})
                result (deref helper 15000 :helper-timeout)
                dx (when (map? result)
                     (when-let [x1 (get-in result [:pose1 :x])]
                       (- (get-in result [:pose2 :x]) x1)))
                dz (when (map? result)
                     (when-let [z1 (get-in result [:pose1 :z])]
                       (- (get-in result [:pose2 :z]) z1)))]
            (is (map? result) (str "helper: " result))
            (is (nil? (:error result)) (str "helper: " result))
            (is (true? (:ok result)) (str "result: " result))
            (is (and dx dz (> (+ (* dx dx) (* dz dz)) 0.05)) (str "result: " result))
            (is (re-find #":chunk-a" (:outs result)) (str "result: " result))
            (is (re-find #":chunk-b" (:outs result)) (str "result: " result))
            (is (= :done (:value result)) (str "result: " result))
            (is (true? (:running result)) (str "result: " result))
            (is (= 20000 (:frame final)))
            (is (not (fs/exists? port-file))))
          (finally
            (delete-tree! dir)))))))

(deftest concurrent-builder-and-flyer
  (preserve-png
    (fn []
      (let [dir "test/target/mc_concurrent"
            port-file (str dir "/port")
            helper
            (future
              (let [clients (atom [])]
                (try
                  (loop [n 0]
                    (when (and (< n 1000)
                               (or (not (fs/exists? port-file))
                                   (str/blank? (slurp port-file))))
                      (Thread/sleep 10)
                      (recur (inc n))))
                  (let [port (parse-long (str/trim (slurp port-file)))
                        open-client (fn []
                                      (let [c (nrepl/connect "127.0.0.1" port)
                                            session (nrepl/new-session c)]
                                        (swap! clients conj c)
                                        [c session]))
                        [c1 s1] (open-client)
                        [c2 s2] (open-client)
                        flyer (future
                                (try
                                  (loop [i 0
                                         runs []]
                                    (if (< i 5)
                                      (recur (inc i)
                                             (conj runs
                                                   (nrepl-eval
                                                    c1 s1
                                                    (str "(do (require '[goose.minecraft.player :as player]) "
                                                         "(player/fly! {:x 80.5 :y 60.0 :z 80.5 "
                                                         ":yaw 0.0 :pitch -0.2}) "
                                                         "(goose.minecraft.server/running?))")
                                                    5000)))
                                      {:runs runs}))
                                  (catch Throwable t {:error (str t)})))
                        builder (future
                                  (try
                                    (nrepl-eval
                                     c2 s2
                                     (str "(do (require '[goose.minecraft.world :as world]) "
                                          "(let [snap (world/snapshot) "
                                          "rev (:revision snap) "
                                          "new-rev (world/apply-edits! "
                                          "rev [{:x 12 :y 6 :z 12 :block :stone}]) "
                                          "stale (try (world/apply-edits! "
                                          "rev [{:x 12 :y 6 :z 12 :block :water}]) "
                                          "nil (catch clojure.lang.ExceptionInfo e "
                                          "(:error (ex-data e)))) "
                                          "block (world/block-at "
                                          "(world/snapshot) 12 6 12)] "
                                          "{:new-rev new-rev :stale stale :block block "
                                          ":running (goose.minecraft.server/running?)}))")
                                     5000)
                                    (catch Throwable t {:error (str t)})))]
                    {:fly (deref flyer 10000 :timeout)
                     :build (deref builder 10000 :timeout)})
                  (catch Throwable t
                    {:error (str t)})
                  (finally
                    (doseq [c @clients]
                      (try (nrepl/close c) (catch Throwable _ nil)))))))]
        (try
          (delete-tree! dir)
          (fs/create-dirs dir)
          (let [start! @(requiring-resolve 'goose.minecraft.server/start!)
                final (start! {:seed 10 :frames 30000 :pause-on-blur? false
                               :nrepl-port 0 :nrepl-port-file port-file})
                result (deref helper 15000 :helper-timeout)
                fly-result (when (map? result) (:fly result))
                build-result (when (map? result) (:build result))
                pose-y (get-in final [:pose :y])]
            (is (map? result) (str "helper: " result))
            (is (nil? (:error result)) (str "helper: " result))
            (is (map? fly-result) (str "fly: " fly-result))
            (is (nil? (:error fly-result)) (str "fly: " fly-result))
            (is (every? true? (:runs fly-result)) (str "fly: " fly-result))
            (is (map? build-result) (str "build: " build-result))
            (is (nil? (:error build-result)) (str "build: " build-result))
            (is (integer? (:new-rev build-result)) (str "build: " build-result))
            (is (= :stale-world (:stale build-result)) (str "build: " build-result))
            (is (= :stone (:block build-result)) (str "build: " build-result))
            (is (true? (:running build-result)) (str "build: " build-result))
            (is (= 30000 (:frame final)))
            (is (and (number? pose-y)
                     (< (Math/abs (- pose-y 60.0)) 0.01))
                (str "final pose: " (pr-str (:pose final))))
            (is (not (fs/exists? port-file))))
          (finally
            (delete-tree! dir)))))))

(deftest repl-start-serves-nrepl-while-game-runs
  (preserve-png
    (fn []
      (let [dir "test/target/mc_nrepl_reload"
            fixture (str dir "/driver.clj")
            port-file (str dir "/port")
            helper
            (future
              (let [client (atom nil)]
                (try
                  (loop [n 0]
                    (when (and (< n 1000)
                               (or (not (fs/exists? port-file))
                                   (str/blank? (slurp port-file))))
                      (Thread/sleep 10)
                      (recur (inc n))))
                  (let [port (parse-long (str/trim (slurp port-file)))
                        c (nrepl/connect "127.0.0.1" port)
                        session (nrepl/new-session c)]
                    (reset! client c)
                    (nrepl-eval c session "(require '[goose.minecraft.repl :as repl])" 5000)
                    (let [frame (fn []
                                  (let [s (nrepl-eval
                                           c session
                                           "(get-in (goose.minecraft.repl/state) [:frame])"
                                           5000)]
                                    (when (number? s) s)))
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
                                    (let [v (nrepl-eval c session
                                                        "(target.mc-nrepl-reload.driver/version)"
                                                        5000)]
                                      (if (or (= 2 v) (>= n 200))
                                        v
                                        (do (Thread/sleep 20)
                                            (recur (inc n))))))
                          _ (nrepl-eval c session
                                        "(do (goose.minecraft.repl/send! {:pressed #{:h}}) true)"
                                        5000)
                          help (loop [n 0]
                                 (let [v (nrepl-eval c session
                                                     "(get-in (goose.minecraft.repl/state) [:flags :help])"
                                                     5000)]
                                   (if (or (false? v) (>= n 200))
                                     v
                                     (do (Thread/sleep 10)
                                         (recur (inc n))))))
                          _ (nrepl-eval c session
                                        "(do (goose.minecraft.repl/send! {:pressed #{:3}}) true)"
                                        5000)
                          selected (loop [n 0]
                                     (let [v (nrepl-eval c session
                                                         "(:selected (goose.minecraft.repl/state))"
                                                         5000)]
                                       (if (or (= 2 v) (>= n 200))
                                         v
                                         (do (Thread/sleep 10)
                                             (recur (inc n))))))
                          _ (nrepl-eval c session
                                        "(do (goose.minecraft.repl/hold! #{:w :shift}) true)"
                                        5000)
                          pose1 (nrepl-eval c session
                                            "(select-keys (:pose (goose.minecraft.repl/state)) [:x :z])"
                                            5000)
                          _ (Thread/sleep 80)
                          pose2 (nrepl-eval c session
                                            "(select-keys (:pose (goose.minecraft.repl/state)) [:x :z])"
                                            5000)
                          _ (nrepl-eval c session "(goose.minecraft.repl/hold! nil)" 5000)
                          dx (- (:x pose2) (:x pose1))
                          dz (- (:z pose2) (:z pose1))
                          session-ok (nrepl-eval
                                      c session
                                      "(boolean (get-in (goose.minecraft.repl/state) [:flags :running]))"
                                      5000)
                          running (nrepl-eval c session "(goose.minecraft.repl/running?)" 5000)]
                      {:frame1 frame1 :frame2 frame2
                       :version version :running running
                       :session session-ok
                       :help help :selected selected
                       :distance (Math/sqrt (+ (* dx dx) (* dz dz)))}))
                  (catch Throwable t
                    {:error (str t)})
                  (finally
                    (when-let [c @client]
                      (try (nrepl/close c) (catch Throwable _ nil)))))))]
        (try
          (delete-tree! dir)
          (fs/create-dirs dir)
          (spit fixture "(ns target.mc-nrepl-reload.driver)\n(defn version [] 1)\n")
          (require 'target.mc-nrepl-reload.driver)
          (let [final (repl/start! {:seed 10 :frames 12000 :pause-on-blur? false
                                    :nrepl-port 0 :nrepl-port-file port-file
                                    :reload-dirs ["src" dir] :reload-output :quiet})
                result (deref helper 15000 :helper-timeout)]
            (is (map? result) (str "helper: " result))
            (is (nil? (:error result)) (str "helper: " result))
            (is (> (:frame1 result) 0) (str "result: " result))
            (is (> (:frame2 result) (:frame1 result)) (str "result: " result))
            (is (= 2 (:version result)) (str "result: " result))
            (is (true? (:running result)) (str "result: " result))
            (is (true? (:session result)) (str "result: " result))
            (is (false? (:help result)) (str "result: " result))
            (is (= 2 (:selected result)) (str "result: " result))
            (is (> (:distance result) 0.05) (str "result: " result))
            (is (= 12000 (:frame final)))
            (is (= 12000 (:frame (repl/state))))
            (is (false? (repl/running?)))
            (is (false? (repl/watching?)))
            (is (not (fs/exists? port-file))))
          (finally
            (delete-tree! dir)
            (remove-ns 'target.mc-nrepl-reload.driver)
            (repl/stop-watch!)))))))

(deftest reloading-goose-minecraft-keeps-session-alive
  (let [form (str "(require '[goose.minecraft :as mc] '[jolt.reload :as rr]) "
                  "(rr/init {:dirs [\"src\"] "
                  ":no-reload '#{goose.minecraft.runtime goose.minecraft.repl} "
                  ":no-unload '#{goose.minecraft} "
                  ":output :quiet}) "
                  "(let [s (mc/open-session {:seed 10 :frames 60 :pause-on-blur? false})] "
                  "  (try "
                  "    (let [res (rr/reload {:only :loaded}) "
                  "          step! (resolve 'goose.minecraft/step!) "
                  "          inspect (resolve 'goose.minecraft/inspect) "
                  "          state (step! s #{:w})] "
                  "      (println :reloaded (contains? (set (:loaded res)) 'goose.minecraft)) "
                  "      (println :frame (:frame state) :inspect (:frame (inspect s)))) "
                  "    (finally ((resolve 'goose.minecraft/close-session!) s))))")
        {:keys [exit out err]} (sh ["jolt" "-e" form])]
    (is (zero? exit) (str "stderr: " err " stdout: " out))
    (is (re-find #":reloaded true" out) out)
    (is (re-find #":frame 1 :inspect 1" out) out)))

(deftest watch-reports-startup-error-and-closes
  (let [closed (atom [])]
    (try
      (with-redefs [fw/watch (fn [dirs _]
                               (if (= dirs ["missing"])
                                 (throw (ex-info "simulated watcher failure" {}))
                                 :fake-watcher))
                    fw/close (fn [w] (swap! closed conj w))]
        (repl/watch! {:dirs ["src"] :output :quiet})
        (is (true? (repl/watching?)))
        (let [e (try (repl/watch! {:dirs ["missing"] :output :quiet})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :watcher-error (:error (ex-data e))))
          (is (= [:fake-watcher] @closed))
          (is (false? (repl/watching?)))))
      (finally
        (repl/stop-watch!)))))

(deftest reload-before-watch-loads-prior-edits
  (let [dir "target/mc_reload_before_watch"
        fixture (str dir "/src/tnc/reload_probe.clj")
        script (str dir "/run.clj")
        deps (str dir "/deps.edn")
        abs-src (str (System/getProperty "user.dir") "/src")]
    (try
      (delete-tree! dir)
      (fs/create-dirs (str dir "/src/tnc"))
      (spit deps (pr-str {:paths ["src" abs-src]}))
      (spit fixture "(ns tnc.reload-probe)\n(defn version [] 1)\n")
      (spit script
            (str "(require '[goose.minecraft.repl :as repl])\n"
                 "(require 'tnc.reload-probe)\n"
                 "(println :before (tnc.reload-probe/version))\n"
                 "(spit \"src/tnc/reload_probe.clj\"\n"
                 "      (str \"(ns tnc.reload-probe)\" (char 10)\n"
                 "           \"(defn version [] 2)\" (char 10)))\n"
                 "(Thread/sleep 20)\n"
                 "(repl/reload!)\n"
                 "(println :after ((resolve 'tnc.reload-probe/version)))\n"))
      (let [{:keys [exit out err]} (sh dir ["jolt" "run" "run.clj"])]
        (is (zero? exit) (str "stderr: " err " stdout: " out))
        (is (re-find #":before 1" out) (str "stdout: " out))
        (is (re-find #":after 2" out) (str "stdout: " out)))
      (finally
        (delete-tree! dir)))))

(deftest run-recovers-from-step-errors-and-keeps-pending-controls
  (let [dir "test/target/mc_step_error_recovery"
        calls (atom 0)
        seen (atom [])
        states (atom [])
        err (java.io.StringWriter.)]
    (try
      (delete-tree! dir)
      (fs/create-dirs dir)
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
        (delete-tree! dir)))))

(deftest closed-session-ends-run-with-last-frame
  (let [dir "test/target/mc_closed_session_exit"
        calls (atom 0)
        closes (atom 0)]
    (try
      (delete-tree! dir)
      (fs/create-dirs dir)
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
          (is (false? (repl/watching?)))
          (is (= 1 @closes))))
      (finally
        (delete-tree! dir)))))

(deftest stop-closes-session-and-ends-the-loop
  (let [dir "test/target/mc_stop_test"
        closed (atom false)
        frames (atom 0)]
    (try
      (delete-tree! dir)
      (fs/create-dirs dir)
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
          (is (false? (repl/running?)))))
      (finally
        (delete-tree! dir)))))

(deftest failed-library-load-releases-session-lock
  (let [dir "target/mc_preinit_lock"
        abs-src (str (System/getProperty "user.dir") "/src")
        form (str "(require '[goose.minecraft :as mc]) "
                  "(dotimes [i 2] "
                  "  (try (mc/open-session {:seed 1 :frames 2}) "
                  "       (catch Throwable t "
                  "         (println :attempt i (pr-str (ex-data t)) (ex-message t)))))")]
    (try
      (delete-tree! dir)
      (fs/create-dirs dir)
      (spit (str dir "/deps.edn") (pr-str {:paths [abs-src]}))
      (let [{:keys [exit out err]} (sh dir ["jolt" "-e" form])]
        (is (zero? exit) (str "stderr: " err " stdout: " out))
        (is (not (re-find #":session-active" out)) (str "stdout: " out))
        (is (= 2 (count (re-seq #":attempt [01] \{:library" out)))
            (str "stdout: " out))
        (is (= 2 (count (re-seq #"cannot load library" out)))
            (str "stdout: " out)))
      (finally
        (delete-tree! dir)))))

(deftest cli-rejects-invalid-numeric-flags
  (preserve-png
    (fn []
      (let [{:keys [exit out err]}
            (sh ["jolt" "-m" "goose.minecraft" "--seed" "abc" "--frames" "1"])]
        (is (not (zero? exit)) (str "stdout: " out " stderr: " err))
        (is (re-find #"invalid integer for --seed" (str out err))
            (str "stdout: " out " stderr: " err)))
      (let [{:keys [exit out err]}
            (sh ["jolt" "-m" "goose.minecraft" "--seed" "--frames" "1"])]
        (is (not (zero? exit)) (str "stdout: " out " stderr: " err))
        (is (re-find #"invalid integer for --seed" (str out err))
            (str "stdout: " out " stderr: " err)))
      (let [target-dir "test/target"
            port-file (str target-dir "/mc_cli_port_" (System/currentTimeMillis))]
        (fs/create-dirs target-dir)
        (try
          (let [{:keys [exit out err]}
                (sh ["jolt" "nrepl-server" "--port" "abc" "--frames" "1"
                     "--port-file" port-file])]
            (is (not (zero? exit)) (str "stdout: " out " stderr: " err))
            (is (re-find #"invalid integer for --port" (str out err))
                (str "stdout: " out " stderr: " err)))
          (finally
            (fs/delete-if-exists port-file)))))))

(deftest failed-open-is-clean
  (let [form (str "(require '[goose.minecraft :as mc]) "
                  "(try (mc/open-session {:seed 1 :frames 2}) "
                  "(catch clojure.lang.ExceptionInfo e "
                  "(println (:error (ex-data e)))))")
        proc (p/process ["jolt" "-e" form]
                        {:dir (System/getProperty "user.dir")
                         :extra-env {"GOOSE_GFX_HEADLESS" "1"
                                     "SDL_VIDEO_DRIVER" "invalid_driver_test"}
                         :out :string
                         :err :string})
        exit (deref (future (.waitFor (:proc proc))) 30000 ::timeout)]
    (if (= exit ::timeout)
      (do (p/destroy-tree proc)
          (is false "failed-open child timed out"))
      (let [out (deref (:out proc) 30000 "")
            err (deref (:err proc) 30000 "")]
        (is (zero? exit) (str "stderr: " err))
        (is (re-find #":open-failed" out) (str "stdout: " out " stderr: " err))))))
