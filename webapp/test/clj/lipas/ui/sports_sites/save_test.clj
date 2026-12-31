(ns lipas.ui.sports-sites.save-test
  "A save from the interface changes what the user changed, and nothing
  else. The rule for properties: the ones the site's type declares are kept,
  all others go (they stay in the site's earlier revisions)."
  (:require [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]
            [lipas.backend.core :as core]
            [lipas.data.types :as types]
            [lipas.test-utils :as tu]
            [lipas.ui.sports-sites.save :as sut]))

(def ^:private now "2026-06-01T10:00:00.000Z")

(defn- in-app-db
  "`site` as the interface holds it once it's loaded."
  [site]
  {:history {(:event-date site) site} :latest (:event-date site)})

(defn- edit-and-save
  "The revision saved after loading `site` and applying `f` to the edit."
  ([site] (edit-and-save site identity))
  ([site f]
   (sut/edit->revision types/all
                       (-> (in-app-db site) (sut/make-revision now) sut/make-editable f)
                       now)))

(def ^:private list-keys
  [:pools :saunas :slides :rinks :fields :locker-rooms :audits])

(defn- comparable
  "Without what a save is meant to add or leave out: ids of features and
  routes that had none, the activities' default status, route geometries
  (they are in :location), the parts of an activity's only route (see
  only-route-has-every-part-test), and empty values, also as list items.
  Without the order of lists, which the JVM loses beyond 8 items."
  [site]
  (-> (reduce (fn [s k] (update s k #(frequencies (remove empty? (map sut/clean %))))) site list-keys)
      (dissoc :event-date :based-on :renovation-years)
      (update-in [:location :geometries :features] (partial mapv #(dissoc % :id)))
      (update :activities update-vals
              (fn [activity]
                (cond-> (update activity :status #(or % "active"))
                  (:routes activity)
                  (update :routes (partial mapv #(dissoc % :id :geometries)))

                  (= 1 (count (:routes activity)))
                  (update-in [:routes 0] dissoc :fids))))
      sut/clean))

(defn- site-of-type
  [type-code]
  (assoc (tu/gen-sports-site-with-type type-code) :event-date "2026-01-15T10:00:00.000Z"))

(deftest save-without-edits-changes-nothing-test
  (doseq [type-code (keys types/active)
          :let [site (site-of-type type-code)]]
    (testing (str "type " type-code)
      (is (= (comparable site) (comparable (edit-and-save site)))))))

(deftest save-changes-only-the-edited-field-test
  (doseq [type-code (keys types/active)
          :let [site (site-of-type type-code)]]
    (testing (str "type " type-code)
      (is (= (comparable (assoc site :name "Renamed"))
             (comparable (edit-and-save site #(assoc % :name "Renamed"))))))))

(deftest undeclared-properties-are-dropped-test
  (let [site (-> (tu/make-point-site 1 :type-code 1340
                                     :properties {:area-m2 700 :ligthing? false})
                 (assoc-in [:properties :pool-length-m] 25)
                 (assoc-in [:properties :no-such-property] "x"))]
    (is (contains? (-> 1340 types/all :props) :area-m2))
    (is (not (contains? (-> 1340 types/all :props) :pool-length-m)))
    (is (= {:area-m2 700 :ligthing? false} (:properties (edit-and-save site)))
        "declared ones stay, a false one too")))

(defn- with-parts
  "`site`, a route, made of parts that have the given ids."
  [site ids]
  (update-in site [:location :geometries :features]
             (fn [[feature]] (mapv #(assoc feature :id %) ids))))

(deftest activities-keep-their-fields-test
  (let [route {:id "6f1c1c7e-3c1b-4c55-9a43-5d1f7b3e2c01" :route-name {:fi "Reitti"}
               :fids ["part-1"]}
        activities (fn [activity-k activity]
                     (-> (with-parts (tu/make-hiking-route-site 1) ["part-1"])
                         (assoc :activities {activity-k activity})
                         edit-and-save
                         :activities
                         activity-k))]
    (testing "a draft stays a draft, with and without routes"
      (doseq [activity-k [:cycling :outdoor-recreation-routes :paddling]
              activity [{:status "draft"} {:status "draft" :routes [route]}]]
        (is (= activity (activities activity-k activity)) (str activity-k))))
    (testing "declared fields next to the routes stay"
      (let [activity {:status "active" :equipment-rental? true :canoeing-club? false
                      :rapid-canoeing-centre? true :activity-service-company? true
                      :routes [route]}]
        (is (= activity (activities :paddling activity)))))
    (testing "nor does an empty status stay empty"
      (is (= {:status "active"} (activities :cycling {:status nil}))))
    (testing "no status means active, and routes get ids"
      (let [{:keys [status routes]} (activities :cycling {:routes [(dissoc route :id)]})]
        (is (= "active" status))
        (is (= [36] (map (comp count :id) routes)))))))

(deftest only-route-has-every-part-test
  (let [fids (fn [routes]
               (-> (with-parts (tu/make-hiking-route-site 1) ["part-1" "part-2"])
                   (assoc :activities {:cycling {:status "draft" :routes routes}})
                   edit-and-save
                   (get-in [:activities :cycling :routes])
                   (->> (map (comp set :fids)))))]
    (testing "an activity's only route is the whole site, whatever it had"
      (doseq [had [nil [] ["part-1"] ["gone"]]]
        (is (= [#{"part-1" "part-2"}] (fids [{:id "a" :fids had}])) (pr-str had))))
    (testing "of several routes each keeps its own"
      (is (= [#{"part-1"} #{"part-2"}]
             (fids [{:id "a" :fids ["part-1"]} {:id "b" :fids ["part-2"]}]))))))

(deftest backup-test
  (testing "an edit saved as JSON and read back can be edited as it was"
    (doseq [k list-keys
            :let [edit (-> (tu/make-swimming-pool-site 1)
                           (assoc k (mapv #(hash-map :name (str "Item " %)) (range 8)))
                           (assoc :activities {:cycling {:status "draft"}})
                           sut/make-editable)
                  backup (-> edit json/encode (json/decode true))]]
      (is (every? keyword? (keys (k backup))))
      (is (= edit (update-in (sut/backup->editable backup) [:location :geometries :features] seq))
          (str k)))))

(deftest type-change-keeps-what-the-new-type-declares-test
  (let [declared #(-> % types/all :props keys set)
        site (tu/make-point-site 1 :type-code 3110
                                 :properties {:area-m2 400 :pool-water-area-m2 250})
        rev (edit-and-save site #(assoc-in % [:type :type-code] 2120))]
    (is (contains? (declared 2120) :area-m2))
    (is (not (contains? (declared 2120) :pool-water-area-m2)))
    (is (= 2120 (-> rev :type :type-code)))
    (is (= {:area-m2 400} (:properties rev)))
    (is (= (dissoc (comparable site) :type :properties)
           (dissoc (comparable rev) :type :properties)))))

(deftest lists-keep-their-order-test
  ;; The interface holds lists as maps keyed by index. In the browser those
  ;; stay in order beyond 8 items too (see test/browser), on the JVM they
  ;; don't, so 8 is as far as this can go.
  (doseq [k list-keys
          :let [items (mapv #(hash-map :name (str "Item " %)) (range 8))]]
    (is (= items (k (edit-and-save (assoc (tu/make-swimming-pool-site 1) k items))))
        (str k))))

(deftest edits-of-a-previous-year-test
  (testing "a new year's first revision starts without the yearly readings"
    (let [site (-> (tu/make-point-site 1 :type-code 3110 :properties {:area-m2 400})
                   (assoc :event-date "2025-12-31T10:00:00.000Z"
                          :energy-consumption {:electricity-mwh 10}
                          :visitors {:total-count 5}))
          rev (edit-and-save site)]
      (is (= (comparable (dissoc site :energy-consumption :visitors)) (comparable rev))))))

(deftest new-site-test
  (doseq [type-code [1340 4405 103]
          :let [site (dissoc (site-of-type type-code) :lipas-id)]]
    (is (= (comparable site)
           (comparable (sut/new-site->revision types/all (sut/make-editable site) now))))))

(deftest save-tells-which-version-it-is-based-on-test
  (let [old (assoc (tu/make-point-site 1 :name "Old") :event-date "2026-01-15T10:00:00.000Z")
        new (assoc old :name "New" :status "out-of-service-temporarily"
                   :event-date "2026-06-01T10:05:00.000Z")
        site {:history {(:event-date old) old, (:event-date new) new} :latest (:event-date new)}
        rev (sut/edit->revision types/all (sut/make-editable (sut/make-revision site now)) now)]
    (testing "the newest one loaded, also when the user's clock is behind it"
      (is (neg? (compare now (:event-date new))))
      (is (= "New" (:name rev)))
      (is (= {:event-date (:event-date new) :status (:status new)} (:based-on rev))))
    (testing "whatever is edited"
      (is (= (:based-on rev)
             (:based-on (sut/edit->revision types/all
                                            (assoc (sut/make-revision site now) :status "active")
                                            now)))))
    (is (= now (:event-date rev)))))

(defn- shown
  "`site` as the API returns it, with the years in both fields."
  [site]
  (-> site core/compute-renovations core/compute-renovation-years))

(defn- row-of
  "`site` as a row of the search results table."
  [site]
  (let [site (shown site)]
    {:lipas-id (:lipas-id site) :name (:name site) :www (:www site)
     :name-localized.se (-> site :name-localized :se)
     :name-localized.en (-> site :name-localized :en)
     :owner (:owner site) :admin (:admin site)
     :type.type-code (-> site :type :type-code)
     :renovation-years (:renovation-years site)
     :location.address (-> site :location :address)
     :location.city.city-code (-> site :location :city :city-code)
     :score 3 :permission? true}))

(defn- quick-edit
  "The revision saved when `site` was `searched` at the time of the search,
  and `cells` are edited in its row."
  ([site cells] (quick-edit site site cells))
  ([site searched cells]
   (let [row (row-of searched)]
     (sut/quick-edit->revision types/all (in-app-db (shown site)) row (merge row cells) now))))

(def ^:private pool
  (-> (tu/make-point-site 1 :type-code 3110
                          :properties {:area-m2 400 :pool-water-area-m2 250 :toilet? false})
      (assoc :event-date "2026-01-15T10:00:00.000Z"
             :www "https://example.invalid"
             :renovation-years [2001 2015]
             :name-localized {:se "Bad" :en "Pool"})))

(deftest quick-edit-changes-only-the-edited-cell-test
  (let [saved (assoc (shown pool) :event-date now :based-on (sut/based-on pool))]
    (is (= saved (quick-edit pool {})))
    (is (= (assoc saved :name "Renamed") (quick-edit pool {:name "Renamed"})))
    (is (= (assoc-in saved [:location :address] "Uusi 2")
           (quick-edit pool {:location.address "Uusi 2"})))
    (is (= (update saved :name-localized dissoc :se)
           (quick-edit pool {:name-localized.se nil}))
        "an emptied cell goes")))

(deftest quick-edit-keeps-what-others-changed-since-the-search-test
  (let [roof {:year 2020 :type "major-renovation" :description {:fi "Katto"}}
        newer (assoc (shown pool) :www "https://new.example.invalid")
        newer (-> newer
                  (update :renovations conj roof)
                  (update :renovation-years conj 2020))]
    (is (= (assoc newer :name "Renamed" :event-date now :based-on (sut/based-on newer))
           (quick-edit newer pool {:name "Renamed"})))
    (testing "also when the years are what is edited"
      (let [rev (quick-edit newer pool {:renovation-years [2015 2018]})]
        (is (= [2015 2018 2020] (:renovation-years (shown rev))))
        (is (some #{roof} (:renovations rev)))
        (is (= (:www newer) (:www rev)))))))

(deftest quick-edited-year-survives-the-form-test
  (testing "a year added beside other maintenance of the same year"
    (let [other {:year 2010 :type "other-maintenance"}
          site (assoc pool :renovations [other])
          rev (quick-edit site {:renovation-years [2001 2010 2015]})
          years (comp :renovation-years shown)]
      (is (= [2001 2010 2015] (years rev)))
      (is (= [2001 2010 2015] (years (edit-and-save (shown rev)))))
      (is (some #{other} (:renovations (edit-and-save (shown rev))))))))

(deftest quick-edit-keeps-only-declared-properties-test
  (let [site (assoc-in pool [:properties :no-such-property] 7)]
    (is (= (:properties pool) (:properties (quick-edit site {:name "Renamed"}))))
    (is (= {:area-m2 400} (:properties (quick-edit site {:type.type-code 2120})))
        "of the new type, when the type changes")))
