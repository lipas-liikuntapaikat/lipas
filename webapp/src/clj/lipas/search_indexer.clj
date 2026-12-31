(ns lipas.search-indexer
  (:require [clojure.set :as set]
            [lipas.backend.analysis.diversity :as diversity]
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

;;; Filling an index from the database ;;;

;; People save while an index is being rebuilt, and their saves go to the index
;; that is live. So the new index is filled by comparing: which version of each
;; site does the database have, and which one was put in the index? The first
;; time everything differs. After that only what has been saved meanwhile does,
;; whoever saved it and however. See `rebuild!`.
;;
;; A source is what an index is filled from. "Entity" below is a site or a LOI.
;;   :label      what to call an entity in the log
;;   :table      the database table saves go to
;;   :revisions  () -> {id revision}, of all entities as they are now
;;   :fetch      ({id revision}) -> [[id revision entity]]
;;   :builder    () -> a function that builds the document of an entity, or
;;               returns nil if the index doesn't carry it. Made anew for each
;;               batch

(defn- sites-source
  [db type-codes builder]
  {:label "lipas-id"
   :table "sports_site"
   :revisions #(db/get-current-revisions db type-codes)
   :fetch #(db/get-sports-site-revisions db (vals %))
   :builder builder})

(defn search-source
  "The main index: the sites of `type-codes`, enriched for the search."
  [db type-codes]
  (sites-source db type-codes
                (fn []
                  ;; denormalizes the owner org's name into :search-meta (F15)
                  (let [index-ctx (core/index-context db)]
                    #(core/enrich (core/enrich-activities %) index-ctx)))))

(defn legacy-source
  "The V1 API's index: the sites of `type-codes` that it carries, as a save
  builds them. Not through `core/enrich-activities`: V1 has no use for what
  that adds, and a site it fails on would be left out."
  [db type-codes]
  (sites-source db type-codes
                (fn []
                  #(when (core/in-legacy-index? %)
                     (core/->legacy-sports-place %)))))

(defn lois-source
  [db]
  {:label "LOI"
   :table "loi"
   :revisions #(db/get-current-loi-revisions db)
   :fetch #(db/get-lois-with-revisions db (keys %))
   :builder (constantly #(core/enrich-loi %))})

(def ^:private max-left-out
  "A few sites that can't be built, or that Elasticsearch refuses, are bad data.
  More than this is a bug in our code, and the old index is better than one
  without them. Low, so that a bug in how one type is indexed can't take a
  small type out of the search."
  10)

(def batch-size
  "How many documents to send in one request. Elasticsearch refuses requests
  over 100 MB (http.max_content_length), and long routes take a lot."
  200)

(def ^:private nothing-indexed
  "What has been put in an index:
  :revisions  id -> the revision that was dealt with
  :indexed    ids that are in the index
  :left-out   ids that aren't although they belong there"
  {:revisions {} :indexed #{} :left-out #{}})

(defn- index-batch!
  "Brings the entities `wanted` ({id revision}) up to date in `idx-name`.
  One that can't be indexed is logged and left out: one bad site used to abort
  the whole reindex. So that no older version stays in its place, it is
  deleted from the index if it has been there. Returns the new `state`."
  [client idx-name {:keys [label fetch builder]} state wanted]
  (let [->doc (builder)
        known? (:revisions state)
        built (mapv (fn [[id revision entity]]
                      [id revision (try
                                     (->doc entity)
                                     (catch Exception e
                                       (log/error "Left out" label id "-"
                                                  (.getName (class e)) (ex-message e))
                                       ::failed))])
                    (fetch wanted))
        ids-of (fn [pred] (into #{} (comp (filter (comp pred peek)) (map first)) built))
        ids (ids-of any?)
        failed (ids-of #{::failed})
        docs (ids-of map?)
        delete (fn [id] {:delete {:_index idx-name :_id id}})
        rejected (search/bulk! client (mapcat (fn [[id _ doc]]
                                                (cond
                                                  (docs id) [{:index {:_index idx-name :_id id}} doc]
                                                  (known? id) [(delete id)]))
                                              built))
        left-out (into failed rejected)]
    (search/bulk! client (map delete (filter known? rejected)))
    (-> state
        (update :revisions into (map (fn [[id revision]] [id revision])) built)
        (update :indexed #(-> (reduce disj % ids) (into (remove rejected docs))))
        (update :left-out #(-> (reduce disj % ids) (into left-out))))))

(defn- check-left-out!
  [{:keys [label]} {:keys [left-out]}]
  (when (< max-left-out (count left-out))
    (throw (ex-info (str "Too many can't be indexed, keeping the old index. The first of them, by "
                         label ": " (vec (take (inc max-left-out) (sort left-out))))
                    {:left-out (count left-out) :max max-left-out}))))

(defn- catch-up!
  "Indexes what differs between the database and `state` into `idx-name`, among
  the ids `only` if given. `check!` is called with the state after each batch.
  Returns the new state, and the ids that differed as `:changed`."
  [client idx-name {:keys [revisions label] :as source} state {:keys [only check!]}]
  (let [now (revisions)
        relevant? (or only any?)
        changed (into (sorted-map)
                      (remove (fn [[id revision]]
                                (or (= revision (get (:revisions state) id))
                                    (not (relevant? id)))))
                      now)
        gone (into [] (comp (remove #(contains? now %)) (filter relevant?)) (keys (:revisions state)))
        state (reduce (fn [state batch]
                        (let [state (index-batch! client idx-name source state batch)]
                          (when check! (check! state))
                          (log/info "Indexed" (count (:indexed state)) "of" (count now) (str label "s"))
                          state))
                      state
                      (partition-all batch-size changed))]
    (search/bulk! client (map (fn [id] {:delete {:_index idx-name :_id id}}) gone))
    (-> state
        (update :revisions #(reduce dissoc % gone))
        (update :indexed #(reduce disj % gone))
        (update :left-out #(reduce disj % gone))
        (assoc :changed (into (set gone) (keys changed))))))

(def ^:private max-rounds
  "How many times to look for what has been saved meanwhile before the switch.
  What is saved after the last one is caught up with after the switch."
  5)

(defn fill-index!
  "Indexes everything `source` has into the new index `idx-name`, also what is
  saved meanwhile. Throws if too much has to be left out, or if the index
  doesn't hold what was put in it. Returns what `catch-up!` does."
  [client idx-name source]
  (let [state (loop [state nothing-indexed round 1]
                (let [state (catch-up! client idx-name source state
                                       {:check! #(check-left-out! source %)})]
                  (if (and (seq (:changed state)) (< round max-rounds))
                    (recur state (inc round))
                    state)))
        {:keys [indexed left-out]} state]
    (when (and (seq left-out) (empty? indexed))
      (throw (ex-info (str "None of the " (count left-out) " could be indexed, keeping the old index")
                      {:left-out (count left-out)})))
    ;; Whatever went wrong on the way, an index that misses documents isn't
    ;; taken into use.
    (let [n (search/count-documents client idx-name)]
      (when (not= n (count indexed))
        (throw (ex-info (str "The new index holds " n " documents instead of the "
                             (count indexed) " put in it, keeping the old index")
                        {:documents n :expected (count indexed)}))))
    state))

(def ^:private accept-fewer-flag "--accept-fewer")

(def count-pause-ms (* 10 1000))

(defn- count-live
  "How many documents the live index holds. 0 if there is none yet, or if it is
  closed: the new one mends that. Elasticsearch answers 503 both when it is
  busy for a moment and when the index is broken, so that is tried a few times.
  If it doesn't pass, whoever runs this has to say which it is."
  [client alias]
  (loop [tries 6]
    (let [{:keys [live status]}
          (try
            {:live (search/count-documents client alias)}
            (catch Exception e
              (let [status (:status (ex-data e))]
                (when-not (#{400 404 503} status)
                  (throw e))
                {:status status})))]
      (cond
        live live

        (not= 503 status)
        (do (log/warn "No size to compare with, the live index" alias "answers" status)
            0)

        (< 1 tries)
        (do (log/warn "Elasticsearch can't count the documents of" alias "now, trying again")
            (Thread/sleep count-pause-ms)
            (recur (dec tries)))

        :else
        (throw (ex-info (str "Elasticsearch can't count the documents of the live index " alias
                             " (503), so the size of the new one can't be checked. Keeping the old"
                             " index. If Elasticsearch is only busy, run again later. If the live"
                             " index is broken, make sure that the database is the right one and"
                             " complete, and run again with " accept-fewer-flag
                             ", which skips this check.")
                        {:alias alias :status status}))))))

(defn- check-size!
  "Throws if the index holds less than half of what the live one does. Few
  sites go away, so then we have read the wrong database, or one that is being
  restored, or a bug of ours takes the sites for ones that don't belong here."
  [client alias {:keys [indexed]}]
  (let [n (count indexed)
        live (count-live client alias)]
    (when (< (* 2 n) live)
      (throw (ex-info (str "The new index would hold " n " documents and the live one holds " live
                           ", keeping the old index. If fewer is right, run again with "
                           accept-fewer-flag)
                      {:documents n :live live})))))

(def writers-timeout-ms (* 10 60 1000))

(defn- wait-for-writers!
  "Waits until the transactions that have written to `table` and are open now
  have ended. Some saves index before they commit (LOIs, takeovers, syncs to
  PTV): what they wrote may be in the old index only, and the database doesn't
  show it until they end. Doesn't keep anyone from saving."
  [db table]
  (let [deadline (+ (System/currentTimeMillis) writers-timeout-ms)]
    (loop [open (db/get-open-writers db table)]
      (when (seq open)
        (when (< deadline (System/currentTimeMillis))
          (throw (ex-info "A save that began before the switch hasn't ended"
                          {:table table :open (count open)})))
        (Thread/sleep 200)
        (recur (set/intersection open (db/get-open-writers db table)))))))

(defn- settle!
  "Catches up, right after the switch, with what was saved to the old index only:
  first with what the database has, then, once the saves that were under way
  have ended, with those.

  Saves write to the same index now, and one of them may do so between our
  reading a site and writing it, so that ours, the older, is what stays. So
  the sites written here are checked again until none has changed. Those not
  written here are left to the saves."
  [db client idx-name {:keys [table] :as source} state]
  (loop [state (catch-up! client idx-name source state {}) only nil]
    (wait-for-writers! db table)
    (let [state (catch-up! client idx-name source state {:only only})]
      (if-let [changed (not-empty (:changed state))]
        (do (log/info "Caught up with" (count changed) "saved during the switch")
            (recur state changed))
        state))))

;;; Rebuilding ;;;

(defn- with-lock
  "Calls `f` unless a rebuild of the indices named by `prefix` is already
  running: each would delete the other's index as a leftover. The lock belongs
  to the database connection, so it goes away with a process that is killed."
  [db prefix f]
  (with-open [conn (jdbc/get-connection db)]
    (let [query (fn [sql] (first (vals (jdbc/execute-one! conn [sql prefix]))))]
      (when-not (query "SELECT pg_try_advisory_lock(hashtext('search-indexer'), hashtext(?))")
        (throw (ex-info (str "The " prefix " index is already being rebuilt") {:prefix prefix})))
      (try
        (f)
        (finally
          (query "SELECT pg_advisory_unlock(hashtext('search-indexer'), hashtext(?))"))))))

(defn- delete-own-index!
  "Deletes the index of a rebuild that failed. Its failure is what gets thrown."
  [client idx-name]
  (try
    (search/delete-index! client idx-name)
    (log/info "Deleted the unfinished index" idx-name)
    (catch Exception e
      (when-not (= 404 (:status (ex-data e)))
        (log/error e "Could not delete the unfinished index" idx-name)))))

(defn- swap-alias!
  "Makes `alias` point to `idx-name`. Deletes the index if Elasticsearch says
  no. Without an answer the switch may have been made: then the index stays,
  and if it wasn't, the next rebuild deletes it."
  [client alias idx-name]
  (log/info "Swapping alias" alias "to point to index" idx-name)
  (try
    (search/swap-alias! client {:new-idx idx-name :alias alias})
    (catch Exception e
      (if (<= 400 (:status (ex-data e) 0) 499)
        (delete-own-index! client idx-name)
        (log/error "No answer to the switch, so it isn't known which index is live. If it is the"
                   "new one," idx-name "- it may miss what was saved during the rebuild."
                   "Reindex again."))
      (throw e))))

(defn- delete-old-indices!
  "Deletes every other index of the prefix, not just the one the alias
  previously pointed to: a rebuild that was killed leaves its own behind."
  [client prefix idx-name]
  (let [{:keys [deleted failed]} (search/delete-stale-indices! client prefix idx-name)]
    (doseq [idx deleted]
      (log/info "Deleted stale index" idx))
    (when (seq failed)
      (log/error "Failed to delete stale indices" failed))))

(defn rebuild!
  "Builds a new index from the database and makes `alias` point to it once it is
  complete. Search keeps the old index until then, and also if the rebuild
  fails before the switch: then the new index is deleted. If it fails after the
  switch, or the switch gets no answer, the new index is live, or may be, but
  may miss what was saved meanwhile: another rebuild is needed. Throws in every
  case.

  `target` says what to build, see the function of that name. Returns the new
  index's name and the ids of what was left out."
  [db {:keys [client]} {:keys [alias prefix mappings source fill! accept-fewer?]}]
  (with-lock db prefix
    (fn []
      (let [idx-name (str prefix "-" (search/gen-idx-name))
            state (try
                    (search/create-index! client idx-name mappings)
                    (log/info "Created index" idx-name)
                    (if source
                      (let [state (fill-index! client idx-name source)]
                        (when-not accept-fewer?
                          (check-size! client alias state))
                        state)
                      (fill! idx-name))
                    (catch Throwable t
                      (delete-own-index! client idx-name)
                      (throw t)))]
        (swap-alias! client alias idx-name)
        (let [state (if source
                      (try
                        (settle! db client idx-name source state)
                        (catch Throwable t
                          (log/error "The new index" idx-name "is live, but may miss what was"
                                     "saved during the rebuild. Reindex again.")
                          (throw t)))
                      state)
              skipped (vec (sort (:left-out state)))]
          (delete-old-indices! client prefix idx-name)
          ;; A few left out don't fail the run: some can't ever be indexed (no
          ;; polygon with any area), and failing would turn every deploy red.
          ;; Repeated here so the deploy log ends with them.
          (when (seq skipped)
            (log/error "Indexed without" (count skipped) "that can't be indexed,"
                       "see the errors above." (:label source) skipped))
          (log/info "All done!")
          {:idx-name idx-name :skipped skipped})))))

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
      ;; Like the search index (`index-batch!`): one revision that can't be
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

;; All documents given to `bulk-index!` go in one request, and all of them are
;; answered in it. What limits the size is ES http.max_content_length (default
;; 100mb): one big body either gets a 413 or hangs the async HTTP client.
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

(defn target
  "What `rebuild!` needs to know to rebuild the index `mode`:
  :alias     what the index is searched by
  :prefix    what its indices are named after. Others of the same prefix are
             deleted
  :mappings
  :source    what it is filled from, or
  :fill!     a function that fills it, for one that saves don't write to
  With :accept-fewer? too, its size isn't compared with the live one's."
  [db {:keys [client indices]} mode]
  (let [type-codes (keys types/all)]
    (case mode
      "search" {:alias (get-in indices [:sports-site :search])
                :prefix mode
                :mappings (:sports-site search/mappings)
                :source (search-source db type-codes)}
      "legacy" {:alias (get-in indices [:legacy-sports-site :search])
                :prefix mode
                :mappings (:legacy-sports-site search/mappings)
                :source (legacy-source db type-codes)}
      "lois" {:alias (get-in indices [:lois :search])
              ;; Named after the alias, where the others are after their mode:
              ;; the test system's lois_test-* never meets dev's lois-*.
              :prefix (get-in indices [:lois :search])
              :mappings (:lois search/mappings)
              :source (lois-source db)}
      "analytics" {:alias (get-in indices [:sports-site :analytics])
                   :prefix mode
                   :mappings (:analytics search/mappings)
                   :fill! (fn [idx-name]
                            (index-analytics2! db client idx-name type-codes (get-users db)))})))

(defn main
  "Rebuilds the index `mode`, see `target`."
  ([db search mode]
   (main nil db search mode))
  ([_system db search mode]
   (rebuild! db search (target db search mode))))

(defn reindex-lois!
  "Rebuilds the LOI search index. The first run replaces the lois index of old,
  which was indexed in place."
  [db search]
  (main db search "lois"))

(defn -main [& args]
  (let [accept-fewer? (some? (some #{accept-fewer-flag} args))
        args (remove #{accept-fewer-flag} args)
        mode (case (first args)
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
                      (rebuild! db search (assoc (target db search mode)
                                                 :accept-fewer? accept-fewer?)))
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
