(ns lipas.backend.api.v1.save-and-rebuild-test
  "V1 reads its own Elasticsearch index, which two things write: a save, one
  site at a time, and the nightly rebuild, all of them. Whoever reads V1 must
  get the same site from both. They used to build the document each in its own
  way, so a site could look one way after a save and another the next morning."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [lipas.backend.api.v1.core :as v1]
            [lipas.backend.core :as core]
            [lipas.backend.db.db :as db]
            [lipas.backend.search :as search]
            [lipas.data.status :as status]
            [lipas.search-indexer :as indexer]
            [lipas.test-utils :as tu]))

(defonce test-system (atom nil))

(defn- test-db [] (:lipas/db @test-system))
(defn- test-search [] (:lipas/search @test-system))
(defn- test-ptv [] (:lipas/ptv @test-system))

(def ^:private rebuilt-idx
  "The rebuild writes here and not through `indexer/main`, which deletes every
  other legacy-* index in the cluster, a developer's own included."
  "zzlegacy-rebuild-test")

(defn- drop-rebuilt-idx! []
  (try (search/delete-index! (:client (test-search)) rebuilt-idx)
       (catch Exception e
         (when-not (= 404 (:status (ex-data e))) (throw e)))))

(defn- with-rebuilt-idx [f]
  (drop-rebuilt-idx!)
  (search/create-index! (:client (test-search)) rebuilt-idx (:legacy-sports-site search/mappings))
  (try (f) (finally (drop-rebuilt-idx!))))

(let [{:keys [once each]} (tu/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each with-rebuilt-idx))

(defn- rebuild!
  "Returns the lipas-ids of the sites left out."
  [type-codes]
  (-> (indexer/fill-index! (:client (test-search)) rebuilt-idx
                           (indexer/legacy-source (test-db) type-codes))
      :left-out sort))

(defn- after-save
  "The site as V1 gives it from the index that saves write to."
  [lipas-id]
  (v1/fetch-sports-place-es (test-search) :fi lipas-id))

(defn- after-rebuild
  "The site as V1 gives it from the rebuilt index."
  [lipas-id]
  (v1/fetch-sports-place-es
    (assoc-in (test-search) [:indices :legacy-sports-site :search] rebuilt-idx)
    :fi lipas-id))

(defn- stored
  "The whole document in index `idx`. V1 doesn't answer with all of it: the
  geometry it searches by and the other languages stay behind."
  [idx lipas-id]
  (try (-> (search/fetch-document (:client (test-search)) idx lipas-id) :body :_source)
       (catch Exception e
         (when-not (= 404 (:status (ex-data e))) (throw e)))))

(defn- save!
  "Saves a new site as the interface does. Returns the id it got."
  [user site]
  (:lipas-id (core/save-sports-site! (test-db) (test-search) (test-ptv) user
                                     (dissoc site :lipas-id) false)))

;;; Made-up sites ;;;

(def ^:private rinks
  [{:name "A" :length-m 60 :width-m 30} {:name "B" :length-m 40 :width-m 20}])

(def ^:private pools
  [{:type "main-pool" :length-m 25 :width-m 10 :temperature-c 27 :min-depth-m 1 :max-depth-m 2}
   {:type "main-pool" :length-m 50 :width-m 20 :temperature-c 26 :min-depth-m 2 :max-depth-m 4}])

(def ^:private slides [{:length-m 30} {:length-m 12}])

(def ^:private makers
  "Type code -> a function that makes a site of the type from an id, nil for a
  new site."
  {1120 #(tu/make-point-site % :type-code 1120 :properties {:area-m2 500})
   1650 #(tu/make-golf-course-site % :holes-count 18)
   2510 #(assoc (tu/make-ice-stadium-site %) :rinks rinks)
   2520 #(assoc (tu/make-point-site % :type-code 2520) :rinks rinks)
   3110 #(-> (tu/make-swimming-pool-site %)
             (assoc-in [:properties :area-m2] 900)
             (assoc :pools pools :slides slides))
   3130 #(assoc (tu/make-point-site % :type-code 3130 :properties {:area-m2 900})
                :pools pools :slides slides)})

(def ^:private renovated
  "The interface stores renovations only in this form. V1 knows the years."
  {:renovations [{:year 2015 :type "major-renovation"}
                 {:year 2020 :type "other-maintenance"}]})

(defn- with-status [site status]
  (cond-> (assoc site :status status)
    (= "out-of-service-permanently" status) (assoc :decommission-year 2024)))

