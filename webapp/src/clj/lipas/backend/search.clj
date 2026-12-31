(ns lipas.backend.search
  (:require
    [clojure.core.async :as async]
    [clojure.string :as str]
    [lipas.data.prop-types :as prop-types]
    [qbits.spandex :as es]
    [qbits.spandex.utils :as es-utils]
    [taoensso.timbre :as log]))

(def es-type "_doc") ; See https://bit.ly/2wslBqY

(def legacy-date-format "yyyy-MM-dd HH:mm:ss.SSS")

(def max-result-window
  "`index.max_result_window` per index: the largest `from + size` Elasticsearch
  accepts for a plain (non-`search_after`) search. Anything above it is
  rejected with an error, so paging callers — `lipas.backend.api.v2` and
  `lipas.backend.api.v1.search` — have to check the requested page against this
  rather than let ES turn a deep page into a 500. Kept here next to the index
  settings that apply it, because the two must never drift apart.

  The legacy index holds the same sports sites as `:sports-site` (49k and
  growing), so it gets the same window: at ES's 10000 default most of the
  corpus was simply unreachable through the V1 list route."
  {:sports-site 60000
   :legacy-sports-site 60000
   :lois 50000})

(defn create-cli
  [{:keys [hosts user password]}]
  (es/client {:hosts       hosts
              :http-client {:basic-auth {:user     user
                                         :password password}}}))

(defn close-cli
  "Close a client created by create-cli, releasing its connection pool and
   background I/O-reactor threads. Without this the RestClient leaks those
   resources on every system halt/reset (it is not reliably closed by GC)."
  [client]
  (es/close! client))

;; Index analysis settings
;;
;; `folding-analysis` makes free-text search diacritic-insensitive: the custom
;; `default` analyzer overrides the standard analyzer for every text field at
;; both index- and search-time, so e.g. "Njalla" matches "Njálla" and
;; "thorsteinn" matches "Þorsteinn". `asciifolding` is a Lucene core filter — no
;; plugin required. It covers á→a, č→c, đ→d, Þ→th, etc.
;;
;; The `eng` char_filter handles the one case asciifolding gets "wrong" for our
;; users: the Sami eng ŋ folds to "n" by default, but users type "ng"
;; (Deatŋu → "deatngu"). The mapping runs before tokenization/folding.
(def folding-analysis
  {:char_filter
   {:eng {:type "mapping" :mappings ["ŋ => ng" "Ŋ => NG"]}}
   :analyzer
   {:default
    {:type        "custom"
     :char_filter ["eng"]
     :tokenizer   "standard"
     :filter      ["lowercase" "asciifolding"]}}})

(defn- collation-field
  "An `icu_collation_keyword` sub-field for locale-correct sorting. Unlike a
  plain keyword (raw Unicode code-point order, where 'Ä' sorts after 'Z') this
  sorts accented letters in the given locale's collation order. Requires the
  analysis-icu plugin (see elasticsearch/Dockerfile)."
  [language]
  {:type "icu_collation_keyword" :language language})

(defn- text-with-sort
  "Text field with a `keyword` sub-field (exact match / aggregations) plus a
  `sort` sub-field collated for `language`, used by the UI for name sorting."
  [language]
  {:type   "text"
   :fields {:keyword {:type "keyword"}
            :sort    (collation-field language)}})

(def ^:private text-with-keyword
  "Full-text searchable, with a `keyword` sub-field for exact match /
  aggregations."
  {:type "text" :fields {:keyword {:type "keyword"}}})

(def ^:private search-meta-sort-fields
  "Sort-only keys for the free-text columns of the results table
  (lipas.utils/->sortable-text). The payload fields themselves can't carry
  these: a value like \"-\" — what users type into a mandatory field they have
  nothing to put in — is legal content that must be returned as-is, but
  sorting on it puts a block of apparently empty rows at the top in ascending
  order, above the real data, while rows with no value at all sort to the
  bottom. ->sortable-text yields nil for those, so the field is absent here
  and both kinds of empty sort to the same end. Single-value, no locale
  variants, hence one Finnish collation like search-meta.name."
  {:search-meta.sort.marketing-name (collation-field "fi")
   :search-meta.sort.www (collation-field "fi")
   :search-meta.sort.email (collation-field "fi")
   :search-meta.sort.phone-number (collation-field "fi")
   :search-meta.sort.address (collation-field "fi")
   :search-meta.sort.postal-office (collation-field "fi")})

