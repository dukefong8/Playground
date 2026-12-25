(ns goose.minecraft.world
  "Immutable world snapshots and revision-guarded batch edits."
  (:require [goose.minecraft.control :as control]
            [goose.minecraft.runtime :as runtime]
            [jolt.native :refer [native]]))

(def width 160)
(def height 64)
(def depth 160)
(def volume 1638400)
(def max-edits 4096)

(def block-keywords
  [:air :grass :dirt :stone :sand :wood :leaves :planks
   :cobble :coal :water :bedrock :lamp])

(def keyword->id (zipmap block-keywords (range)))

(defrecord WorldSnapshot
  [revision x0 y0 z0 width height depth blocks])

(defn- snapshot-value
  [revision x0 y0 z0 w h d blocks]
  (->WorldSnapshot revision x0 y0 z0 w h d blocks))

(defn snapshot
  "Return a coherent immutable copy of the whole world with its revision."
  []
  (let [[revision blocks] (control/run-on-main! runtime/world-snapshot)]
    (snapshot-value revision 0 0 0 width height depth blocks)))

(defn block-at
  "Return the block keyword at absolute world coordinates, or nil if outside
   the snapshot's bounds."
  [snapshot x y z]
  (when (and (integer? x) (integer? y) (integer? z))
    (let [lx (- x (:x0 snapshot))
          ly (- y (:y0 snapshot))
          lz (- z (:z0 snapshot))]
      (when (and (<= 0 lx (dec (:width snapshot)))
                 (<= 0 ly (dec (:height snapshot)))
                 (<= 0 lz (dec (:depth snapshot))))
        (let [idx (+ (* (+ (* ly (:depth snapshot)) lz)
                         (:width snapshot))
                     lx)]
          (nth block-keywords (int (aget ^bytes (:blocks snapshot) idx))))))))

(defn surface-y
  "Return the highest solid block y at world column (x, z), -1 if the column
   has no solid block, or nil if (x, z) is outside the snapshot."
  [snapshot x z]
  (when (and (integer? x) (integer? z))
    (let [px (:x0 snapshot) py (:y0 snapshot) pz (:z0 snapshot)
          pw (:width snapshot) ph (:height snapshot) pd (:depth snapshot)
          lx (- x px)
          lz (- z pz)]
      (when (and (<= 0 lx (dec pw)) (<= 0 lz (dec pd)))
        (let [blocks ^bytes (:blocks snapshot)
              y0 py
              y1 (+ py ph -1)]
          (native ^:hold-gc [^bytes blocks ^long pw ^long pd ^long lx ^long lz
                             ^long y0 ^long y1]
            (loop [y y1]
              (if (< y y0)
                -1
                (let [b (aget blocks (+ (* (+ (* y pd) lz) pw) lx))]
                  (if (or (= b 0) (= b 10))
                    (recur (dec y))
                    y))))))))))

(defn region
  "Return an immutable sub-view of snapshot using absolute world coordinates."
  [snapshot x0 y0 z0 sx sy sz]
  (when-not (and (integer? x0) (integer? y0) (integer? z0)
                 (integer? sx) (integer? sy) (integer? sz)
                 (pos? sx) (pos? sy) (pos? sz))
    (throw (ex-info "invalid region" {:error :invalid-region})))
  (let [px (:x0 snapshot) py (:y0 snapshot) pz (:z0 snapshot)
        pw (:width snapshot) ph (:height snapshot) pd (:depth snapshot)]
    (when-not (and (<= px x0) (<= py y0) (<= pz z0)
                   (<= (+ x0 sx) (+ px pw))
                   (<= (+ y0 sy) (+ py ph))
                   (<= (+ z0 sz) (+ pz pd)))
      (throw (ex-info "region outside snapshot" {:error :world-out-of-bounds})))
    (let [out (byte-array (* sx sy sz))
          src ^bytes (:blocks snapshot)
          off-x (- x0 px)
          off-y (- y0 py)
          off-z (- z0 pz)]
      (loop [y 0]
        (when (< y sy)
          (let [src-y (+ off-y y)]
            (loop [z 0]
              (when (< z sz)
                (let [src-row (+ (* (+ (* src-y pd) (+ off-z z)) pw) off-x)
                      dst-row (* (+ (* y sz) z) sx)]
                  (loop [x 0]
                    (when (< x sx)
                      (aset out (+ dst-row x) (aget src (+ src-row x)))
                      (recur (inc x)))))
                (recur (inc z)))))
          (recur (inc y))))
      (snapshot-value (:revision snapshot) x0 y0 z0 sx sy sz out))))

(defn- validate-edit!
  [edit i]
  (when-not (and (map? edit)
                 (= #{:x :y :z :block} (set (keys edit))))
    (throw (ex-info "malformed edit"
                    {:error :malformed-edits :index i :edit edit})))
  (let [{:keys [x y z block]} edit]
    (when-not (and (integer? x) (integer? y) (integer? z))
      (throw (ex-info "malformed edit coordinates"
                      {:error :malformed-edits :index i :edit edit})))
    (when-not (and (<= 0 x (dec width))
                   (<= 0 y (dec height))
                   (<= 0 z (dec depth)))
      (throw (ex-info "edit coordinate out of bounds"
                      {:error :world-out-of-bounds :index i :edit edit})))
    (when-not (contains? keyword->id block)
      (throw (ex-info "invalid block keyword"
                      {:error :invalid-block :index i :edit edit})))
    (get keyword->id block)))

(defn apply-edits!
  "Apply a batch of {:x :y :z :block} edits guarded by revision. Returns the
   new world revision. All edits in a batch are atomic."
  [revision edits]
  (when-not (integer? revision)
    (throw (ex-info "revision must be an integer"
                    {:error :malformed-edits :revision revision})))
  (let [edits (vec (or edits []))
        n (count edits)]
    (when (> n max-edits)
      (throw (ex-info "too many edits in one batch"
                      {:error :too-many-edits :count n :max max-edits})))
    (let [xyz (int-array (* 3 n))
          blocks (byte-array n)]
      (doseq [[i edit] (map-indexed vector edits)]
        (let [id (validate-edit! edit i)
              base (* i 3)]
          (aset xyz base (int (:x edit)))
          (aset xyz (inc base) (int (:y edit)))
          (aset xyz (+ base 2) (int (:z edit)))
          (aset blocks i (byte id))))
      (control/run-on-main!
       (fn []
         (runtime/world-apply! revision xyz blocks))))))