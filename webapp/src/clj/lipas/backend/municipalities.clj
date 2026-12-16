(ns lipas.backend.municipalities
  "Which municipality a geometry lies in.

  LOIs carry no municipality of their own, unlike sports sites whose editors
  pick one. Search needs one for the region filter and for the municipality
  shown in results, so the LOI search index derives it from the geometry here.

  Boundaries: Statistics Finland (Tilastokeskus) `kunta1000k_2026`, the
  1:1 000 000 municipal division, licensed CC BY 4.0. They are bundled,
  trimmed to the municipality code and Finnish name and rounded to six
  decimals, in resources/municipalities/ — the README there says how to
  refresh them when municipalities merge."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [lipas.backend.gis :as gis])
  (:import [java.util.zip GZIPInputStream]
           [org.locationtech.jts.geom Envelope Geometry]
           [org.locationtech.jts.index.strtree STRtree]
           [org.wololo.jts2geojson GeoJSONReader]))

(def resource-path "municipalities/kunta1000k_2026.geojson.gz")

(def max-distance-m
  "How far outside every municipality a geometry may lie and still get the
  nearest one. The 1:1 000 000 division generalizes the coastline and leaves
  out small islands, so piers, landing spots and guest harbours in the
  archipelago often fall just outside it: on 2026-12 data, 12 % of point
  LOIs lay outside, nearly all within 1 km, the farthest (Utö) 10.6 km."
  15000)

(defn- read-municipalities []
  (with-open [in (-> resource-path io/resource io/input-stream GZIPInputStream.)]
    (let [reader (GeoJSONReader.)]
      (->> (json/parse-stream (io/reader in) true)
           :features
           (mapv (fn [{:keys [properties geometry]}]
                   {:city-code (:city-code properties)
                    :name (:name properties)
                    :geom (.read reader ^String (json/encode geometry))}))))))

(defn- build-index [municipalities]
  (let [tree (STRtree.)]
    (doseq [{:keys [^Geometry geom] :as m} municipalities]
      (.insert tree (.getEnvelopeInternal geom) m))
    (.build tree)
    tree))

;; Parsed on first use: about 300 polygons, well under a second.
(def ^:private index (delay (build-index (read-municipalities))))

(defn- query [^Envelope env]
  (.query ^STRtree @index env))

(defn- ->jts
  "JTS geometry of all the features of a GeoJSON FeatureCollection."
  ^Geometry [fcoll]
  (let [reader (GeoJSONReader.)
        geoms (->> fcoll
                   :features
                   (keep :geometry)
                   (map #(.read reader ^String (json/encode %))))]
    (when (seq geoms)
      (if (= 1 (count geoms))
        (first geoms)
        (.buildGeometry (.getFactory ^Geometry (first geoms)) geoms)))))

(defn- intersecting [^Geometry g]
  (->> (query (.getEnvelopeInternal g))
       (filter (fn [{:keys [^Geometry geom]}] (.intersects geom g)))))

(defn- distance-m
  "Shortest distance in meters between point `p` and geometry `g`."
  [^Geometry p ^Geometry g]
  (let [[a b] (gis/nearest-points p g)]
    (gis/haversine [(.-x a) (.-y a)] [(.-x b) (.-y b)])))

(defn- nearest-within [^Geometry p max-m]
  (let [lat (.getY p)
        dlat (/ max-m 111320.0)
        dlon (/ max-m (* 111320.0 (Math/cos (Math/toRadians lat))))
        env (doto (Envelope. (.getCoordinate p))
              (.expandBy dlon dlat))]
    (->> (query env)
         (map (fn [{:keys [geom] :as m}] (assoc m :distance-m (distance-m p geom))))
         (filter #(<= (:distance-m %) max-m))
         (sort-by :distance-m)
         first)))

(defn city-codes
  "City codes of the municipalities `fcoll` (a GeoJSON FeatureCollection in
  WGS84) lies in, the one holding its interior point first. An area or a
  route across a border lies in several.

  A geometry outside every municipality gets the nearest one within
  `max-distance-m`, else none: [] for open sea and for the empty collection."
  [fcoll]
  (if-let [g (->jts fcoll)]
    (let [p (.getInteriorPoint g)
          hits (intersecting g)
          primary (or (some (fn [{:keys [^Geometry geom] :as m}]
                              (when (.intersects geom p) m))
                            hits)
                      (first hits)
                      (nearest-within p max-distance-m))]
      (if primary
        (into [(:city-code primary)]
              (comp (map :city-code)
                    (remove #{(:city-code primary)})
                    (distinct))
              (sort-by :city-code hits))
        []))
    []))
