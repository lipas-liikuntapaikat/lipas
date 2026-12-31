(ns lipas.search-rebuild-test
  "People save while a search index is being rebuilt, and rebuilds fail. What
  was saved must be found afterwards, and an index that misses many sites must
  not go live."
  (:require [clojure.java.jdbc :as java-jdbc]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [lipas.backend.core :as core]
            [lipas.backend.db.db :as db]
            [lipas.backend.search :as search]
            [lipas.search-indexer :as sut]
            [lipas.test-utils :as tu]
            [qbits.spandex :as es]))

(defonce test-system (atom nil))

(def ^:private aliases
  "Own aliases, and own prefixes for the indices behind them: a rebuild deletes
  every other index of its prefix, a developer's own included."
  {"search" "zzrebuild-sites"
   "legacy" "zzrebuild-v1"
   "lois" "zzrebuild-lois"})

(defn- prefix [mode] (str "zzrebuilt-" mode))

(defn- test-db [] (:lipas/db @test-system))

(defn- test-search []
  (update (:lipas/search @test-system) :indices merge
          {:sports-site {:search (aliases "search")}
           :legacy-sports-site {:search (aliases "legacy")}
           :lois {:search (aliases "lois")}}))

(defn- client [] (:client (test-search)))

(defn- rebuild! [mode]
  (sut/rebuild! (test-db) (test-search)
                (-> (sut/target (test-db) (test-search) mode)
                    (assoc :prefix (prefix mode))
                    (update-in [:mappings :settings :index] merge tu/test-index-settings))))

(defn- indices [mode] (search/indices-matching (client) (prefix mode)))

(defn- live [mode]
  (set (map name (search/current-idxs (client) {:alias (aliases mode)}))))

(defn- drop-indices! []
  (doseq [mode (keys aliases)
          idx (indices mode)]
    (search/delete-index! (client) idx)))

(defn- with-indices
  "Starts from an index of each kind, built from the empty database."
  [f]
  (drop-indices!)
  (try
    (dorun (pmap rebuild! (keys aliases)))
    (f)
    (finally (drop-indices!))))

