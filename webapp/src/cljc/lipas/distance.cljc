(ns lipas.distance
  "Lengths on the ground between WGS84 positions, and how to show them."
  (:require [clojure.string :as str]))

(defn metres-per-degree
  "[of-longitude of-latitude] in metres at latitude `lat`, on the WGS84
  ellipsoid."
  [lat]
  (let [phi (* lat (/ Math/PI 180))]
    [(+ (* 111412.84 (Math/cos phi)) (* -93.5 (Math/cos (* 3 phi))) (* 0.118 (Math/cos (* 5 phi))))
     (+ 111132.954 (* -559.822 (Math/cos (* 2 phi))) (* 1.175 (Math/cos (* 4 phi))))]))

(defn distance-m
  "Geodesic distance in metres between the [lon lat] positions `a` and `b`.

  Exact to less than a centimetre on a sports field and to 0.1 % over the
  length of Finland. On a sphere of the Earth's mean radius (turf, ol/sphere)
  lengths come out 0.2-0.4 % too short at these latitudes: 40 cm on a
  football field."
  [[lon1 lat1] [lon2 lat2]]
  (let [[kx ky] (metres-per-degree (/ (+ lat1 lat2) 2))
        dx (* (- lon2 lon1) kx)
        dy (* (- lat2 lat1) ky)]
    (Math/sqrt (+ (* dx dx) (* dy dy)))))

(defn length-m
  "Length in metres of the line through the [lon lat] `positions`."
  [positions]
  (reduce + 0 (map distance-m positions (rest positions))))

(defn- fixed
  "`x` (not negative) with `decimals` decimals, as a string."
  [x decimals decimal-separator]
  (let [scale (reduce * (repeat decimals 10))
        n (Math/round (* 1.0 x scale))
        digits (str (rem n scale))]
    (cond-> (str (quot n scale))
      (pos? decimals) (str decimal-separator
                           (str/join (repeat (- decimals (count digits)) "0"))
                           digits))))

(defn length-label
  "`m` metres for people: about as many digits as pointing at a map can give."
  [m locale]
  (let [separator (if (= :en locale) "." ",")]
    (cond
      (< m 99.95) (str (fixed m 1 separator) "\u00a0m")
      (< m 999.5) (str (fixed m 0 separator) "\u00a0m")
      (< m 9995) (str (fixed (/ m 1000) 2 separator) "\u00a0km")
      (< m 99950) (str (fixed (/ m 1000) 1 separator) "\u00a0km")
      :else (str (fixed (/ m 1000) 0 separator) "\u00a0km"))))
