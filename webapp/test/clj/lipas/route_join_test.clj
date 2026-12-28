(ns lipas.route-join-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.distance :as distance]
            [lipas.route-join :as sut]))

;; About 50 m apart
(def a [25.000 62.0])
(def b [25.001 62.0])
(def c [25.002 62.0])
(def d [25.003 62.0])
(def e [25.004 62.0])

(deftest plan-test
  (testing "parts that meet"
    (is (= [a b c d] (:coordinates (sut/plan [a b] [b c d]))) "first's end, second's start")
    (is (= [a b c d] (:coordinates (sut/plan [a b] [d c b]))) "first's end, second's end")
    (is (= [a b c d] (:coordinates (sut/plan [c d] [a b c]))) "first's start, second's end")
    (is (= [a b c d] (:coordinates (sut/plan [c d] [c b a]))) "first's start, second's start")
    (is (= {:joint [b b] :gap-m 0} (select-keys (sut/plan [a b] [b c]) [:joint :gap-m]))))

  (testing "parts with a gap between them"
    (let [{:keys [coordinates joint gap-m]} (sut/plan [a b] [d c])]
      (is (= [a b c d] coordinates))
      (is (= [b c] joint))
      (is (< 52 gap-m 53)))
    (is (= [b c] (:joint (sut/plan [c d] [b a]))) "in the joined direction"))

  (testing "a few centimetres are no gap"
    (is (= [a b c] (:coordinates (sut/plan [a b] [[25.0010005 62.0] c])))))

  (testing "a closed loop is joined at the point it closes at"
    (let [loop-part [b [25.001 62.001] [25.002 62.001] c b]]
      (is (= (into [a] loop-part) (:coordinates (sut/plan [a b] loop-part))))
      (is (= (conj loop-part a) (:coordinates (sut/plan loop-part [b a]))))
      (is (= [c b] (:joint (sut/plan [e d c] loop-part))) "not at its closest point, c")))

  (testing "two halves of a loop make a loop"
    (is (= [a b c d a] (:coordinates (sut/plan [a b c] [c d a])))))

  (testing "a part meeting the middle of another is joined to its closest end"
    (let [{:keys [coordinates joint]} (sut/plan [a b c d] [[25.0011 62.001] b])]
      (is (= [b a] joint))
      (is (= [[25.0011 62.001] b a b c d] coordinates))))

  (testing "elevations"
    (is (= [[25 62 1] [25.1 62 2] [25.2 62 3]]
           (:coordinates (sut/plan [[25 62 1] [25.1 62 2]] [[25.2 62 3] [25.1 62 9]]))))
    (is (= [[25 62] [25.1 62] [25.2 62]]
           (:coordinates (sut/plan [[25 62 1] [25.1 62 2]] [[25.1 62] [25.2 62]])))
        "only when every position has one")))

(def ^:private position
  (gen/tuple (gen/double* {:min 24 :max 25 :NaN? false :infinite? false})
             (gen/double* {:min 62 :max 63 :NaN? false :infinite? false})))

(def ^:private line (gen/vector position 2 6))

(def ^:private two-lines
  "Lines that often meet, form loops or have an end in common."
  (gen/let [a line
            b line
            a-end (gen/elements [first peek])
            share (gen/elements [:none :start :end :both :loop])]
    [a (case share
         :none b
         :start (assoc b 0 (a-end a))
         :end (conj b (a-end a))
         :both (-> b (assoc 0 (peek a)) (conj (first a)))
         :loop (conj b (first b)))]))