(def ^:private size-fields
  "See lipas.backend.gis/total-size"
  {:search-meta.location.size.area-m2 {:type "long"}
   :search-meta.location.size.length-m {:type "long"}})

;; Helper functions for generating explicit ES mappings from prop-types

(defn- prop-type->es-mapping
  "Converts a property type definition to an Elasticsearch field mapping."
  [data-type]
  (case data-type
    "numeric"   {:type "double"}
    "boolean"   {:type "boolean"}
    "string"    {:type "text" :fields {:keyword {:type "keyword"}}}
    "enum"      {:type "keyword"}
    "enum-coll" {:type "keyword"}
    ;; fallback
    {:type "keyword"}))

(defn- generate-property-mappings
  "Generates ES mappings for all property fields from prop-types/all."
  []
  (reduce-kv
    (fn [acc prop-key prop-def]
      (let [field-name (keyword (str "properties." (name prop-key)))
            data-type (:data-type prop-def)
            mapping (prop-type->es-mapping data-type)]
        (assoc acc field-name mapping)))
    {}
    prop-types/all))

(def total-fields-limit 450)

(defn generate-explicit-mapping
  "Generates explicit Elasticsearch mapping for sports_sites_current index.

  Uses strict dynamic mode to prevent index bloat from nested activity structures.
  Programmatically generates mappings for all 181 property fields from prop-types.

  Returns a map with :settings and :mappings keys suitable for create-index!."
  []
  (let [;; Core fields that ARE QUERIED
        core-fields
        {:lipas-id {:type "integer"}
         :status {:type "keyword"}  ; queried by V2 API filter
         :event-date {:type "date"}  ; might be used for sorting
         :type.type-code {:type "integer"}  ; queried by V2 API filter
         :type.size-category {:type "keyword"}  ; ice halls have size category (small/competition/large)
         :construction-year {:type "integer"}  ; might be used for range queries
         :decommission-year {:type "integer"}  ; decommissioned-sites stats
         :admin {:type "keyword"}  ; queried by V2 API filter
         :owner {:type "keyword"}  ; queried by V2 API filter
         ;; org-management ownership fields carried in the document (the
         ;; queryable copies live under search-meta.editor-org-ids/owner-org-id)
         :owner-org-id {:type "keyword"}
         :edit-grants {:type "keyword"}
         :name {:type "text" :fields {:keyword {:type "keyword"}}}  ; full-text search
         ;; Queried by the UI as name-localized.*^3 — sub-fields must be
         ;; indexed or Swedish/English names are unsearchable. The schema
         ;; allows only :se and :en (Finnish lives in :name). Sortable in
         ;; the results table, hence text-with-sort.
         :name-localized.se (text-with-sort "sv")
         :name-localized.en (text-with-sort "en")
         ;; Free-text user-entered fields the results table offers as sort
         ;; columns. They sort on search-meta.sort.* rather than a `sort`
         ;; sub-field of their own — see the search-meta-sort-fields comment.
         :marketing-name text-with-keyword
         :www text-with-keyword
         :email text-with-keyword  ; simple_query_string queries this
         :phone-number text-with-keyword  ; simple_query_string queries this
         :renovation-years {:type "integer"}  ; sortable column (array; asc sorts by min)
         :comment {:type "text" :fields {:keyword {:type "keyword"}}}
         ;; Location fields that ARE QUERIED
         :location.city.city-code {:type "integer"}  ; queried by V2 API filter
         :location.city.neighborhood {:type "text" :fields {:keyword {:type "keyword"}}}
         :location.address text-with-keyword
         :location.postal-code {:type "keyword"}
         :location.postal-office text-with-keyword}

        ;; Geographic fields
        geo-fields
        {:search-meta.location.wgs84-point {:type "geo_point"}
         :search-meta.location.wgs84-center {:type "geo_point"}
         :search-meta.location.wgs84-end {:type "geo_point"}
         :search-meta.location.geometries {:type "geo_shape"}}

        ;; Search-meta enrichment fields (multilingual and computed)
        ;; Name fields the UI offers as sort columns get an icu_collation_keyword
        ;; `sort` sub-field (see text-with-sort). LIPAS locale `se` is Swedish,
        ;; hence the "sv" ICU collation.
        search-meta-fields
        {:search-meta.name (text-with-sort "fi")
         :search-meta.admin.name.fi (text-with-sort "fi")
         :search-meta.admin.name.se (text-with-sort "sv")
         :search-meta.admin.name.en (text-with-sort "en")
         :search-meta.owner.name.fi (text-with-sort "fi")
         :search-meta.owner.name.se (text-with-sort "sv")
         :search-meta.owner.name.en (text-with-sort "en")
         :search-meta.location.city.name.fi (text-with-sort "fi")
         :search-meta.location.city.name.se (text-with-sort "sv")
         :search-meta.location.city.name.en (text-with-sort "en")
         :search-meta.location.province.id {:type "integer"}
         :search-meta.location.province.name.fi text-with-keyword
         :search-meta.location.province.name.se text-with-keyword
         :search-meta.location.province.name.en text-with-keyword
         :search-meta.location.avi-area.id {:type "integer"}
         :search-meta.location.avi-area.name.fi text-with-keyword
         :search-meta.location.avi-area.name.se text-with-keyword
         :search-meta.location.avi-area.name.en text-with-keyword
         :search-meta.type.name.fi (text-with-sort "fi")
         :search-meta.type.name.se (text-with-sort "sv")
         :search-meta.type.name.en (text-with-sort "en")
         ;; Tags are multilingual arrays - keep as keyword for exact matching
         :search-meta.type.tags.fi {:type "keyword"}
         :search-meta.type.tags.se {:type "keyword"}
         :search-meta.type.tags.en {:type "keyword"}
         ;; Main/sub-category are sortable results-table columns
         :search-meta.type.main-category.name.fi (text-with-sort "fi")
         :search-meta.type.main-category.name.se (text-with-sort "sv")
         :search-meta.type.main-category.name.en (text-with-sort "en")
         :search-meta.type.sub-category.name.fi (text-with-sort "fi")
         :search-meta.type.sub-category.name.se (text-with-sort "sv")
         :search-meta.type.sub-category.name.en (text-with-sort "en")
         :search-meta.fields.field-types {:type "keyword"}
         :search-meta.audits.latest-audit-date {:type "date"}
         ;; NEW: Activity keys array for filtering
         :search-meta.activities {:type "keyword"}
         ;; org-management: ownership / editor-org filtering (Q1 + :org-editor)
         :search-meta.owner-org-id {:type "keyword"}
         ;; denormalized owner org display name (F15) — so any viewer sees a
         ;; name instead of a raw org UUID
         :search-meta.owner-org-name text-with-keyword
         :search-meta.editor-org-ids {:type "keyword"}}

        ;; Disabled fields - stored in _source but not indexed (display-only)
        disabled-fields
        {:activities {:enabled false}  ; indexed via search-meta.activities instead
         :location.geometries {:enabled false}  ; indexed via search-meta.location.geometries instead
         :search-meta.location.simple-geoms {:enabled false}
         ;; Display-only fields (never queried, only retrieved)
         :reservations-link {:enabled false}
         :renovations {:enabled false}
         :fields {:enabled false}
         :locker-rooms {:enabled false}
         :circumstances {:enabled false}
         :audits {:enabled false}
         :ptv {:enabled false}
         ;; Swimming pool specific fields (type 3110, 3130)
         :building {:enabled false}
         :conditions {:enabled false}
         :energy-saving {:enabled false}
         :facilities {:enabled false}
         :pools {:enabled false}
         :saunas {:enabled false}
         :slides {:enabled false}
         :water-treatment {:enabled false}
         ;; Ice stadium specific fields (type 2510, 2520)
         :envelope {:enabled false}
         :refrigeration {:enabled false}
         :rinks {:enabled false}
         :ventilation {:enabled false}
         ;; Other fields
         :energy-consumption {:enabled false}
         :hall-id {:enabled false}
         ;; Site-level image links (display-only, edited via :images-manager role)
         :images {:enabled false}}

        ;; Legacy properties that exist in DB but are not in prop-types/all
        ;; Stored in _source but not indexed (display-only)
        legacy-property-mappings
        {:properties.accessible? {:enabled false}
         :properties.adp-readiness? {:enabled false}
         :properties.platforms-1m-count {:enabled false}
         :properties.platforms-3m-count {:enabled false}
         :properties.platforms-5m-count {:enabled false}
         :properties.platforms-7.5m-count {:enabled false}
         :properties.platforms-10m-count {:enabled false}
         :properties.pool-2-length-m {:enabled false}
         :properties.pool-2-width-m {:enabled false}
         :properties.pool-2-min-depth-m {:enabled false}
         :properties.pool-2-max-depth-m {:enabled false}
         :properties.pool-2-temperature-c {:enabled false}
         :properties.pool-2-tracks-count {:enabled false}
         :properties.pool-3-length-m {:enabled false}
         :properties.pool-3-width-m {:enabled false}
         :properties.pool-3-min-depth-m {:enabled false}
         :properties.pool-3-max-depth-m {:enabled false}
         :properties.pool-3-temperature-c {:enabled false}
         :properties.pool-4-temperature-c {:enabled false}
         :properties.radio-and-tv-capabilities? {:enabled false}
         :properties.water-slides-count {:enabled false}
         :properties.waterslides-total-length-m {:enabled false}}

        ;; Programmatically generated property mappings
        property-mappings (generate-property-mappings)

        ;; Combine all mappings
        all-properties (merge core-fields
                              geo-fields
                              size-fields
                              search-meta-sort-fields
                              search-meta-fields
                              property-mappings
                              legacy-property-mappings
                              disabled-fields)]

    {:settings
     {:max_result_window (:sports-site max-result-window)
      :index {:mapping   {:total_fields {:limit total-fields-limit}}
              :analysis  folding-analysis}}
     :mappings
     {:dynamic "strict"
      :date_detection false
      :properties all-properties}}))

