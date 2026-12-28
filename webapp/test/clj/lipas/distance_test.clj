(ns lipas.distance-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.distance :as sut]))

(defn- close? [expected actual tolerance]
  (< (abs (- expected actual)) tolerance))

(deftest distance-m-test
  ;; Expected values: Vincenty's inverse formula on WGS84, itself checked
  ;; against Geoscience Australia's Flinders Peak - Buninyong (54972.271 m)
  (testing "a side of a sports field, to the centimetre"
    (is (close? 100.3046 (sut/distance-m [25.7473 62.2426] [25.7473 62.2435]) 0.01))
    (is (close? 103.9623 (sut/distance-m [25.7473 62.2426] [25.7493 62.2426]) 0.01))
    (is (close? 127.9104 (sut/distance-m [27.0 69.9] [27.003 69.9005]) 0.01)))
  (testing "long distances, to 0.1 %"
    (is (close? 160849 (sut/distance-m [24.9414 60.1719] [23.7731 61.4981]) 160))
    (is (close? 1165876 (sut/distance-m [22.9681 59.8236] [27.8486 70.0825]) 1165))))

(deftest length-m-test
  (is (zero? (sut/length-m [])))
  (is (zero? (sut/length-m [[25 62]])))
  (is (close? (+ 100.3046 103.9623)
              (sut/length-m [[25.7473 62.2435] [25.7473 62.2426] [25.7493 62.2426]])
              0.02)))

(def ^:private position
  (gen/tuple (gen/double* {:min 19 :max 32 :NaN? false :infinite? false})
             (gen/double* {:min 59 :max 70.5 :NaN? false :infinite? false})))

(defspec length-doesnt-depend-on-direction 100
  (prop/for-all [positions (gen/vector position 0 6)]
                (close? (sut/length-m positions) (sut/length-m (reverse positions)) 1e-6)))

(deftest length-label-test
  (are [m label] (= label (sut/length-label m :fi))
    0 "0,0\u00a0m"
    9.04 "9,0\u00a0m"
    67.96 "68,0\u00a0m"
    99.94 "99,9\u00a0m"
    99.96 "100\u00a0m"
    105.4 "105\u00a0m"
    999.4 "999\u00a0m"
    999.6 "1,00\u00a0km"
    1053 "1,05\u00a0km"
    9994 "9,99\u00a0km"
    9996 "10,0\u00a0km"
    42195 "42,2\u00a0km"
    123456 "123\u00a0km")
  (is (= "1.05\u00a0km" (sut/length-label 1053 :en)))
  (is (= "1,05\u00a0km" (sut/length-label 1053 :se))))