(deftest a-site-is-the-same-after-a-save-and-after-the-rebuild-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        cases (vec (for [type-code (keys makers)
                         status (keys status/statuses)
                         extra [nil renovated]]
                     {:type-code type-code
                      :status status
                      :renovated? (some? extra)
                      :lipas-id (save! user (-> ((makers type-code) nil)
                                                (merge extra)
                                                (with-status status)))}))]
    (rebuild! (keys makers))

    (doseq [{:keys [type-code status renovated? lipas-id]} cases
            :let [saved (after-save lipas-id)
                  rebuilt (after-rebuild lipas-id)]]
      (testing (str "type " type-code ", " status (when renovated? ", renovated"))
        (is (= saved rebuilt))
        (is (= (stored (get-in (test-search) [:indices :legacy-sports-site :search]) lipas-id)
               (stored rebuilt-idx lipas-id)))
        (if (#{"active" "out-of-service-temporarily"} status)
          (do
            (is (= lipas-id (:sportsPlaceId saved)))
            (is (= (when renovated? [2015]) (:renovationYears saved))))
          (testing "is not in V1"
            (is (nil? saved))
            (is (nil? rebuilt))))))))

(deftest what-old-readers-of-V1-get-after-a-save-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        read-back (fn [type-code]
                    (after-save (save! user ((makers type-code) nil))))]
    (testing "a golf course is of the old type, and a point"
      (let [golf (read-back 1650)]
        (is (= 1620 (-> golf :type :typeCode)))
        (is (= ["Point"] (map (comp :type :geometry) (-> golf :location :geometries :features))))
        (is (= 18.0 (-> golf :properties :holesCount)))))

    (doseq [type-code [2510 2520]]
      (testing (str "the rinks of an ice stadium, type " type-code)
        (is (= {:iceRinksCount 2.0
                :field1LengthM 60.0 :field1WidthM 30.0 :field1AreaM2 1800.0
                :field2LengthM 40.0 :field2WidthM 20.0 :field2AreaM2 800.0}
               (select-keys (:properties (read-back type-code))
                            [:iceRinksCount
                             :field1LengthM :field1WidthM :field1AreaM2
                             :field2LengthM :field2WidthM :field2AreaM2])))))

    (doseq [type-code [3110 3130]]
      (testing (str "the pools of a swimming hall, longest first, type " type-code)
        (is (= {:pool1LengthMM 50.0 :pool1WidthM 20.0 :pool2LengthM 25.0
                :waterSlidesCount 2.0 :waterslidesTotalLengthM 42.0}
               (select-keys (:properties (read-back type-code))
                            [:pool1LengthMM :pool1WidthM :pool2LengthM
                             :waterSlidesCount :waterslidesTotalLengthM])))))))

(defn- broken-site [lipas-id]
  (assoc-in (tu/make-point-site lipas-id) [:location :geometries :features] []))

(deftest a-broken-site-does-not-stop-the-rebuild-test
  (let [user (tu/gen-admin-user :db-component (test-db))]
    (db/upsert-sports-site! (test-db) user (tu/make-point-site 8820001))
    (db/upsert-sports-site! (test-db) user (broken-site 8820002))
    (db/upsert-sports-site! (test-db) user (tu/make-point-site 8820003))
    ;; of a type that comes after the broken site's
    (db/upsert-sports-site! (test-db) user ((makers 3110) 8820004))

    (testing "it is left out, and reported"
      (is (= [8820002] (rebuild! [1120 3110])))
      (is (nil? (after-rebuild 8820002))))

    (testing "the rest are rebuilt"
      (doseq [lipas-id [8820001 8820003 8820004]]
        (is (= lipas-id (:sportsPlaceId (after-rebuild lipas-id))))))))

(deftest a-rebuild-that-can-not-build-many-sites-fails-test
  (testing "that is a bug in the code, not bad data. Failing here keeps `main`
           from swapping the old index for this one"
    (let [user (tu/gen-admin-user :db-component (test-db))]
      (db/upsert-sports-sites! (test-db) user (map broken-site (range 8830000 8830011)))
      (is (thrown-with-msg? Exception #"Too many" (rebuild! [1120]))))))

(deftest a-site-V1-can-not-show-is-saved-all-the-same-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        good ((makers 2510) nil)
        lipas-id (save! user good)
        ;; a rebuild fails if it can't index a single site
        _ (save! user good)
        broken (assoc good :lipas-id lipas-id :name "New name"
                      :rinks [{:name "A" :length-m "sixty" :width-m "30"}])]
    (is (some? (after-save lipas-id)))
    (core/save-sports-site! (test-db) (test-search) (test-ptv) user broken false)
    (is (= "New name" (:name (core/get-sports-site (test-db) lipas-id))))

    (testing "and is out of V1 after both"
      (is (= [lipas-id] (rebuild! [2510])))
      (is (nil? (after-save lipas-id)))
      (is (nil? (after-rebuild lipas-id))))))