(let [{:keys [once each]} (tu/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each with-indices))

;;; Saving and looking ;;;

(defn- save!
  "Saves as the interface does."
  [user site]
  (core/save-sports-site! (test-db) (test-search) (:lipas/ptv @test-system) user site false))

(defn- edit! [user lipas-id changes]
  (save! user (merge (core/get-sports-site (test-db) lipas-id)
                     {:event-date (str (java.time.Instant/now))}
                     changes)))

(def ^:private closed {:status "out-of-service-permanently" :decommission-year 2025})

(defn- new-site [name] (dissoc (tu/make-point-site nil :name name) :lipas-id))

(defn- create! [user name] (:lipas-id (save! user (new-site name))))

(defn- found
  "What people find through the alias: id -> name and status. V1 has no status."
  [mode]
  (es/request (client) {:method :post :url (str "/" (aliases mode) "/_refresh")})
  (->> (search/search (client) (aliases mode) {:size 10000})
       :body :hits :hits
       (into {} (map (fn [{:keys [_source]}]
                       (case mode
                         "legacy" [(:sportsPlaceId _source) (-> _source :name :fi)]
                         "lois" [(:id _source) (:status _source)]
                         [(:lipas-id _source) ((juxt :name :status) _source)]))))))

(defn- in-database
  "The same as `found`, from the database."
  [mode]
  (if (= "lois" mode)
    (into {} (map (juxt :id :status)) (db/get-lois (test-db)))
    (let [sites (db/get-sports-sites-by-type-code (test-db) 1120 {})]
      (into {}
            (if (= "legacy" mode)
              (comp (filter core/in-legacy-index?) (map (juxt :lipas-id :name)))
              (map (juxt :lipas-id (juxt :name :status))))
            sites))))

;;; Saving at a given moment of a rebuild ;;;

(def ^:private builders
  "What builds the document of a site, by the kind of index."
  {"search" #'core/enrich "legacy" #'core/->legacy-sports-place "lois" #'core/enrich-loi})

(defn- once
  "`f`, but only the first call does anything, also if `f` itself leads to more."
  [f]
  (let [called? (atom false)]
    (fn [] (when (compare-and-set! called? false true) (f)))))

(defn- rebuild-with!
  "Rebuilds, and calls `f` once at `moment`:
  :reading  when the first site has been read, but isn't in the new index yet
  :before   when the new index is ready, right before the switch to it
  :after    right after the switch"
  [mode moment f]
  (let [f (once f)
        builder (builders mode)
        build @builder
        switch! search/swap-alias!]
    (with-redefs-fn
      (if (= :reading moment)
        {builder (fn [& args] (f) (apply build args))}
        {#'search/swap-alias! (fn [& args]
                                (when (= :before moment) (f))
                                (let [res (apply switch! args)]
                                  (when (= :after moment) (f))
                                  res))})
      #(rebuild! mode))))

(deftest what-is-saved-during-a-rebuild-is-found-test
  (doseq [:let [user (tu/gen-admin-user :db-component (test-db))]
          mode ["search" "legacy"]
          moment [:reading :before :after]]
    (testing (str mode ", saved " moment " the switch")
      (let [[edited closes reopens untouched] (mapv #(create! user %) ["old name" "closes" "reopens" "same"])
            _ (edit! user reopens closed)
            created (atom nil)]
        (rebuild-with! mode moment
                       (fn []
                         (reset! created (create! user "created"))
                         (edit! user edited {:name "new name"})
                         (edit! user closes closed)
                         (edit! user reopens {:status "active" :decommission-year nil})))
        (let [found (found mode)]
          (if (= "legacy" mode)
            (is (= {@created "created", edited "new name", closes nil, reopens "reopens", untouched "same"}
                   (into {} (map (juxt identity found)) [@created edited closes reopens untouched])))
            (is (= {@created ["created" "active"]
                    edited ["new name" "active"]
                    closes ["closes" "out-of-service-permanently"]
                    reopens ["reopens" "active"]
                    untouched ["same" "active"]}
                   (select-keys found [@created edited closes reopens untouched]))))
          (is (= (in-database mode) found)))))))

(defn- ->loi [id status]
  (cond-> {:id id
           :event-date (str (java.time.Instant/now))
           :status status
           :loi-category "outdoor-recreation-facilities"
           :loi-type "fire-pit"
           :geometries {:type "FeatureCollection"
                        :features [{:type "Feature"
                                    :geometry {:type "Point" :coordinates [24.94 60.17]}}]}}
    (= "out-of-service-permanently" status) (assoc :decommission-year 2025)))

(defn- uuid [] (str (random-uuid)))

(deftest what-is-saved-during-a-rebuild-of-lois-is-found-test
  (doseq [moment [:reading :before :after]]
    (testing (str "saved " moment " the switch")
      (let [user (tu/gen-admin-user :db-component (test-db))
            [closes created] (repeatedly uuid)
            save! #(core/upsert-loi! (test-db) (test-search) user %)]
        (save! (->loi closes "active"))
        (rebuild-with! "lois" moment
                       (fn []
                         (save! (->loi created "active"))
                         (save! (->loi closes "out-of-service-permanently"))))
        (is (= {created "active" closes "out-of-service-permanently"}
               (select-keys (found "lois") [created closes])))
        (is (= (in-database "lois") (found "lois")))))))

(deftest a-save-that-is-indexed-before-it-is-committed-test
  ;; Saving a LOI, taking over sites and syncing to PTV index inside their
  ;; transaction. One that is under way at the switch has written to the old
  ;; index, and the database doesn't show it yet.
  (let [user (tu/gen-admin-user :db-component (test-db))
        id (uuid)
        [indexed switched] (repeatedly promise)
        saving (atom nil)
        switch! search/swap-alias!]
    (with-redefs [search/swap-alias!
                  (fn [& args]
                    (reset! saving
                            (future
                              (java-jdbc/with-db-transaction [tx (test-db)]
                                (db/upsert-loi! tx user (->loi id "active"))
                                (core/index-loi! (test-search) (->loi id "active") :sync)
                                (deliver indexed true)
                                (deref switched 20000 nil)
                                (Thread/sleep 1000))))
                    (is (true? (deref indexed 20000 nil)))
                    (let [res (apply switch! args)]
                      (deliver switched true)
                      res))]
      (rebuild! "lois"))
    @@saving
    (is (= {id "active"} (in-database "lois") (found "lois")))))

(deftest a-save-while-the-rebuild-catches-up-test
  (testing "the rebuild has read the site, and writes it over a newer save"
    (doseq [mode ["search" "legacy"]]
      (let [user (tu/gen-admin-user :db-component (test-db))
            lipas-id (create! user "first")
            switched? (atom false)
            switch! search/swap-alias!
            builder (builders mode)
            build @builder
            save-again (once #(edit! user lipas-id {:name "third"}))]
        (with-redefs-fn
          {#'search/swap-alias! (fn [& args]
                                  (edit! user lipas-id {:name "second"})
                                  (let [res (apply switch! args)]
                                    (reset! switched? true)
                                    res))
           builder (fn [& args]
                     (let [doc (apply build args)]
                       (when (and @switched? (= "second" (:name (first args))))
                         (save-again))
                       doc))}
          #(rebuild! mode))
        (is (= "third" (:name (core/get-sports-site (test-db) lipas-id))))
        (is (= (in-database mode) (found mode)))))))

(deftest a-site-removed-from-the-database-meanwhile-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        [stays goes] (mapv #(create! user %) ["stays" "goes"])]
    (rebuild-with! "search" :before
                   #(java-jdbc/delete! (test-db) :sports_site ["lipas_id = ?" goes]))
    (is (= #{stays} (set (keys (found "search")))))))

;;; Too much missing ;;;

(defn- store! [user sites] (db/upsert-sports-sites! (test-db) user sites))

(defn- rejected-site
  "Its document can be built, but Elasticsearch refuses the latitude."
  [lipas-id]
  (tu/make-point-site lipas-id :coordinates [25.0 95.0]))

(defn- unbuildable-site [lipas-id]
  (assoc-in (tu/make-point-site lipas-id) [:location :geometries :features] []))

(defn- keeps-the-old-index
  "The rebuild fails with `message` and leaves everything as it was."
  [mode message]
  (let [before (live mode)
        found-before (found mode)]
    (is (= 1 (count before)))
    (is (thrown-with-msg? Exception message (rebuild! mode)))
    (is (= before (live mode)) "the old index is live")
    (is (= before (indices mode)) "the rebuild deleted its own index")
    (is (= found-before (found mode)))))

(deftest too-many-sites-left-out-test
  (let [user (tu/gen-admin-user :db-component (test-db))]
    (store! user (map tu/make-point-site (range 8000001 8000021)))
    (doseq [mode ["search" "legacy"]] (rebuild! mode))
    (store! user (map rejected-site (range 8000101 8000107)))
    (store! user (map unbuildable-site (range 8000201 8000205)))

    (testing "ten left out: the index goes live, and says which they are"
      (doseq [mode ["search" "legacy"]]
        (testing mode
          (let [{:keys [idx-name skipped]} (rebuild! mode)]
            (is (= #{idx-name} (live mode) (indices mode)))
            (is (= (concat (range 8000101 8000107) (range 8000201 8000205)) (sort skipped)))
            (is (= 20 (count (found mode))))))))

    (testing "eleven: too many, whether we or Elasticsearch refused them"
      (store! user [(rejected-site 8000107)])
      (doseq [mode ["search" "legacy"]]
        (testing mode
          (keeps-the-old-index mode #"Too many"))))))

(deftest nothing-could-be-indexed-test
  (testing "a few of a few is too many as well"
    (let [user (tu/gen-admin-user :db-component (test-db))
          good (->loi (uuid) "active")
          shapeless (assoc-in (->loi (uuid) "active") [:geometries :features] [])]
      (db/upsert-loi! (test-db) user good)
      (rebuild! "lois")

      (testing "a LOI that Elasticsearch refuses is left out and reported"
        (db/upsert-loi! (test-db) user shapeless)
        (is (= [(:id shapeless)] (:skipped (rebuild! "lois"))))
        (is (= {(:id good) "active"} (found "lois"))))

      (java-jdbc/delete! (test-db) :loi ["id = ?::uuid" (:id good)])
      (keeps-the-old-index "lois" #"None of"))))

(deftest too-many-lois-left-out-test
  (let [user (tu/gen-admin-user :db-component (test-db))]
    (db/upsert-loi! (test-db) user (->loi (uuid) "active"))
    (rebuild! "lois")
    (dotimes [_ 11]
      (db/upsert-loi! (test-db) user (assoc-in (->loi (uuid) "active") [:geometries :features] [])))
    (keeps-the-old-index "lois" #"Too many")))

(deftest an-index-that-lost-documents-does-not-go-live-test
  (testing "whatever the reason: here something deleted it under the rebuild,
           and Elasticsearch made a new one by the name for what came after"
    (let [user (tu/gen-admin-user :db-component (test-db))
          bulk! search/bulk!
          old (live "search")]
      (store! user (map tu/make-point-site (range 8100001 8100021)))
      (with-redefs [sut/batch-size 5
                    search/bulk! (let [n (atom 0)]
                                   (fn [& args]
                                     (when (= 3 (swap! n inc))
                                       (doseq [idx (remove old (indices "search"))]
                                         (search/delete-index! (client) idx)))
                                     (apply bulk! args)))]
        (is (thrown-with-msg? Exception #"holds" (rebuild! "search"))))
      (is (= old (live "search") (indices "search"))))))

(deftest a-site-that-can-not-be-indexed-any-more-test
  (testing "a version saved during the rebuild that can't be indexed isn't
           replaced by the version before it"
    (let [user (tu/gen-admin-user :db-component (test-db))]
      (doseq [mode ["search" "legacy"]
              broken [rejected-site unbuildable-site]]
        (store! user (map tu/make-point-site [8200001 8200002]))
        (is (= [8200002]
               (:skipped (rebuild-with! mode :before #(store! user [(broken 8200002)])))))
        (is (= #{8200001} (set (keys (found mode)))))))))

;;; Rebuilds that fail ;;;

(deftest a-rebuild-that-stops-halfway-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        lipas-id (create! user "a site")]
    (doseq [mode ["search" "legacy"]]
      (testing (str mode ": the search engine or the database goes away")
        (with-redefs [search/bulk! (fn [& _] (throw (ex-info "Connection refused" {})))]
          (keeps-the-old-index mode #"Connection refused")))
      (testing (str mode ": it runs out of memory")
        (with-redefs [search/bulk! (fn [& _] (throw (OutOfMemoryError. "made up")))]
          (is (thrown? OutOfMemoryError (rebuild! mode)))
          (is (= (live mode) (indices mode)))))
      (testing (str mode ": Elasticsearch refuses the switch")
        (with-redefs [search/swap-alias! (fn [& _] (throw (ex-info "Refused" {:status 400})))]
          (keeps-the-old-index mode #"Refused")))
      (testing (str mode ": the next one succeeds")
        (rebuild! mode)
        (is (contains? (found mode) lipas-id))))))

(deftest a-switch-without-an-answer-test
  (testing "the new index may be live, so it isn't deleted"
    (let [user (tu/gen-admin-user :db-component (test-db))
          lipas-id (create! user "a site")
          switch! search/swap-alias!]
      (with-redefs [search/swap-alias! (fn [& args]
                                         (apply switch! args)
                                         (throw (java.net.SocketTimeoutException. "made up")))]
        (is (thrown? java.net.SocketTimeoutException (rebuild! "search"))))
      (is (= {lipas-id ["a site" "active"]} (found "search")))
      (testing "and the next rebuild deletes what is left over"
        (let [{:keys [idx-name]} (rebuild! "search")]
          (is (= #{idx-name} (live "search") (indices "search"))))))))

(deftest a-failure-after-the-switch-test
  (testing "the new index is live, so it isn't deleted, and the run fails"
    (let [user (tu/gen-admin-user :db-component (test-db))
          lipas-id (create! user "a site")]
      (is (thrown-with-msg? Exception #"made up"
                            (with-redefs [db/get-open-writers
                                          (fn [& _] (throw (ex-info "made up" {})))]
                              (rebuild! "search"))))
      (is (= {lipas-id ["a site" "active"]} (found "search"))))))

(deftest two-rebuilds-at-once-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        lipas-id (create! user "a site")]
    (testing "the second is refused, and does the first no harm"
      (let [second-run (atom nil)
            {:keys [idx-name]} (rebuild-with! "search" :before
                                              #(reset! second-run
                                                       (try (rebuild! "search")
                                                            (catch Exception e (ex-message e)))))]
        (is (re-find #"already" (str @second-run)))
        (is (= #{idx-name} (live "search") (indices "search")))
        (is (contains? (found "search") lipas-id))))

    (testing "indices of different kinds may be rebuilt at the same time"
      (rebuild-with! "search" :before #(rebuild! "legacy"))
      (is (contains? (found "legacy") lipas-id)))

    (testing "one that failed doesn't stand in the way of the next"
      (is (thrown? Exception (rebuild-with! "search" :before #(throw (ex-info "made up" {})))))
      (is (map? (rebuild! "search"))))))

;;; All at once ;;;

(deftest people-save-all-the-time-test
  (testing "rebuilds one after another while people create, edit, close and
           reopen: no save fails, and both indices end up as the database"
    (let [user (tu/gen-admin-user :db-component (test-db))
          done? (atom false)
          saves (atom 0)
          errors (atom [])
          person (fn [n]
                   (future
                     (loop [i 0 mine []]
                       (when-not @done?
                         (let [mine (try
                                      (let [mine (if (< (count mine) 5)
                                                   (conj mine (create! user (str n "-" i)))
                                                   mine)]
                                        (edit! user (rand-nth mine)
                                               (merge {:name (str n "-" i "-edited")}
                                                      (rand-nth [closed {:status "active" :decommission-year nil}])))
                                        mine)
                                      (catch Exception e
                                        (swap! errors conj e)
                                        mine))]
                           (swap! saves inc)
                           (recur (inc i) mine))))))
          people (mapv person (range 4))]
      (try
        (dotimes [_ 3]
          (rebuild! "search")
          (rebuild! "legacy"))
        (finally
          (reset! done? true)
          (run! deref people)))
      (is (pos? @saves))
      (is (= [] (map ex-message @errors)))
      (doseq [mode ["search" "legacy"]]
        (is (= (in-database mode) (found mode)))))))
