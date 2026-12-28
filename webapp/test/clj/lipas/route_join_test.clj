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
    (testing "a form open meanwhile may have brought the second part back"
      (is (= (routes ["first" "second" "x"])
             (sut/split-references (routes ["first" "second" "x"]) {} "first" "second"))))))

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

;;; Undo history ;;;

;; The map as the events in lipas.ui.map.events keep it: the ids of the
;; current features, the undo history and the activities.

(defn- change [{:keys [features] :as state} new-features]
  (-> state
      (assoc :features new-features)
      (update-in [:history :undo-stack] conj features)
      (update :history sut/forget-redo)))

(defn- move [{:keys [features] :as state} from to]
  (if-let [new-features (peek (get-in state [:history from]))]
    (let [[history activities] (sut/sync-joins (-> (:history state)
                                                   (update from pop)
                                                   (update to conj features))
                                               (:activities state))]
      (assoc state :features new-features :history history :activities activities))
    state))

(defn- nth-of [coll n]
  (when (seq coll) (nth (vec (sort coll)) (mod n (count coll)))))

(defn- step
  [{:keys [features activities] :as state} [op & [a b]]]
  (let [a (or a 0)
        b (or b 0)
        part-1 (nth-of features a)
        part-2 (nth-of (disj features part-1) b)]
    (case op
      :draw (-> (change state (conj features (str "f" (:drawn state))))
                (update :drawn inc))
      :delete (if part-1 (change state (disj features part-1)) state)
      :join (if part-2
              (-> state
                  (assoc :activities (sut/join-references activities part-1 part-2))
                  (update :history sut/add-join activities part-1 part-2)
                  (change (disj features part-2)))
              state)
      :undo (move state :undo-stack :redo-stack)
      :redo (move state :redo-stack :undo-stack)
      ;; as when the form of a route is accepted
      :edit-route (let [fids (into #{} (keep #(nth-of features %)) [a b])]
                    (cond-> state
                      (seq fids) (assoc-in [:activities :cycling :routes (mod a 3)]
                                           {:id (mod a 3) :fids fids}))))))

(def ^:private start
  {:features #{"a" "b" "c"}
   :drawn 0
   :history {:undo-stack '() :redo-stack '()}
   :activities {:cycling {:routes [{:id 0 :fids ["a" "b"]} {:id 1 :fids ["b" "c"]} {:id 2 :fids ["c"]}]}}})

(defn- steps [& ops]
  (gen/vector (gen/tuple (gen/elements ops) gen/nat gen/nat) 0 25))

(defn- fid-sets [state]
  (map (comp set :fids) (get-in state [:activities :cycling :routes])))

(deftest undoing-past-the-drawing-of-a-part-test
  (let [draw-b-and-join (fn [state]
                          (-> (step state [:draw])
                              (step [:join 0 1])))
        route #(assoc-in % [:activities :cycling :routes] [{:id 0 :fids ["a"]}])
        fids #(get-in % [:activities :cycling :routes 0 :fids])
        undone (-> {:features #{"a"}
                    :drawn 0
                    :history {:undo-stack '() :redo-stack '()}
                    :activities {:cycling {:routes []}}}
                   draw-b-and-join
                   (step [:undo])
                   (step [:undo])
                   route)]
    (is (= #{"a"} (:features undone)))
    (testing "drawing the part again doesn't touch a route added meanwhile"
      (is (= ["a"] (fids (step undone [:redo])))))
    (testing "nor does joining again, or undoing that"
      (let [rejoined (-> undone (step [:redo]) (step [:redo]))]
        (is (= ["a"] (fids rejoined)))
        (is (= ["a"] (fids (step rejoined [:undo]))))))))

(defspec history-restores-references 500
  ;; Each state of the map has its references, however it is reached
  (prop/for-all [ops (steps :draw :delete :join :join :undo :undo :redo)]
                (loop [state start
                       seen {0 (:activities start)}
                       [op & ops] ops]
                  (if-not op
                    true
                    (let [new-state (step state op)
                          depth (count (get-in new-state [:history :undo-stack]))
                          moved? (#{:undo :redo} (first op))]
                      (and (or (not moved?)
                               (= (map (comp set :fids) (get-in seen [depth :cycling :routes]))
                                  (fid-sets new-state)))
                           (recur new-state (assoc seen depth (:activities new-state)) ops)))))))

(defspec history-with-route-edits 500
  (prop/for-all [ops (steps :draw :delete :join :join :undo :undo :redo :redo :edit-route :edit-route)]
                (loop [state start
                       [op & ops] ops]
                  (if-not op
                    true
                    (let [new-state (step state op)
                          there-and-back (case (when (not= state new-state) (first op))
                                           :undo (step new-state [:redo])
                                           :redo (step new-state [:undo])
                                           nil)]
                      (and
                        ;; no route gets a reference to a part that isn't there ...
                        (every? true?
                                (map (fn [before after]
                                       (set/subset? (set/difference after before) (:features new-state)))
                                     (fid-sets state) (fid-sets new-state)))
                        ;; ... or loses one to a part that is and was there
                        (or (= :edit-route (first op))
                            (every? true?
                                    (map (fn [before after]
                                           (empty? (set/difference (set/intersection before (:features state) (:features new-state))
                                                                   after
                                                                   ;; undoing a join may give the route the other part instead
                                                                   (into #{} (map :first-id) (get-in state [:history :joins])))))
                                         (fid-sets state) (fid-sets new-state))))
                        ;; or the same one twice
                        (every? #(or (empty? %) (apply distinct? %))
                                (map :fids (get-in new-state [:activities :cycling :routes])))
                        (or (nil? there-and-back)
                            (= (fid-sets state) (fid-sets there-and-back)))
                        (recur new-state ops)))))))
