(ns lipas.search-indexer
  (:require [lipas.backend.analysis.diversity :as diversity]
            [lipas.backend.config :as config]
            [lipas.backend.core :as core]
            [lipas.backend.db.db :as db]
            [lipas.backend.search :as search]
            [lipas.backend.system :as backend]
            [lipas.data.cities :as cities]
            [lipas.data.types :as types]
            [lipas.utils :as utils]
            [next.jdbc :as jdbc]
            [taoensso.timbre :as log]))

(def cities (utils/index-by :city-code cities/all))
(def types types/all)

(defn- wait-one
  [future]
  (log/info "Waiting for indexing request to get processed...")
  (doto (deref future)
    (log/info)))

(defn- print-results
  [coll]
  (log/info "Total indexing results:" (apply merge-with + coll)))

(defn- build-docs
  "Builds the index document of each of `coll` with `->doc`. One that can't be
  built is logged as `label` and its id, and left out (`:skipped`): one bad
  site used to abort the whole reindex, which then never swapped the alias."
  [label id-fn ->doc coll]
  (reduce (fn [acc x]
            (try
              (update acc :docs conj (->doc x))
              (catch Exception e
                (log/error "Left out" label (id-fn x) "-"
                           (.getName (class e)) (ex-message e))
                (update acc :skipped conj (id-fn x)))))
          {:docs [] :skipped []}
          coll))

(defn index-search-lois!
  "Indexes the current revision of every LOI into `idx-name`, by default the
  live lois index. In place, a LOI since removed from the DB stays in the
  index: `reindex-lois!` builds a new one. Returns the ids of the LOIs left
  out because they can't be enriched."
  ([db {:keys [client indices]}]
   (index-search-lois! db client (get-in indices [:lois :search])))
  ([db client idx-name]
   (log/info "Starting to index LOIs into" idx-name)
   (let [{:keys [results skipped]}
         (reduce (fn [acc batch]
                   (log/info "Indexing batch of" (count batch))
                   (let [{:keys [docs skipped]} (build-docs "LOI" :id core/enrich-loi batch)]
                     (-> acc
                         (update :results conj (->> docs
                                                    (search/->bulk idx-name :id)
                                                    (search/bulk-index! client)
                                                    (wait-one)))
                         (update :skipped into skipped))))
                 {:results [] :skipped []}
                 (partition-all 500 (db/get-lois db)))]
     (print-results results)
     (log/info "LOI indexing done!")
     skipped)))

(defn reindex-lois!
  "Rebuilds the LOI search index from the DB as `main` does the sites': every
  LOI goes into a new index, and the lois alias is swapped to it once it's
  complete. Search keeps the old index until then, and LOIs gone from the DB
  and fields whose mapping changed don't carry over. The first run replaces
  the lois index of old, which was indexed in place. Returns the new index's
  name and the ids of the LOIs left out."
  [db {:keys [client indices]}]
  (let [alias (get-in indices [:lois :search])
        ;; Named after the alias, where the sites' indices are after their
        ;; mode: the stale-index sweep below then stays within this alias's
        ;; own indices (the test system's lois_test-* never meets dev's lois-*).
        idx-name (str alias "-" (search/gen-idx-name))]
    (search/create-index! client idx-name (:lois search/mappings))
    (log/info "Created index" idx-name)
    (let [skipped (index-search-lois! db client idx-name)]
      (log/info "Swapping alias" alias "to point to index" idx-name)
      (search/swap-alias! client {:new-idx idx-name :alias alias})
      (let [{:keys [deleted failed]} (search/delete-stale-indices! client alias idx-name)]
        (doseq [idx deleted]
          (log/info "Deleted stale index" idx))
        (when (seq failed)
          (log/error "Failed to delete stale indices" failed)))
      (when (seq skipped)
        (log/error "Indexed without" (count skipped) "LOIs that can't be indexed,"
                   "see the errors above. ids:" skipped))
      (log/info "All done!")
      {:idx-name idx-name :skipped skipped})))

(defn- index-types!
  "Indexes the sites of `types` into `idx-name`, type by type. `type->docs`
  gives a type's `build-docs`. Returns the lipas-ids of the sites left out."
  [client idx-name id-fn types type->docs]
  (let [{:keys [results skipped]}
        (reduce (fn [acc type-code]
                  (log/info "Starting to re-index type" type-code)
                  (let [{:keys [docs skipped]} (type->docs type-code)]
                    (-> acc
                        (update :results conj (->> docs
                                                   (search/->bulk idx-name id-fn)
                                                   (search/bulk-index! client)
                                                   (wait-one)))
                        (update :skipped into skipped))))
                {:results [] :skipped []}
                types)]
    (print-results results)
    skipped))

