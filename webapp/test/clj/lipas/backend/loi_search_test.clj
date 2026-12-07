(ns lipas.backend.loi-search-test
  "The LOI search behind the map's Muut kohteet tab: /actions/search-lois,
  run against Elasticsearch with LOIs enriched as the save path and the
  reindex enrich them (core/enrich-loi)."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.backend.core :as core]
            [lipas.backend.jwt :as jwt]
            [lipas.backend.search :as search]
            [lipas.data.loi :as loi-data]
            [lipas.test-utils :refer [->json <-json] :as tu]
            [qbits.spandex :as es]
            [ring.mock.request :as mock]))

(defonce test-system (atom nil))

(let [{:keys [once each]} (tu/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each))

(defn test-db [] (:lipas/db @test-system))
(defn test-search [] (:lipas/search @test-system))
(defn test-app [req] ((:lipas/app @test-system) req))

;;; Helpers ;;;

(def type->category
  (into {} (for [[cat-k {:keys [types]}] loi-data/categories
                 [_ {:keys [value]}] types]
             [value cat-k])))

(def places
  "A point well inside each municipality (lipas.backend.municipalities-test
  pins them), by city code."
  {91 [24.94 60.17] ; Helsinki
   837 [23.76 61.50] ; Tampere
   179 [25.73 62.24] ; Jyväskylä
   564 [25.47 65.01] ; Oulu
   698 [25.72 66.50]}) ; Rovaniemi

(defn- ->loi
  [{:keys [loi-type status coords] :or {status "active"} :as m}]
  (merge {:id (str (random-uuid))
          :event-date "2026-01-01T00:00:00.000Z"
          :status status
          :loi-category (type->category loi-type)
          :loi-type loi-type
          :geometries {:type "FeatureCollection"
                       :features [{:type "Feature"
                                   :geometry {:type "Point" :coordinates coords}}]}}
         (dissoc m :coords)))

(defn- index! [& lois]
  (doseq [loi lois]
    (core/index-loi! (test-search) loi :sync))
  lois)

(defn- search-lois
  "POSTs `body` to /actions/search-lois as `user` (default: a new admin)."
  ([body] (search-lois body (tu/gen-admin-user :db-component (test-db))))
  ([body user]
   (let [resp (test-app (-> (mock/request :post "/api/actions/search-lois")
                            (mock/content-type "application/json")
                            (mock/body (->json body))
                            (tu/token-header (jwt/create-token user))))]
     (assoc resp :parsed (try (<-json (:body resp)) (catch Exception _ nil))))))

(defn- ids [resp]
  (->> resp :parsed :results (map :id) set))

;;; Enrichment ;;;