;; Unified mapping definitions for all Elasticsearch indices
(defn generate-analytics-mapping
  "Extends sports-site mapping with analytics-specific fields for historical
  revision data."
  []
  (-> (generate-explicit-mapping)
      (assoc-in [:settings :index :mapping :total_fields :limit] (+ total-fields-limit 50))
      (update-in [:mappings :properties] merge
                 {:id         {:type "keyword"}
                  :doc-status {:type "keyword"}
                  :created-at {:type "date"}
                  ;; PTV adoption dashboards aggregate over the revision history
                  ;; (e.g. first :ptv revision per site). Unindexed, every such
                  ;; query needs a _source runtime script over all revisions (~30s
                  ;; on prod), so index the scalar integration fields. dynamic false
                  ;; keeps the localized texts and audit in _source only.
                  :ptv        {:dynamic false
                               :properties
                               {:org-id              {:type "keyword"}
                                :sync-enabled        {:type "boolean"}
                                :publishing-status   {:type "keyword"}
                                :last-sync           {:type "date" :ignore_malformed true}
                                :service-ids         {:type "keyword"}
                                :service-channel-ids {:type "keyword"}
                                :languages           {:type "keyword"}}}
                  :author     {:dynamic false
                               :properties
                               {:id          {:type "keyword"}
                                :email       {:type "keyword"}
                                :status      {:type "keyword"}
                                :permissions {:enabled false}}}})))

