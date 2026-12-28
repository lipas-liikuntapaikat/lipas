(ns lipas.route-parts-test
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.route-join :as route-join]
            [lipas.route-parts :as sut]))

(defn- fcoll [ids]
  {:type "FeatureCollection"
   :features (vec (for [id ids] {:type "Feature" :id id}))})

(defn- routes [& fids]
  {:cycling {:routes (vec (map-indexed (fn [i ids] {:id i :fids ids}) fids))}
   :fishing {:status "active"}})

(defn- fids [state]
  (mapv :fids (get-in state [:activities :cycling :routes])))

;; The map as the events in lipas.ui.map.events keep it: the current
;; geometries, the undo history and the activities.

(defn- site [ids activities]
  {:geoms (fcoll ids) :history nil :activities activities})

(defn- change
  ([state ids] (change state ids nil))
  ([{:keys [geoms history activities]} ids became]
   (let [new-geoms (fcoll ids)
         [history activities] (sut/change history activities geoms new-geoms became)]
     {:geoms new-geoms :history history :activities activities})))

(defn- move [{:keys [geoms] :as state} from to]
  (if-let [new-geoms (peek (get-in state [:history from]))]
    (let [[history activities] (sut/sync-references (-> (:history state)
                                                        (update from pop)
                                                        (update to conj geoms))
                                                    (:activities state))]
      {:geoms new-geoms :history history :activities activities})
    state))

(defn- undo [state] (move state :undo-stack :redo-stack))
(defn- redo [state] (move state :redo-stack :undo-stack))

(defn- edit-routes [state & fids]
  (assoc state :activities (apply routes fids)))