(deftest enrichment-test
  (let [loi (->loi {:loi-type "fire-pit" :coords (places 837)})
        {:keys [search-meta]} (core/enrich-loi loi)]
    (testing "the municipality the LOI lies in, and its names in every language"
      (is (= [837] (-> search-meta :location :city-codes)))
      (is (= #{"Tampere" "Tammerfors"} (set (-> search-meta :location :city-names)))))
    (testing "the localized names of its type and category"
      (is (= {:fi "Tulentekopaikka" :se "Eldplats" :en "Fire pit"}
             (-> search-meta :loi-type :name)))
      (is (= (get-in loi-data/categories ["outdoor-recreation-facilities" :label])
             (-> search-meta :loi-category :name))))
    (testing "the geometry for geo queries and the point for distance, as before"
      (is (= [23.76 61.50] (-> search-meta :location :wgs84-point)))
      (is (seq (-> search-meta :location :geometries :geometries))))))

(deftest results-carry-municipality-not-search-internals-test
  (let [[loi] (index! (->loi {:loi-type "fire-pit" :coords (places 179)
                              :name {:fi "Laavu"}}))
        [result] (-> (search-lois {}) :parsed :results)]
    (is (= {:location {:city-codes [179]}} (:search-meta result)))
    (is (= (dissoc loi :search-meta) (dissoc result :search-meta))
        "the LOI comes back whole")))

;;; Filters ;;;

(def statuses ["active" "planned" "planning" "out-of-service-temporarily"])
(def loi-types ["fire-pit" "parking-spot" "rapid" "natural-attraction"])

(def corpus
  "A LOI for every place × type × status: 80, all point LOIs."
  (for [[city-code [lon lat]] places
        [i loi-type] (map-indexed vector loi-types)
        [j status] (map-indexed vector statuses)]
    (->loi {:loi-type loi-type
            :status status
            ;; distinct points, all well inside the municipality
            :coords [(+ lon (* 0.001 i)) (+ lat (* 0.001 j))]
            ::city-code city-code})))

(def boxes
  "Map areas, WGS84 [lon lat]: one over Helsinki and Tampere, one over Oulu and
  Rovaniemi, one over no LOI."
  [{:top-left [23.0 62.0] :bottom-right [26.0 60.0]}
   {:top-left [25.0 67.0] :bottom-right [26.0 64.5]}
   {:top-left [28.0 63.0] :bottom-right [29.0 62.0]}])

(defn- matches?
  "The model: what each filter means."
  [{:keys [loi-statuses loi-types city-codes bbox]} loi]
  (let [[lon lat] (-> loi :geometries :features first :geometry :coordinates)]
    (and (or (empty? loi-statuses) (contains? (set loi-statuses) (:status loi)))
         (or (empty? loi-types) (contains? (set loi-types) (:loi-type loi)))
         (or (empty? city-codes) (contains? (set city-codes) (::city-code loi)))
         (or (nil? bbox)
             (let [[x1 y1] (:top-left bbox)
                   [x2 y2] (:bottom-right bbox)]
               (and (<= x1 lon x2) (<= y2 lat y1)))))))

(defn- gen-some-of [xs]
  (gen/one-of [(gen/return nil)
               (gen/return [])
               (gen/vector-distinct (gen/elements xs) {:min-elements 1
                                                       :max-elements (count xs)})]))

(def gen-filters
  (gen/let [loi-statuses (gen-some-of statuses)
            loi-types (gen-some-of loi-types)
            ;; 49 (Espoo) has no LOIs
            city-codes (gen-some-of (conj (keys places) 49))
            bbox (gen/one-of [(gen/return nil) (gen/elements boxes)])
            location (gen/one-of [(gen/return nil)
                                  (gen/let [[lon lat] (gen/elements (vals places))
                                            distance (gen/choose 100 100000)]
                                    {:lon lon :lat lat :distance distance})])]
    (cond-> {:page-size 1000}
      loi-statuses (assoc :loi-statuses loi-statuses)
      loi-types (assoc :loi-types loi-types)
      city-codes (assoc :city-codes city-codes)
      bbox (assoc :bbox bbox)
      location (assoc :location location))))

(deftest filters-match-the-model-test
  ;; Every combination of the filters, with and without distance ranking,
  ;; finds exactly the LOIs the model says it should.
  (apply index! (map #(dissoc % ::city-code) corpus))
  (let [admin (tu/gen-admin-user :db-component (test-db))
        by-id (into {} (map (juxt :id identity)) corpus)
        result (tc/quick-check
                 100
                 (prop/for-all [filters gen-filters]
                               (let [resp (search-lois filters admin)
                                     expected (->> corpus (filter #(matches? filters %)) (map :id) set)]
                                 (and (= 200 (:status resp))
                                      (= expected (ids resp))
                                      (= (count expected) (-> resp :parsed :total))))))]
    (is (:pass? result)
        (let [filters (-> result :shrunk :smallest first)
              resp (search-lois filters admin)
              expected (->> corpus (filter #(matches? filters %)) (map :id) set)]
          (pr-str {:filters filters
                   :missing (map (comp #(select-keys % [:loi-type :status ::city-code]) by-id)
                                 (set/difference expected (ids resp)))
                   :extra (map (comp #(select-keys % [:loi-type :status ::city-code]) by-id)
                               (set/difference (ids resp) expected))})))))

(deftest region-filter-finds-areas-reaching-into-the-municipality-test
  ;; A nature reserve from Espoo across the border into Helsinki.
  (let [[reserve] (index! (assoc (->loi {:loi-type "nature-reserve" :coords nil})
                                 :geometries {:type "FeatureCollection"
                                              :features [{:type "Feature"
                                                          :geometry {:type "Polygon"
                                                                     :coordinates [[[24.55 60.165] [24.95 60.165]
                                                                                    [24.95 60.175] [24.55 60.175]
                                                                                    [24.55 60.165]]]}}]}))]
    (is (= #{(:id reserve)} (ids (search-lois {:city-codes [91]}))))
    (is (= #{(:id reserve)} (ids (search-lois {:city-codes [49]}))))
    (is (= #{} (ids (search-lois {:city-codes [837]}))))))

;;; Free text ;;;

(deftest free-text-test
  (let [[laavu tulipaikka kotiranta koski]
        (index! (->loi {:loi-type "fire-pit" :coords (places 837)
                        :name {:fi "Kotajärven laavu"}})
                ;; No name at all: found by its type and municipality only
                (->loi {:loi-type "fire-pit" :coords (places 91)})
                (->loi {:loi-type "parking-spot" :coords (places 179)
                        :name {:fi "Kotiranta" :se "Hemstranden"}})
                (->loi {:loi-type "rapid" :coords (places 564)
                        :name {:fi "Merikosken kuohut"}
                        :description {:fi "Upea maisema kalliolta"}}))
        found #(ids (search-lois {:search-string %}))]
    (testing "words are prefixes"
      (is (= #{(:id laavu)} (found "kotaj")))
      (is (= #{(:id laavu)} (found "Kotajärven"))))
    (testing "diacritics fold"
      (is (= #{(:id laavu)} (found "kotajarven"))))
    (testing "the name in another language"
      (is (= #{(:id kotiranta)} (found "hemstr"))))
    (testing "the type's name, in any language"
      (is (= #{(:id laavu) (:id tulipaikka)} (found "tulenteko")))
      (is (= #{(:id laavu) (:id tulipaikka)} (found "eldplats"))))
    (testing "the category's name"
      (is (= #{(:id koski)} (found "vesiolosuhteet"))))
    (testing "the municipality's name, in any language"
      (is (= #{(:id laavu)} (found "tammerfors")))
      (is (= #{(:id tulipaikka)} (found "helsinki"))))
    (testing "the description"
      (is (= #{(:id koski)} (found "kallio"))))
    (testing "every word must match, each in any field"
      (is (= #{(:id laavu)} (found "laavu tampere")))
      (is (= #{} (found "laavu helsinki"))))
    (testing "a dash separates words, as in the sports-site search"
      (is (= #{(:id laavu)} (found "tulenteko-tampere"))))
    (testing "blank finds everything"
      (is (= 4 (count (found "  ")))))
    (testing "text and filters combine"
      (is (= #{(:id tulipaikka)}
             (ids (search-lois {:search-string "tulenteko" :city-codes [91]})))))))

;;; Ranking and paging ;;;

(deftest nearest-first-test
  (let [[near far] (index! (->loi {:loi-type "fire-pit" :coords [25.0 60.5]
                                   :name {:fi "Laavu lähellä"}})
                           (->loi {:loi-type "fire-pit" :coords [25.0 62.5]
                                   :name {:fi "Laavu kaukana"}}))
        order (fn [lat]
                (->> (search-lois {:search-string "laavu"
                                   :location {:lon 25.0 :lat lat :distance 1000}})
                     :parsed :results (map :id)))]
    (is (= [(:id near) (:id far)] (order 60.4)))
    (is (= [(:id far) (:id near)] (order 62.6)))))

(deftest paging-test
  (let [lois (apply index! (for [i (range 7)]
                             (->loi {:loi-type "fire-pit" :coords [25.0 (+ 60.0 (* 0.1 i))]})))
        admin (tu/gen-admin-user :db-component (test-db))
        page (fn [n] (:parsed (search-lois {:page n
                                            :page-size 3
                                            :location {:lon 25.0 :lat 60.0 :distance 1000}}
                                           admin)))
        pages (map page [0 1 2 3])]
    (is (= [7 7 7 7] (map :total pages)) "every page tells the total")
    (is (= [3 3 1 0] (map (comp count :results) pages)))
    (is (= (map :id lois) (mapcat #(map :id (:results %)) pages))
        "pages follow one another without gaps or overlap, nearest first")))

(deftest default-page-size-test
  (apply index! (for [i (range (inc core/lois-default-page-size))]
                  (->loi {:loi-type "fire-pit" :coords [25.0 (+ 60.0 (* 0.01 i))]})))
  (let [{:keys [total results]} (:parsed (search-lois {}))]
    (is (= (inc core/lois-default-page-size) total))
    (is (= core/lois-default-page-size (count results)))))

;;; Request validation ;;;

(deftest invalid-requests-test
  (doseq [[label body] [["unknown type" {:loi-types ["kekkosen-ulkoilu"]}]
                        ["unknown status" {:loi-statuses ["kekkonen"]}]
                        ["page past the result window" {:page 50}]
                        ["page too large" {:page-size 1001}]
                        ["page size zero" {:page-size 0}]
                        ["bbox corner not a coordinate" {:bbox {:top-left ["a" 1]
                                                                :bottom-right [1 2]}}]
                        ["city code not a number" {:city-codes ["Tampere"]}]]]
    (testing label
      (is (= 400 (:status (search-lois body)))))))

;;; Save path and mapping ;;;

(deftest saved-loi-is-found-by-its-municipality-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        loi (->loi {:loi-type "dog-swimming-area" :coords (places 837)})
        save (test-app (-> (mock/request :post "/api/actions/save-loi")
                           (mock/content-type "application/json")
                           (mock/body (->json loi))
                           (tu/token-header (jwt/create-token admin))))]
    (is (= 200 (:status save)))
    (is (= #{(:id loi)} (ids (search-lois {:city-codes [837]} admin))))
    (is (= #{(:id loi)} (ids (search-lois {:search-string "koirien" :city-codes [837]} admin)))
        "found by the Finnish name of its type")))

(deftest search-on-an-index-without-lois-test
  ;; A new environment's lois index has only the declared fields until the
  ;; first LOI maps the rest dynamically (e.g. the id the sort breaks ties on).
  (let [{:keys [client]} (test-search)
        idx "lois_empty_probe_test"]
    (try
      (search/create-index! client idx (:lois search/mappings))
      (let [body (core/->lois-es-query {:search-string "laavu"
                                        :loi-statuses ["active"]
                                        :loi-types ["fire-pit"]
                                        :city-codes [837]
                                        :bbox {:top-left [23.0 62.0] :bottom-right [26.0 60.0]}
                                        :location {:lon 25.0 :lat 61.0 :distance 1000}})
            resp (search/search client idx body)]
        (is (= 200 (:status resp)))
        (is (= 0 (-> resp :body :hits :total :value))))
      (finally
        (try (search/delete-index! client idx) (catch Exception _ nil))))))

(defn- field-types [client idx]
  (let [props (-> (es/request client {:method :get :url (str "/" idx "/_mapping")})
                  :body vals first :mappings :properties)]
    {:city-codes (get-in props [:search-meta :properties :location :properties :city-codes :type])
     :city-names (get-in props [:search-meta :properties :location :properties :city-names :type])
     :type-name-fi (get-in props [:search-meta :properties :loi-type :properties :name :properties :fi :type])}))

(deftest search-fields-reach-an-index-created-before-them-test
  ;; Production's lois index predates the search fields. Startup puts them
  ;; onto it (search/put-lois-fields!) — before or after LOIs carrying them
  ;; have been indexed, which maps them dynamically.
  (let [{:keys [client]} (test-search)
        old-mapping {:settings {:index (merge {:analysis search/folding-analysis}
                                              tu/test-index-settings)}
                     :mappings {:date_detection false
                                :properties {:event-date {:type "date"}
                                             :search-meta.location.wgs84-point {:type "geo_point"}
                                             :search-meta.location.geometries {:type "geo_shape"}}}}
        loi (core/enrich-loi (->loi {:loi-type "fire-pit" :coords (places 837)}))]
    (doseq [[label idx index-first?] [["put onto a fresh old index" "lois_mapping_probe_a_test" false]
                                      ["put after a LOI was mapped dynamically" "lois_mapping_probe_b_test" true]]]
      (testing label
        (try
          (search/create-index! client idx old-mapping)
          (when index-first?
            (search/index! client idx :id loi :sync))
          (search/put-lois-fields! client idx)
          (search/put-lois-fields! client idx)
          (is (= {:city-codes "long" :city-names "text" :type-name-fi "text"}
                 (field-types client idx)))
          (finally
            (try (search/delete-index! client idx) (catch Exception _ nil))))))))