(def kb-mapping
  "Knowledge base for the AI help assistant: task-shaped per-language
   entries with Gemini embeddings for hybrid BM25 + kNN retrieval.
   Strict mapping — never let ES guess field types here (see the
   dense_vector comment on :legacy-sports-site below)."
  {:mappings
   {:dynamic "strict"
    :properties
    {:id              {:type "keyword"}
     :title           {:type "text" :analyzer "finnish"
                       :fields {:se {:type "text" :analyzer "swedish"}
                                :en {:type "text" :analyzer "english"}}}
     :body            {:type "text" :analyzer "finnish"
                       :fields {:se {:type "text" :analyzer "swedish"}
                                :en {:type "text" :analyzer "english"}}}
     :lang            {:type "keyword"}
     :source-type     {:type "keyword"}
     :source-ref      {:type "keyword"}
     :deep-link       {:type "keyword" :index false}
     :type-codes      {:type "integer"}
     :updated-at      {:type "date"}
     :content-hash    {:type "keyword"}
     :embedding-model {:type "keyword"}
     :review-status   {:type "keyword"}
     :embedding       {:type "dense_vector"
                       :dims 768
                       :index true
                       :similarity "cosine"}}}})

(def assistant-logs-mapping
  "One doc per AI-assistant exchange; feeds the Kibana views for
   most-asked topics and escalation rate."
  {:mappings
   {:dynamic "strict"
    :properties
    {:user-hash  {:type "keyword"}
     :created-at {:type "date"}
     :question   {:type "text" :analyzer "finnish"}
     :answer     {:type "text" :analyzer "finnish"}
     :sources    {:type "keyword"}
     :actions    {:type "keyword"}
     :escalated? {:type "boolean"}
     :context    {:type "keyword" :index false}
     :took-ms    {:type "integer"}
     ;; Tool-loop telemetry: how many tool rounds an answer took and
     ;; whether it ran into max-tool-iterations — the data for tuning
     ;; the budget instead of guessing.
     :tool-rounds        {:type "integer"}
     :budget-exhausted?  {:type "boolean"}}}})