(deftest join-test
  (let [before (site ["a" "b" "x"] (routes ["b" "x"] ["a"] ["x"] #{"a" "b" "x"}))
        joined (change before ["a" "x"] (route-join/became "a" "b"))]
    (is (= [["a" "x"] ["a"] ["x"] #{"a" "x"}] (update (fids joined) 3 set)))
    (is (= (:activities before) (:activities (undo joined))))
    (is (= (:activities joined) (:activities (redo (undo joined)))))
    (testing "undone after the routes have been edited, each gets the parts it had, or both"
      (is (= [["b"] ["a" "z"] ["a" "b"] [] ["a" "b" "z"]]
             (-> (edit-routes joined ["a"] ["a" "z"] ["a"] [] ["a" "z"])
                 undo
                 fids))))))

(deftest split-test
  (let [before (site ["a" "x"] (routes ["x" "a"] ["a"] ["x"] #{"a"}))
        split (change before ["a" "b" "x"] {"a" ["a" "b"]})]
    (is (= [["x" "a" "b"] ["a" "b"] ["x"] #{"a" "b"}] (update (fids split) 3 set)))
    (is (= (:activities before) (:activities (undo split))))
    (is (= (:activities split) (:activities (redo (undo split)))))
    (testing "joined back"
      (let [joined (change split ["a" "x"] (route-join/became "a" "b"))]
        (is (= (map set (fids before)) (map set (fids joined))))
        (is (= (:activities split) (:activities (undo joined))))))
    (testing "undone after the routes have been edited, one with either half gets the whole part"
      (let [edited (edit-routes split ["b"] ["x" "b"] ["x" "a" "b"] ["x"])]
        (is (= [["a"] ["x" "a"] ["x" "a"] ["x"]] (fids (undo edited))))
        (is (= (:activities edited) (:activities (redo (undo edited)))))))))

(deftest remove-test
  (let [before (site ["a" "b"] (routes ["b" "a"] ["b"] ["a"] nil))
        removed (change before ["a"])]
    (testing "a route left without parts is kept"
      (is (= [["a"] [] ["a"] nil] (fids removed))))
    (is (= (:activities before) (:activities (undo removed))))
    (is (= (:activities removed) (:activities (redo (undo removed)))))
    (testing "undone after the routes have been edited"
      (is (= [["a" "z" "b"] ["a" "b"] ["z"]]
             (fids (undo (edit-routes removed ["a" "z"] ["a"] ["z"]))))))
    (testing "everything replaced, as when importing"
      (let [replaced (change before ["c"])]
        (is (= [[] [] [] nil] (fids replaced)))
        (is (= (:activities before) (:activities (undo replaced))))))))

(deftest draw-test
  (let [drawn (-> (site ["a"] (routes ["a"] ["a"]))
                  (change ["a" "b"])
                  (edit-routes ["a" "b"] ["a"]))]
    (testing "a route can't keep a part whose drawing is undone"
      (is (= [["a"] ["a"]] (fids (undo drawn))))
      (is (= [["a" "b"] ["a"]] (fids (redo (undo drawn))))))))

(deftest saved-dangling-references-test
  (let [before (site ["a" "b"] (routes ["gone" "a" "b"] ["gone"]))
        removed (change before ["a"])]
    (is (= [["gone" "a"] ["gone"]] (fids removed)) "stay as they were")
    (is (= (:activities before) (:activities (undo removed))))))

(deftest no-change-test
  (let [undone (-> (site ["a"] (routes ["a"])) (change ["a" "b"]) undo)]
    (is (= undone (change undone ["a"])) "nothing to undo, and redo still works")
    (is (nil? (seq (:undo-stack (:history (change {} ["a"]))))) "the first geometry of a new site")))

(defn- move-twice
  "Two steps before the references are synced"
  [{:keys [geoms history activities]} from to]
  (let [[first-geoms second-geoms] (reverse (take-last 2 (reverse (get history from))))
        [history activities] (sut/sync-references (-> history
                                                      (update from (comp pop pop))
                                                      (update to conj geoms first-geoms))
                                                  activities)]
    {:geoms second-geoms :history history :activities activities}))

(deftest many-at-once-test
  (let [before (site ["a" "b" "c"] (routes ["b" "c"] ["b"]))
        after (-> before
                  (change ["a" "c"] (route-join/became "a" "b"))
                  (change ["c"]))
        undone (move-twice after :undo-stack :redo-stack)
        redone (move-twice undone :redo-stack :undo-stack)]
    (is (= [["c"] []] (fids after)))
    (is (= (dissoc before :history) (dissoc undone :history)))
    (is (= (dissoc after :history) (dissoc redone :history)))))

(deftest only-route-test
  (let [before (site ["a" "b"] (routes ["b" "a"]))]
    (testing "has every part"
      (is (= [["b" "a" "c"]] (fids (change before ["a" "b" "c"]))) "drawn")
      (is (= [["c" "d"]] (fids (change before ["c" "d"]))) "replaced")
      (is (= [["a"]] (fids (change before ["a"]))) "deleted")
      (doseq [new-ids [["a" "b" "c"] ["c"] ["a"] []]
              :let [changed (change before new-ids)]]
        (is (= (:activities before) (:activities (undo changed))))
        (is (= (:activities changed) (:activities (redo (undo changed)))))))
    (testing "also one made in the form after the change that is undone"
      (let [made (-> (site ["a" "b"] (routes)) (change ["a"]) (edit-routes #{"a"}))]
        (is (= [#{"a" "b"}] (map set (fids (undo made)))))
        (is (= [#{"a"}] (map set (fids (redo (undo made))))))))
    (testing "and one that had none, or only broken references"
      (is (= [["a" "b" "c"]] (fids (change (site ["a" "b"] (routes nil)) ["a" "b" "c"]))))
      (is (= [["a" "b" "c"]] (fids (change (site ["a" "b"] (routes ["gone"])) ["a" "b" "c"]))))
      (is (= [["b"]] (fids (change (site ["a" "b"] (routes ["a"])) ["b"]))) "or lost the last one"))
    (testing "but nothing is changed until the parts change"
      (let [moved (assoc-in (fcoll ["a" "b"]) [:features 0 :geometry] {:type "LineString"})
            broken (routes ["gone"])]
        (is (= broken (second (sut/change nil broken (fcoll ["a" "b"]) moved nil))))))
    (testing "some of the parts have been chosen in the form for several routes"
      (is (= [["a"]] (fids (change (site ["a" "b"] (routes ["a"])) ["a" "b" "c"])))))
    (testing "one of several routes doesn't get what is drawn"
      (is (= [["a" "b"] ["a"]] (fids (change (site ["a" "b"] (routes ["a" "b"] ["a"])) ["a" "b" "c"])))))))

(deftest with-only-routes-complete-test
  (let [complete (fn [ids & fids]
                   (sut/with-only-routes-complete (apply routes fids) (fcoll ids)))]
    (testing "an activity's only route gets every part"
      (doseq [fids [nil [] ["a"] #{"b"} ["gone"] ["a" "gone"] ["a" "b" "gone"]]]
        (is (= (routes ["a" "b"]) (complete ["a" "b"] fids)) fids)))
    (testing "one that has them is left as it is"
      (is (= (routes ["b" "a"]) (complete ["a" "b"] ["b" "a"])))
      (is (= (routes #{"a" "b"}) (complete ["a" "b"] #{"a" "b"}))))
    (testing "so are several routes"
      (is (= (routes ["a"] nil ["gone"]) (complete ["a" "b"] ["a"] nil ["gone"]))))
    (testing "each activity on its own"
      (is (= {:cycling {:routes [{:id 1 :fids ["a" "b"]}]}
              :paddling {:routes [{:id 1 :fids ["a"]} {:id 2 :fids ["b"]}]}}
             (sut/with-only-routes-complete
               {:cycling {:routes [{:id 1 :fids ["b"]}]}
                :paddling {:routes [{:id 1 :fids ["a"]} {:id 2 :fids ["b"]}]}}
               (fcoll ["a" "b"])))))
    (testing "no routes, no activities, no geometries"
      (is (= {:fishing {:status "active"}} (sut/with-only-routes-complete {:fishing {:status "active"}} (fcoll ["a"]))))
      (is (= {} (sut/with-only-routes-complete {} (fcoll ["a"]))))
      (is (= (routes nil) (complete [] nil))))))

(deftest imported-test
  (let [id #(str "00000000-0000-4000-8000-00000000000" %)
        features #(vec (for [id %] (cond-> {:type "Feature"} id (assoc :id id))))
        ids (map :id (sut/imported (features [(id 1) (id 2) (id 2) "temp-1" 7 nil]) (features [(id 1)])))]
    (is (= 6 (count (set ids))))
    (is (every? parse-uuid ids))
    (is (= (id 2) (second ids)) "a free one is kept")
    (is (not= (id 1) (first ids)))))

;;; Random mixes ;;;

(defn- feature-ids [state]
  (into (sorted-set) (map :id) (-> state :geoms :features)))

(defn- step
  [state [op a b]]
  (let [ids (feature-ids state)
        nth-of (fn [ids n] (when (seq ids) (nth (vec ids) (mod n (count ids)))))
        part-1 (nth-of ids a)
        part-2 (nth-of (disj ids part-1) b)
        new-id (str (random-uuid))]
    (case op
      :draw (change state (conj ids new-id))
      :delete (cond-> state part-1 (change (disj ids part-1)))
      :replace (change state [new-id])
      :split (cond-> state part-1 (change (conj ids new-id) {part-1 [part-1 new-id]}))
      :join (cond-> state part-2 (change (disj ids part-2) (route-join/became part-1 part-2)))
      :undo (undo state)
      :redo (redo state)
      ;; as when the form of a route is accepted
      :edit-route (assoc-in state [:activities :cycling :routes (mod a 3)]
                            {:id (mod a 3) :fids (into #{} (keep #(nth-of ids %)) [a b])})
      ;; an activity with one route, as its form writes it (or it is deleted)
      :edit-only-route (assoc-in state [:activities :paddling :routes]
                                 (if (zero? (mod a 3)) [] [{:id "only" :fids (set ids)}])))))

(def ^:private start
  (site ["a" "b" "c"] (assoc (routes ["a" "b"] ["b" "c"] ["c"])
                             :paddling {:routes [{:id "only" :fids ["c" "a" "b"]}]})))

(defn- steps [& ops]
  (gen/vector (gen/tuple (gen/elements ops) gen/nat gen/nat) 0 30))

(defn- fid-sets [state]
  (mapv set (fids state)))

(defn- valid? [state]
  (and (every? #(= (feature-ids state) (set (:fids %)))
               (get-in state [:activities :paddling :routes]))
       (every? #(set/subset? % (feature-ids state)) (fid-sets state))
       (every? #(or (empty? %) (apply distinct? %)) (fids state))))

(defn- others-untouched?
  "Do the routes have the same of those parts that were there all along and
  that no join or split has concerned?"
  [state new-state]
  (let [converted (into #{} (comp (mapcat :became) (remove (comp empty? val)) (mapcat #(cons (key %) (val %))))
                        (mapcat (comp :changes :history) [state new-state]))
        others (set/difference (set/intersection (feature-ids state) (feature-ids new-state)) converted)]
    (= (map #(set/intersection % others) (fid-sets state))
       (map #(set/intersection % others) (fid-sets new-state)))))

(defn- until-stuck [f state]
  (let [new-state (f state)]
    (if (= state new-state) state (recur f new-state))))

(defspec every-state-has-its-references 500
  ;; ... however it is reached
  (prop/for-all [ops (steps :draw :delete :replace :split :split :join :join :undo :undo :undo :redo :redo)]
                (loop [state start
                       seen {0 (:activities start)}
                       [op & ops] ops]
                  (if-not op
                    (= (:activities start) (:activities (until-stuck undo state)))
                    (let [new-state (step state op)
                          depth (count (get-in new-state [:history :undo-stack]))
                          moved? (#{:undo :redo} (first op))]
                      (and (valid? new-state)
                           (or (not moved?) (= (get seen depth) (:activities new-state)))
                           (recur new-state (assoc seen depth (:activities new-state)) ops)))))))

(defspec split-and-join-gives-back-the-original 200
  (prop/for-all [ops (steps :draw :delete :split :join :undo :redo :edit-route)
                 a gen/nat]
                (let [state (reduce step (step start [:draw 0 0]) ops)
                      ids (feature-ids state)
                      part (when (seq ids) (nth (vec ids) (mod a (count ids))))
                      ;; cut in many, joined in any order
                      halves [part "n1" "n2" "n3"]
                      split (fn [state [from new-id]]
                              (change state (conj (feature-ids state) new-id) {from [from new-id]}))
                      join (fn [state second-id]
                             (change state (disj (feature-ids state) second-id) (route-join/became part second-id)))]
                  (or (nil? part)
                      (let [cut (reduce split state (map vector halves (rest halves)))
                            joined (reduce join cut ["n2" "n1" "n3"])]
                        (and (= (fid-sets state) (fid-sets joined))
                             (= (:activities state) (:activities (nth (iterate undo joined) 6)))))))))

(defspec with-route-edits 500
  (prop/for-all [ops (steps :draw :delete :replace :split :split :join :join :undo :undo :undo :redo :redo :edit-route :edit-route :edit-only-route)]
                (loop [state start
                       [op & ops] ops]
                  (or (nil? op)
                      (let [new-state (step state op)
                            there-and-back (when (not= state new-state)
                                             (case (first op)
                                               :undo (redo new-state)
                                               (:redo :draw :delete :replace :split :join) (undo new-state)
                                               nil))]
                        (and (valid? new-state)
                             ;; no route with parts is lost or left without them
                             ;; unless they were removed
                             (= 3 (count (fids new-state)))
                             (or (not (#{:split :join} (first op)))
                                 (= (map empty? (fids state)) (map empty? (fids new-state))))
                             (or (#{:edit-route :edit-only-route} (first op))
                                 (others-untouched? state new-state))
                             (or (nil? there-and-back)
                                 (and (= (fid-sets state) (fid-sets there-and-back))
                                      (= (:geoms state) (:geoms there-and-back))))
                             (recur new-state ops)))))))