(defspec plan-joins-the-closest-ends 300
  (prop/for-all [[a b] two-lines]
                (let [{:keys [coordinates joint gap-m first-coords second-coords first-to-second?]} (sut/plan a b)
                      distances (for [x [(first a) (peek a)] y [(first b) (peek b)]]
                                  (distance/distance-m x y))]
                  (and (< (abs (- gap-m (apply min distances))) 0.11)
                       (< (abs (- gap-m (apply distance/distance-m joint))) 0.11)
                       ;; the first part keeps its direction and every position
                       (= a first-coords)
                       (some #{second-coords} [b (vec (rseq b))])
                       (if first-to-second?
                         (= a (subvec coordinates 0 (count a)))
                         (= a (subvec coordinates (- (count coordinates) (count a)))))
                       (= (count coordinates) (cond-> (+ (count a) (count b)) (zero? gap-m) dec))
                       ;; nothing but the gap is added
                       (< (abs (- (distance/length-m coordinates)
                                  (distance/length-m a) (distance/length-m b) gap-m))
                          0.3)))))

(deftest differing-details-test
  (let [details (fn [a b reversed?] (sut/differing-details a b {:reversed? reversed?}))]
    (testing "what the parts agree on isn't asked"
      (is (empty? (details {:itrs-technical "2" :name "x"} {:itrs-technical "2" :name "y"} false)))
      (is (empty? (details {:travel-direction "start-to-end"} {:travel-direction "start-to-end"} false)))
      (is (empty? (details {:travel-direction nil} {} false))))
    (testing "reversing a part turns its travel direction"
      (is (empty? (details {:travel-direction "start-to-end"} {:travel-direction "end-to-start"} true)))
      (is (= [{:key :travel-direction :first "start-to-end" :second "end-to-start"}]
             (details {:travel-direction "start-to-end"} {:travel-direction "start-to-end"} true))))
    (testing "what only one part has differs too"
      (is (= [{:key :travel-direction :first nil :second "end-to-start"}]
             (details {} {:travel-direction "start-to-end"} true)))
      (is (= [{:key :itrs-technical :first nil :second "3"}
              {:key :route-part-difficulty :first "2-easy" :second nil}]
             (details {:route-part-difficulty "2-easy"} {:itrs-technical "3"} false))))
    (testing "everything that differs must be chosen by hand"
      (let [ds (details {:itrs-technical "2" :route-part-difficulty "2-easy"} {:itrs-technical "3"} false)
            undecided (fn [choices] (map :key (sut/undecided ds choices)))]
        (is (= [:itrs-technical :route-part-difficulty] (undecided nil)))
        (is (= [:route-part-difficulty] (undecided {:itrs-technical :second})))
        (is (= [] (undecided {:itrs-technical :second :route-part-difficulty :first})))))))

(defn- fcoll [& features]
  {:type "FeatureCollection"
   :features (vec (for [[id coords props] features]
                    {:type "Feature" :id id :properties props
                     :geometry {:type "LineString" :coordinates coords}}))})

(deftest join-test
  (let [before (fcoll ["x" [d e] {:name "Reitti"}]
                      ["second" [c b] {:name "Reitti" :itrs-technical "3" :travel-direction "start-to-end"}]
                      ["first" [a b] {:name "Reitti" :itrs-technical "2" :route-part-difficulty "2-easy"}])]
    (testing "the first part keeps its id and place"
      (is (= (fcoll ["x" [d e] {:name "Reitti"}]
                    ["first" [a b c] {:name "Reitti" :itrs-technical "3" :route-part-difficulty "2-easy"
                                      ;; from c to b, against the joined part
                                      :travel-direction "end-to-start"}])
             (sut/join before "first" "second" {:itrs-technical :second :travel-direction :second
                                                :route-part-difficulty :first}))))
    (testing "a value can be chosen away"
      (is (= {:name "Reitti" :itrs-technical "2"}
             (-> (sut/join before "first" "second"
                           {:itrs-technical :first :travel-direction :first :route-part-difficulty :second})
                 (sut/feature "first")
                 :properties))))
    (testing "without properties"
      (is (= {:id "first" :type "Feature" :geometry {:type "LineString" :coordinates [a b c]}}
             (-> {:features [{:id "first" :type "Feature" :geometry {:type "LineString" :coordinates [a b]}}
                             {:id "second" :type "Feature" :geometry {:type "LineString" :coordinates [b c]}}]}
                 (sut/join "first" "second" {})
                 (sut/feature "first")
                 (update :properties not-empty)
                 (->> (into {} (remove (comp nil? val)))))))))
  (is (nil? (sut/preview (fcoll ["first" [a b] {}]) "first" "second")))
  (is (nil? (sut/preview (fcoll ["first" [a b] {}]) "first" "first"))))

(deftest partial-routes-test
  (let [activities {:cycling {:routes [{:route-name {:fi "Molemmat"} :fids ["first" "second"]}
                                       {:route-name {:fi "Toinen"} :fids #{"second" "x"}}
                                       {:route-name {:fi "Eka"} :fids ["first"]}
                                       {:route-name {:fi "Muu"} :fids ["x"]}
                                       {:route-name {:fi "Tyhjä"}}]}
                    :fishing {:status "active"}}]
    (is (= [{:route-name {:fi "Toinen"} :part :second}
            {:route-name {:fi "Eka"} :part :first}]
           (sut/partial-routes activities "first" "second")))
    (is (empty? (sut/partial-routes {:cycling {:routes [{:fids ["first"]}]}} "first" "second"))
        "the only route has the whole site")
    (is (empty? (sut/partial-routes nil "first" "second")))))

(deftest split-test
  (let [f {:type "Feature" :id "a" :properties {:itrs-technical "2" :travel-direction "start-to-end"}
           :geometry {:type "LineString" :coordinates [a b d]}}
        coords (fn [halves] (map (comp :coordinates :geometry) halves))]
    (is (= [(assoc-in f [:geometry :coordinates] [a b c])
            (-> f (assoc :id "new") (assoc-in [:geometry :coordinates] [c d]))]
           (sut/split f 1 c "new")))
    (is (= [[a b] [b d]] (coords (sut/split f 0 b "new")) (coords (sut/split f 1 b "new"))) "at a corner")
    (testing "at an end, or closer to it than positions are saved"
      (is (nil? (sut/split f 0 a "new")))
      (is (nil? (sut/split f 1 d "new")))
      (is (nil? (sut/split f 2 d "new")))
      (is (nil? (sut/split f 0 [25.000001 62.0] "new"))))))

(defspec split-loses-nothing 300
  (prop/for-all [coords line
                 n gen/nat
                 t (gen/double* {:min 0 :max 1 :NaN? false})]
                (let [idx (mod n (dec (count coords)))
                      [[x1 y1] [x2 y2]] (subvec coords idx)
                      position [(+ x1 (* t (- x2 x1))) (+ y1 (* t (- y2 y1)))]
                      f {:id "a" :properties {:itrs-technical "2"} :geometry {:type "LineString" :coordinates coords}}
                      to-ends (map #(distance/length-m %) [(conj (subvec coords 0 (inc idx)) position)
                                                           (cons position (subvec coords (inc idx)))])
                      halves (sut/split f idx position "new")
                      [start end] (map (comp :coordinates :geometry) halves)]
                  (if (< (apply min to-ends) 0.5)
                    (nil? halves)
                    (and (= ["a" "new"] (map :id halves))
                         (every? #(= (:properties f) (:properties %)) halves)
                         (= position (peek start) (first end))
                         ;; the original positions, in order
                         (= (dedupe (remove #{position} coords))
                            (dedupe (remove #{position} (concat start end))))
                         (every? #(< 1 (count %)) [start end]))))))