(def lois-properties
  "The fields of the lois index the LOI search depends on. The rest of a LOI
  is mapped dynamically. Startup also puts these onto an existing index
  (`put-lois-fields!`), so saves carry a field added here at once, and a LOI
  reindex (`lipas.search-indexer/reindex-lois!`) fills it in for the rest.

  Each is declared as ES would map it dynamically (long, text with a keyword
  sub-field), so a LOI indexed before startup has put them can't make the
  put conflict."
  (let [text {:type "text"
              :fields {:keyword {:type "keyword" :ignore_above 256}}}
        localized-text {:properties {:fi text :se text :en text}}]
    {:event-date {:type "date"}
     :search-meta
     {:properties
      {:location {:properties
                  {:wgs84-point {:type "geo_point"}
                   :geometries {:type "geo_shape"}
                   :city-codes {:type "long"}
                   :city-names text}}
       :loi-type {:properties {:name localized-text}}
       :loi-category {:properties {:name localized-text}}}}}))

(def mappings
  "All Elasticsearch index mappings. Used by system initialization and tests."
  {:sports-site   (generate-explicit-mapping)
   :analytics     (generate-analytics-mapping)
   :kb            kb-mapping
   :assistant     assistant-logs-mapping
   :lois          {:settings
                   {:max_result_window (:lois max-result-window)
                    :index {:analysis folding-analysis}}
                   :mappings
                   {:date_detection false
                    :properties lois-properties}}
   :legacy-sports-site
   {:settings
    {:max_result_window (:legacy-sports-site max-result-window)}
    :mappings
    {:date_detection false
     :properties
     {;; Raw GeoJSON kept in _source for API responses only. Must not be
      ;; indexed: coordinates are float arrays and ES 8.11+ dynamic mapping
      ;; guesses arrays of 128+ floats as dense_vector, after which docs
      ;; with other geometries fail to index. Geo queries use the explicitly
      ;; mapped fields below instead.
      :location.geometries        {:type "object" :enabled false}
      :location.coordinates.wgs84 {:type "geo_point"}
      :location.geom-coll         {:type "geo_shape"}
      ;; Fields queried by the V1 API. Everything else (legacy camelCase
      ;; properties etc.) is left to dynamic mapping because V1 search
      ;; multi_matches against "*".
      :sportsPlaceId              {:type "long"}
      :type.typeCode              {:type "integer"}
      :location.city.cityCode     {:type "integer"}
      :properties.mayBeShownInExcursionMapFi   {:type "boolean"}
      :properties.mayBeShownInHarrastuspassiFi {:type "boolean"}
      :lastModified               {:type   "date"
                                   :format legacy-date-format}}}}})

