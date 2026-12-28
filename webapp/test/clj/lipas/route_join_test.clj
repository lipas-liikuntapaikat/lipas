(ns lipas.route-join-test
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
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
      (is (= [{:key :travel-direction :first "start-to-end" :second "end-to-start" :must-choose? true}]
             (details {:travel-direction "start-to-end"} {:travel-direction "start-to-end"} true))))
    (testing "both ways or one way must be chosen"
      (is (= [{:key :travel-direction :first nil :second "end-to-start" :must-choose? true}]
             (details {} {:travel-direction "start-to-end"} true))))
    (testing "a classification only one part has is kept without asking, but told"
      (let [ds (details {:route-part-difficulty "2-easy"} {:itrs-technical "3"} false)]
        (is (= [{:key :itrs-technical :first nil :second "3" :must-choose? false}
                {:key :route-part-difficulty :first "2-easy" :second nil :must-choose? false}]
               ds))
        (is (= [:second :first] (map #(sut/chosen % {}) ds)))
        (is (= [:first :first] (map #(sut/chosen % {:itrs-technical :first}) ds)))
        (is (sut/decided? ds {}))))
    (testing "different classifications must be chosen between"
      (let [ds (details {:itrs-technical "2"} {:itrs-technical "3"} false)]
        (is (not (sut/decided? ds {})))
        (is (sut/decided? ds {:itrs-technical :second}))))))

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
             (sut/join before "first" "second" {:itrs-technical :second :travel-direction :second}))))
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

(def ^:private feature-ids ["first" "second" "x" "y" "z"])

(def ^:private activities
  (gen/let [routes (gen/vector (gen/vector-distinct (gen/elements feature-ids) {:max-elements 5}) 0 4)
            as-set? gen/boolean
            activity-k (gen/elements [:cycling :paddling :outdoor-recreation-routes])]
    {activity-k {:status "active"
                 :routes (vec (map-indexed
                                (fn [i fids]
                                  (cond-> {:id (str "route-" i) :route-name {:fi (str i)}}
                                    (seq fids) (assoc :fids (if as-set? (set fids) fids))))
                                routes))}
     :fishing {:status "active"}}))

(defn- all-fids [activities]
  (mapcat (comp set :fids) (mapcat :routes (vals activities))))

(defspec no-reference-is-left-dangling 200
  (prop/for-all [activities activities]
                (let [joined (sut/join-references activities "first" "second")]
                  (and (not-any? #{"second"} (all-fids joined))
                       (every? #(= (count %) (count (set %)))
                               (map :fids (mapcat :routes (vals joined))))
           ;; every route has the same parts as before, under their new ids
                       (= (map #(set (replace {"second" "first"} (vec (:fids %)))) (mapcat :routes (vals activities)))
                          (map #(set (:fids %)) (mapcat :routes (vals joined))))
           ;; and nothing else changes
                       (= (update-vals activities #(cond-> % (:routes %) (update :routes (partial map (fn [r] (dissoc r :fids))))))
                          (update-vals joined #(cond-> % (:routes %) (update :routes (partial map (fn [r] (dissoc r :fids)))))))))))

(defspec undoing-restores-references 200
  (prop/for-all [activities activities]
                (= activities
                   (-> activities
                       (sut/join-references "first" "second")
                       (sut/split-references (sut/route-fids activities) "first" "second")))))

(deftest split-references-after-changes-test
  (let [routes (fn [& fids]
                 {:cycling {:routes (vec (map-indexed (fn [i ids] {:id i :fids ids}) fids))}})
        before (routes ["second" "x"] ["first"] ["y"] ["second" "first" "x"])
        ;; after joining: 0 lost x, 1 got y, 2 got the joined part, 3 lost
        ;; it, and 4 is a new route with it
        after (routes ["first"] ["y" "first"] ["y" "first"] ["x"] ["first" "z"])]
    (is (= (routes ["second"] ["y" "first"] ["y" "first" "second"] ["x"] ["first" "second" "z"])
           (sut/split-references after (sut/route-fids before) "first" "second")))
    (testing "the parts stay in the order the route had them"
      (is (= (routes [] [] [] ["second" "first" "z"])
             (sut/split-references (routes [] [] [] ["first" "z"]) (sut/route-fids before) "first" "second"))))
    (testing "every reference is to a feature there is"
      (is (set/subset? (set (all-fids (sut/split-references after (sut/route-fids before) "first" "second")))
                       (set feature-ids))))))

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