(def ^:private max-left-out-of-legacy
  "A few sites that can't be built are bad data. More than this is a bug in our
  code, and yesterday's index is better than one without them. Low, so that a
  bug in the transform of one type can't take a small type out of V1."
  10)

(defn index-legacy-search-sports-sites!
  "Indexes the sites of `types` that the V1 API carries into `idx-name`, as a
  save does. Returns the lipas-ids of the sites left out because their
  document can't be built. Throws if they are too many, so that `main` keeps
  the old index."
  [db client idx-name types]
  (let [skipped (index-types!
                  client idx-name :sportsPlaceId types
                  (fn [type-code]
                    ;; Straight from the DB, not through `core`: V1 has no use
                    ;; for what that adds, and a site it fails on would stop
                    ;; the rebuild.
                    (->> (db/get-sports-sites-by-type-code db type-code {})
                         (filter core/in-legacy-index?)
                         (build-docs "lipas-id" :lipas-id core/->legacy-sports-place))))]
    (when (< max-left-out-of-legacy (count skipped))
      (throw (ex-info "Too many sites can't be built for the V1 API, keeping the old index"
                      {:left-out (count skipped) :max max-left-out-of-legacy})))
    skipped))

(defn index-search-sports-sites!
  "Indexes the current revision of every site of `types` into `idx-name`.
  Returns the lipas-ids of the sites left out because they can't be
  enriched."
  [db client idx-name types]
  (index-types!
    client idx-name :lipas-id types
    (fn [type-code]
      ;; resolved once per type batch; denormalizes the owner org's name
      ;; into :search-meta (F15)
      (let [index-ctx (core/index-context db)]
        (->> (core/get-sports-sites-by-type-code db type-code)
             (build-docs "lipas-id" :lipas-id #(core/enrich % index-ctx)))))))

(defn enrich-for-analytics
  [users {:keys [id document author_id status created_at]}]
  (try
    (-> document
        core/enrich
        (assoc :id id
               :doc-status status
               :author (users author_id)
               :created-at created_at))
    (catch Exception e
      ;; Like the search index (`build-docs`): one revision that can't be
      ;; enriched mustn't abort the whole reindex.
      (log/warn "Skipping broken revision" id
                "lipas-id" (:lipas-id document)
                "type-code" (:type-code document)
                ":" (.getName (class e)) (ex-message e))
      nil)))

(defn get-users [db]
  (->> (core/get-users db)
       (map #(select-keys % [:id :email :permissions :status]))
       (utils/index-by :id)))

(defn index-analytics!
  ([db client idx-name types users]
   (index-analytics! db client idx-name types users []))
  ([db client idx-name types users results]
   (let [type-code (first types)
         query-opts {:raw? true :revs "all"}]
     (log/info "Starting to re-index type" type-code)
     (if type-code
       (->> (core/get-sports-sites-by-type-code db type-code query-opts)
            (keep (partial enrich-for-analytics users))
            (search/->bulk idx-name :id)
            (search/bulk-index! client)
            (wait-one)
            (conj results)
            (recur db client idx-name (rest types) users))
       (print-results results)))))

;; Batch size must stay <= spandex bulk-chan flush-threshold (100), otherwise
;; bulk-index! reads only the first flush response and reports incomplete stats.
;; The hard ceiling is ES http.max_content_length (default 100mb): one big body
;; either gets a 413 (silently swallowed) or hangs the async HTTP client.
(def ^:private analytics-batch-size 100)

(def ^:private analytics-bulk-timeout-ms (* 5 60 1000))

(defn- flush-analytics-batch!
  [client idx-name type-code batch]
  (when (seq batch)
    (let [result (-> (->> batch
                          (search/->bulk idx-name :id)
                          (search/bulk-index! client))
                     (deref analytics-bulk-timeout-ms ::timed-out))]
      (when (= ::timed-out result)
        (throw (ex-info "Analytics bulk-index timed out"
                        {:type-code type-code
                         :batch-size (count batch)
                         :idx-name idx-name}))))))

(defn index-analytics2!
  [db client idx-name types users]
  (doseq [type-code types]
    (log/info "Starting to re-index type" type-code)
    ;; Stream rows via next.jdbc/plan + a server-side cursor so we never hold
    ;; the full type's revisions in memory. Type 4412 alone has ~9300 revs ~1.5GB
    ;; of parsed maps and would OOM the previous (core/get-sports-sites-by-type-code ...)
    ;; vector load.
    (jdbc/with-transaction [tx db]
      (let [tail (reduce
                   (fn [batch row]
                     (let [m (select-keys row [:id :document :author_id :status :created_at])]
                       (if-let [enriched (enrich-for-analytics users m)]
                         (let [batch+ (conj batch enriched)]
                           (if (>= (count batch+) analytics-batch-size)
                             (do (flush-analytics-batch! client idx-name type-code batch+)
                                 [])
                             batch+))
                         batch)))
                   []
                   (jdbc/plan tx
                              ["SELECT id, document, author_id, status, created_at, type_code
                               FROM sports_site WHERE type_code = ?" type-code]
                              {:fetch-size 500}))]
        (flush-analytics-batch! client idx-name type-code tail)))))

(defn main
  ([db search mode]
   (main nil db search mode))
  ([_system db {:keys [indices client]} mode]
   (let [idx-name (str mode "-" (search/gen-idx-name))
         mappings (case mode
                    "search" (:sports-site search/mappings)
                    "legacy" (:legacy-sports-site search/mappings)
                    "analytics" (:analytics search/mappings))
         types (keys types/all)
         alias (case mode
                 "search" (get-in indices [:sports-site :search])
                 "analytics" (get-in indices [:sports-site :analytics])
                 "legacy" (get-in indices [:legacy-sports-site :search]))]
     (log/info "Starting to re-index types" types)
     (search/create-index! client idx-name mappings)
     (log/info "Created index" idx-name)
     (log/info "Starting to index data...")

     (let [skipped (case mode
                     "search" (index-search-sports-sites! db client idx-name types)
                     "analytics" (let [users (get-users db)]
                                   (index-analytics2! db client idx-name types users)
                                   [])
                     "legacy" (index-legacy-search-sports-sites! db client idx-name types))]

       (log/info "Indexing data done!")
       (log/info "Swapping alias" alias "to point to index" idx-name)
       (search/swap-alias! client {:new-idx idx-name :alias alias})
       ;; Delete every stale index for this mode, not just the one the alias
       ;; previously pointed to. This also reclaims orphans left by earlier runs
       ;; that failed after the alias swap. Deletes are guarded individually so a
       ;; single failure can't strand the rest.
       (let [{:keys [deleted failed]} (search/delete-stale-indices! client mode idx-name)]
         (doseq [idx deleted]
           (log/info "Deleted stale index" idx))
         (when (seq failed)
           (log/error "Failed to delete stale indices" failed)))
       ;; Left-out sites don't fail the run: some can't ever be indexed (no
       ;; polygon with any area), and failing would turn every deploy red.
       ;; Only the V1 index has a limit, see `max-left-out-of-legacy`.
       ;; Repeated here so the deploy log ends with them.
       (when (seq skipped)
         (log/error "Indexed without" (count skipped) "sites that can't be indexed,"
                    "see the errors above. lipas-ids:" skipped))
       (log/info "All done!")
       {:idx-name idx-name :skipped skipped}))))

(defn -main [& args]
  (let [mode (case (first args)
               "--analytics" "analytics"
               "--diversity" "diversity"
               "--legacy" "legacy"
               "--lois" "lois"
               "search")
        config (-> (select-keys config/system-config [:lipas/db :lipas/search])
                   (assoc-in [:lipas/search :create-indices] false))
        system (backend/start-system! config)
        db (:lipas/db system)
        search (:lipas/search system)
        ;; A failed run exits 1, so the deploy that ran it fails too. It used
        ;; to exit 0, and a reindex that never swapped the alias went unnoticed.
        exit-code (try
                    (case mode
                      "diversity" (diversity/seed-new-grid-from-csv! search (second args))
                      "lois" (reindex-lois! db search)
                      (main system db search mode))
                    0
                    (catch Exception ex
                      (log/error ex "Something terrible happened while indexing" mode "!")
                      1)
                    (finally
                      (log/info "Stopping system...")
                      (backend/stop-system! system)
                      (log/info "System stopped. Shutting down...")
                      (shutdown-agents)))]
    (System/exit exit-code)))

(comment
  (-main)
  (-main "--analytics")
  (def config (select-keys config/default-config [:db :search]))
  (def system (backend/start-system! config))
  (def db (:db system))
  (get-user-data db)
  (def search (:search system))

  (def csv-path "/Users/tipo/lipas/aineistot/vaestoruutu_250m/vaestoruutu_250m_2020_kp.csv")

  (diversity/seed-new-grid-from-csv! search csv-path)

  (def dada (core/get-sports-sites-by-type-code db 4401))
  (first dada)

  (core/enrich (-> dada first))

  (main system db search "search")
  (def user (core/get-user db "import@lipas.fi"))
  (search/delete-index! search "2018-*")
  (let [idx-name (search/gen-idx-name)
        mappings (:sports_sites search/mappings)]
    (search/create-index! search "test" (:sports-sites search/mappings))
    (search/delete-index! search "test")
    (time (-main)) ;; "Elapsed time: 74175.059697 msecs"
    (search/search search {:idx-name "sports_sites_current"
                           :search-string "kissa*"})))