(defn gen-idx-name
  "Returns index name generated from current timestamp that is
  a valid ElasticSearch alias. Example: \"2017-08-13t14-44-42-761\""
  []
  (-> (java.time.LocalDateTime/now)
      str
      (str/lower-case)
      (str/replace #"[:|.]" "-")))

(defn index-exists?
  [client index-name]
  (let [resp (es/request client {:method :head
                                 :url    (es-utils/url [index-name])
                                 :exception-handler (fn [e]
                                                      (if (and (instance? org.elasticsearch.client.ResponseException e)
                                                               (= 404 (-> e
                                                                          (.getResponse)
                                                                          (.getStatusLine)
                                                                          (.getStatusCode))))
                                                        {:status 404}
                                                        (throw e)))})]
    (= 200 (:status resp))))

(defn create-index!
  [client index mappings]
  (es/request client {:method :put
                      :url    (es-utils/url [index])
                      :body   mappings}))

(def added-sports-site-fields
  "Fields added to the strict :sports-site (and :analytics) mapping after the
  live indices were created. A strict index rejects every document carrying
  an unmapped field, so until the next full reindex each save of such a
  document would fail after its DB commit. ES does accept new fields on an
  existing mapping: startup puts these onto existing indices
  (`put-added-fields!`). Keep them identical to `generate-explicit-mapping`."
  (merge {:decommission-year {:type "integer"}}
         search-meta-sort-fields
         size-fields))

(defn put-added-fields!
  "Adds `added-sports-site-fields` to the mapping of existing `index`."
  [client index]
  (es/request client {:method :put
                      :url    (es-utils/url [index "_mapping"])
                      :body   {:properties added-sports-site-fields}}))

(defn put-lois-fields!
  "Adds `lois-properties` to the mapping of existing lois `index`. Fields it
  already has are left as they are; ES refuses a changed type, which is
  never what this is for."
  [client index]
  (es/request client {:method :put
                      :url    (es-utils/url [index "_mapping"])
                      :body   {:properties lois-properties}}))

(defn delete-index!
  [client index]
  (es/request client {:method :delete
                      :url    (es-utils/url [index])}))

(defn index!
  ([client idx-name id-fn data]
   (index! client idx-name id-fn data false))
  ([client idx-name id-fn data sync?]
   (es/request client {:method       :put
                       :url          (es-utils/url [idx-name es-type (id-fn data)])
                       :body         data
                       :query-string (when sync? {:refresh "wait_for"})})))

(defn delete!
  [client idx-name id]
  (es/request client {:method :delete
                      :url    (es-utils/url [idx-name es-type id])}))

(defn bulk-index!
  ([client data]
   ;; Return a future to keep consistent with previous impl
   (future
     ;; Short-circuit on empty data: spandex would still send a request with
     ;; an empty body, which ES rejects with 400 "request body is required".
     (if (empty? data)
       {}
       (let [{:keys [input-ch output-ch]}
             (es/bulk-chan client {:flush-threshold         100
                                   :flush-interval          5000
                                   :max-concurrent-requests 3})]

         (async/put! input-ch data)
         (async/close! input-ch)

         (when-let [[_job resp] (async/<!! output-ch)]
           (async/close! output-ch)
           (when (instance? Throwable resp)
             (throw (ex-info "Bulk index request failed"
                             {:status (when (instance? clojure.lang.IExceptionInfo resp)
                                        (-> resp ex-data :status))}
                             resp)))
           ;; ES rejects documents one by one (an invalid geo_shape, say) and
           ;; still answers 200, so name them: the counts only say `nil`.
           (let [items (map (comp second first) (-> resp :body :items))]
             (doseq [{:keys [_id _index error]} items
                     :when error]
               (log/error "Elasticsearch rejected document" _id "in" _index "-"
                          (:type error) (:reason error)))
             (frequencies (map :result items)))))))))

(defn bulk!
  "Sends bulk `operations` (action and document maps, as Elasticsearch takes
  them) in one request and waits for the answer. Returns the set of ids that
  Elasticsearch refused, after logging why: it judges documents one by one (an
  invalid geo_shape, say) and still answers 200. Throws if the whole request
  fails, or if a document was turned away for a reason that isn't the
  document's: Elasticsearch is too busy, or something is wrong with it."
  [client operations]
  (if (empty? operations)
    #{}
    (let [resp (es/request client {:method  :post
                                   :url     "/_bulk"
                                   :headers {"Content-Type" "application/x-ndjson"}
                                   :body    (es/chunks->body operations)})
          ;; Ids come back as strings, in the order of the operations
          ids (keep #(some-> (or (:index %) (:delete %)) :_id) operations)]
      (into #{}
            (keep (fn [[id item]]
                    (let [{:keys [_index error status]} (second (first item))]
                      (when (and error (or (= 429 status) (<= 500 status)))
                        (throw (ex-info (str "Elasticsearch couldn't take document " id ": "
                                             (:type error) " " (:reason error))
                                        {:id id :item-status status})))
                      (when error
                        (log/error "Elasticsearch rejected document" id "in" _index "-"
                                   (:type error) (:reason error) (:reason (:caused_by error)))
                        id))))
            (map vector ids (-> resp :body :items))))))

(defn count-documents
  "How many documents `index` holds, those just indexed included."
  [client index]
  (es/request client {:method :post :url (es-utils/url [index :_refresh])})
  (-> (es/request client {:method :get :url (es-utils/url [index :_count])})
      :body
      :count))

(defn bulk-index-sync!
  ([client data]
   (let [{:keys [input-ch output-ch]}
         (es/bulk-chan client {:url                     "/_bulk?refresh=wait_for"
                               :flush-threshold         100
                               :flush-interval          5000
                               :max-concurrent-requests 3})]

     (async/put! input-ch data)
     (async/close! input-ch)

     (when-let [[_job resp] (async/<!! output-ch)]
       (async/close! output-ch)
       (->> resp
            :body
            :items
            (map (comp :result second first))
            frequencies)))))

(defn current-idxs
  "Returns a coll containing current index(es) pointing to alias."
  [client {:keys [alias]}]
  (let [res (es/request client {:method :get
                                :url (es-utils/url ["*" "_alias" alias])
                                :exception-handler (constantly nil)})]
    (not-empty (keys (:body res)))))

(defn swap-alias!
  "Swaps alias to point to new-idx. Possible existing aliases will be removed.

  An index that has the alias's own name is deleted in the same atomic
  request: Elasticsearch refuses an alias whose name an index already has.
  On a new cluster the backend's startup creates such an index for every
  configured name (see `:lipas/search`), so the first reindex would fail."
  [client {:keys [new-idx alias] :or {alias "sports_sites"}}]
  (let [old-idxs (current-idxs client {:alias alias})
        index-of-same-name? (and (empty? old-idxs) (index-exists? client alias))
        actions  (cond-> (mapv #(hash-map :remove {:index % :alias alias}) old-idxs)
                   index-of-same-name? (conj {:remove_index {:index alias}})
                   :always (conj {:add {:index new-idx :alias alias}}))]
    (when index-of-same-name?
      (log/warn "Deleting index" alias "to make it an alias of" new-idx))
    (es/request client {:method :post
                        :url    (es-utils/url [:_aliases])
                        :body   {:actions actions}})
    old-idxs))

(defn indices-matching
  "Returns a set of index names (strings) matching the pattern `<prefix>-*`.
  Returns #{} when nothing matches or the request fails."
  [client prefix]
  (let [res (es/request client {:method            :get
                                :url               (es-utils/url [(str prefix "-*") "_alias"])
                                :exception-handler (constantly nil)})]
    (into #{} (map name) (keys (:body res)))))

(defn delete-stale-indices!
  "Deletes every `<prefix>-*` index except `keep-idx`.

  Unlike deleting only the index the alias previously pointed to, this reclaims
  orphans left behind by earlier runs that failed after the alias swap (an
  orphaned index is no longer on the alias, so nothing else would ever delete
  it). Each delete is guarded so a single failure can't strand the rest of the
  sweep or abort the surrounding re-index.

  Returns `{:deleted [...] :failed [...]}` with the index names in each outcome."
  [client prefix keep-idx]
  (reduce (fn [acc idx]
            (try
              (delete-index! client idx)
              (update acc :deleted conj idx)
              (catch Exception _e
                (update acc :failed conj idx))))
          {:deleted [] :failed []}
          (disj (indices-matching client prefix) keep-idx)))

(defn create-alias!
  [client {:keys [alias idx-name]}]
  (es/request client {:method :post
                      :url    (es-utils/url [:_aliases])
                      :body   {:actions [{:add {:index idx-name :alias alias}}]}}))

(defn search
  [client idx-name params]
  (assert idx-name)
  (es/request client {:method :get
                      :url    (es-utils/url [idx-name :_search])
                      :body   params}))

(defn fetch-document
  [client idx-name doc-id]
  (assert idx-name)
  (assert doc-id)
  (es/request client {:method :get
                      :url    (es-utils/url [idx-name :_doc doc-id])}))

(defn scroll
  [client idx-name params]
  (assert idx-name)
  (es/scroll-chan client {:method :get
                          :url    (es-utils/url [idx-name :_search])
                          :body   params}))

(defn more?
  "Returns true if result set was limited considering
  page-size and requested page, otherwise false."
  [results page-size page]
  (let [total (-> results :hits :total)
        n     (count (-> results :hits :hits))]
    (< (+ (* page page-size) n) total)))

(def partial? "Alias for `more?`" more?)

(defn wrap-es-bulk
  [es-index _es-type id-fn entry]
  [{:index {:_index es-index
            ;;:_type  es-type
            :_id    (id-fn entry)}}
   entry])

(defn ->bulk [es-index id-fn data]
  (reduce into (map (partial wrap-es-bulk es-index es-type id-fn) data)))
