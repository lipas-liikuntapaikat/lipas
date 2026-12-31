(ns lipas.backend.municipalities-test
  (:require [clojure.test :refer [deftest is testing]]
            [lipas.backend.gis :as gis]
            [lipas.backend.municipalities :as municipalities]
            [lipas.data.cities :as cities]))

(defn- fcoll [& geometries]
  {:type "FeatureCollection"
   :features (mapv (fn [g] {:type "Feature" :geometry g}) geometries)})

(defn- point [lon lat]
  {:type "Point" :coordinates [lon lat]})

(defn- inside-some-municipality? [lon lat]
  (boolean (seq (#'municipalities/intersecting (gis/->jts-point lon lat)))))

(deftest boundaries-cover-current-lipas-municipalities-test
  (let [municipalities (#'municipalities/read-municipalities)
        codes (set (map :city-code municipalities))]
    (is (= (count municipalities) (count codes))
        "one feature per municipality")
    (testing "every bundled code is an active LIPAS municipality, so results can be named and filtered"
      (is (empty? (remove (set (keys cities/by-city-code)) codes))))
    (testing "every active LIPAS municipality has a boundary"
      ;; Honkajoki merged into Kankaanpää at the start of 2021 but is still
      ;; marked active in lipas.data.cities.
      (is (= #{99} (set (remove codes (keys cities/by-city-code))))))))

(deftest point-in-a-municipality-test
  (doseq [[label lon lat code] [["Helsinki" 24.94 60.17 91]
                                ["Tampere" 23.76 61.50 837]
                                ["Jyväskylä" 25.73 62.24 179]
                                ["Oulu" 25.47 65.01 564]
                                ["Rovaniemi" 25.72 66.50 698]]]
    (testing label
      (is (= [code] (municipalities/city-codes (fcoll (point lon lat))))))))

(deftest point-off-the-generalized-coast-gets-the-nearest-test
  (testing "a point in Helsinki's waters, outside the generalized coastline"
    (is (not (inside-some-municipality? 24.96 60.13))
        "precondition: the 1:1 000 000 division leaves this point out")
    (is (= [91] (municipalities/city-codes (fcoll (point 24.96 60.13))))))

  (testing "open sea, farther than max-distance-m from any municipality"
    (is (= [] (municipalities/city-codes (fcoll (point 21.0 59.3)))))))

(deftest geometry-across-a-border-test
  (testing "an area lies in every municipality it touches, its interior point's first"
    ;; From Espoo across the border into central Helsinki; the interior
    ;; point (24.75, 60.17) is in Espoo.
    (let [codes (municipalities/city-codes
                  (fcoll {:type "Polygon"
                          :coordinates [[[24.55 60.165] [24.95 60.165] [24.95 60.175]
                                         [24.55 60.175] [24.55 60.165]]]}))]
      (is (= 49 (first codes)))
      (is (some #{91} codes))
      (is (apply distinct? codes))))

  (testing "a route crossing a border"
    (is (= #{91 49} (set (municipalities/city-codes
                           (fcoll {:type "LineString"
                                   :coordinates [[24.94 60.17] [24.70 60.20]]})))))))

(deftest several-features-test
  (is (= #{91 837} (set (municipalities/city-codes
                          (fcoll (point 24.94 60.17) (point 23.76 61.50)))))))

(deftest nothing-to-locate-test
  (is (= [] (municipalities/city-codes {:type "FeatureCollection" :features []})))
  (is (= [] (municipalities/city-codes nil))))
