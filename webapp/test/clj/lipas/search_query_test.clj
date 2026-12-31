(ns lipas.search-query-test
  "The map search's query builder must only reference fields the
   sports-site mapping has — ES answers a query on an unmapped path with
   zero hits instead of an error. Covers every filter, every sortable
   results-table column, every locale and both search modes."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [lipas.backend.core :as core]
            [lipas.backend.search :as search]
            [lipas.data.prop-types :as prop-types]
            [lipas.data.types :as types]
            [lipas.search-query :as search-query]
            [lipas.test-utils :refer [->json <-json] :as tu]
            [ring.mock.request :as mock]))

(defonce test-system (atom nil))

(let [{:keys [once each]} (tu/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each))

(defn test-app [req] ((:lipas/app @test-system) req))

(def sortable-columns
  "Column keys of the results table (lipas.ui.search.subs/results-table-headers),
   each of which the user can sort by."
  [:score :name :name-localized.se :name-localized.en :marketing-name
   :type.name :type.main-category :type.sub-category :owner.name :admin.name
   :construction-year :renovation-years :location.city.name :location.address
   :location.postal-code :location.postal-office :www :email :phone-number
   :event-date :lipas-id])

(deftest change-sort-test
  (let [by-distance {:sort-fn :score :asc? false}
        by-type (search-query/change-sort by-distance {:sort-fn :type.name :asc? true})
        by-city (search-query/change-sort by-type {:sort-fn :location.city.name :asc? false})]
    (testing "a new column starts in ascending order, distance isn't kept"
      (is (= {:sort-fn :type.name :asc? true} by-type)))
    (testing "the previous column becomes the second one"
      (is (= {:sort-fn :location.city.name
              :asc? true
              :then {:sort-fn :type.name :asc? true}}
             by-city)))
    (testing "another click changes only the direction"
      (is (= (assoc by-city :asc? false)
             (search-query/change-sort by-city {:sort-fn :location.city.name :asc? false}))))
    (testing "the previous column keeps its direction, and only two are kept"
      (is (= {:sort-fn :name
              :asc? true
              :then {:sort-fn :location.city.name :asc? false}}
             (-> by-city
                 (assoc :asc? false)
                 (search-query/change-sort {:sort-fn :name :asc? true})))))
    (testing "clicking the second column swaps the two"
      (is (= {:sort-fn :type.name
              :asc? true
              :then {:sort-fn :location.city.name :asc? true}}
             (search-query/change-sort by-city {:sort-fn :type.name :asc? false}))))))

(def all-filters
  "Every filter the map search supports, all at once."
  {:statuses #{"active" "out-of-service-temporarily" "planned"}
   :type-codes #{1340 2230}
   :geometry-types #{"Point" "Polygon"}
   :city-codes #{91 837}
   :bounding-box? true
   :construction-year-min 1990
   :construction-year-max 2020
   :admins #{"city-sports"}
   :owners #{"city"}
   :edit-permission? true
   :properties-filters (into {}
                             (map (fn [[k m]] [k (tu/sample-prop-filter m)]))
                             prop-types/active)})

(def editor
  "A user whose roles all go through the edit-permission query wrapper (an
   admin skips it)."
  {:permissions {:roles [{:role :city-manager :city-code [91]}
                         {:role :type-manager :type-code [1340]}
                         {:role :site-manager :lipas-id [1]}
                         {:role :org-editor :org-id ["00000000-0000-0000-0000-000000000001"]}]}})

(defn- search-bodies
  "Request bodies for every combination of sort column, locale, search mode
   (decay? = map search, false = area analysis), result shape and zoom."
  []
  (for [sort-fn sortable-columns
        locale [:fi :se :en]
        decay? [true false]
        terse? [true false]
        zoom [5 14] ; both sides of full-geoms-threshold
        ;; Two different ones, so that every column is also the second one
        :let [i (.indexOf ^java.util.List sortable-columns sort-fn)
              then (nth (cycle (remove #{:score} sortable-columns)) i)]]
    {:case [sort-fn locale (if decay? :search :analysis) (if terse? :terse :full) zoom]
     :body (search-query/->es-search-body
             {:filters all-filters
              :string "jalkapallo-kenttä"
              :center {:lon 25.0 :lat 60.2}
              :distance 1000
              :sort {:sort-fn sort-fn
                     :asc? true
                     :then {:sort-fn then :asc? false}}
              :decay? decay?
              :locale locale
              :pagination {:page 0 :page-size 25}
              :zoom zoom
              :bbox {:top-left [24.0 61.0] :bottom-right [26.0 60.0]}
              :geom {:type "Point" :coordinates [25.0 60.2]}}
             editor
             terse?)}))

(deftest search-queries-reference-mapped-fields-test
  (let [mapped (tu/mapped-fields (:sports-site search/mappings))]
    (doseq [{:keys [case body]} (search-bodies)]
      (testing (pr-str case)
        (is (empty? (tu/unmapped-fields mapped body)))))))

(deftest geometry-types-filter-test
  (let [searched (fn [decay? filters]
                   (let [body (search-query/->es-search-body
                                {:filters filters :decay? decay? :locale :fi :zoom 5
                                 :center {:lon 25.0 :lat 60.2} :distance 1000
                                 :geom {:type "Point" :coordinates [25.0 60.2]}
                                 :pagination {:page 0 :page-size 25}}
                                editor)]
                     (->> (tree-seq coll? seq body)
                          (some #(when (map? %) (:type.type-code %))))))]
    (doseq [decay? [true false]]
      (testing (if decay? "map search" "area analysis")
        (is (nil? (searched decay? {})) "no filter")
        (is (= #{1340 4402} (set (searched decay? {:type-codes #{1340 4402}}))))
        (is (= [4402] (searched decay? {:type-codes #{1340 4402} :geometry-types #{"LineString"}})))
        (is (= #{"LineString" "Polygon"}
               (into #{} (map #(get-in types/all [% :geometry-type]))
                     (searched decay? {:geometry-types #{"LineString" "Polygon"}}))))
        (is (= [] (searched decay? {:type-codes #{1340} :geometry-types #{"LineString"}}))
            "types of another geometry find nothing, not everything")))))

(deftest search-queries-run-against-elasticsearch-test
  ;; Unmapped fields aside, ES also rejects some drift outright (e.g. a sort
  ;; on a text field) — run every body through the real endpoint, which
  ;; also applies lipas.backend.search-guard.
  (doseq [{:keys [case body]} (search-bodies)]
    (testing (pr-str case)
      (let [resp (test-app (-> (mock/request :post "/api/actions/search")
                               (mock/content-type "application/json")
                               (mock/body (->json body))))]
        (is (= 200 (:status resp)))))))

(defn- search! [body]
  (let [resp (test-app (-> (mock/request :post "/api/actions/search")
                           (mock/content-type "application/json")
                           (mock/body (->json body))))]
    (is (= 200 (:status resp)))
    (<-json (:body resp))))

(def base-params
  {:center {:lon 25.0 :lat 62.0}
   :distance 10000
   :sort {:sort-fn :score :asc? false}
   :decay? true
   :locale :fi
   :pagination {:page 0 :page-size 25}
   :zoom 8
   :bbox {:top-left [23.0 63.0] :bottom-right [27.0 61.0]}})

(defn- index-site! [lipas-id geometry & {:as kvs}]
  (core/index! (:lipas/search @test-system)
               (-> (merge (tu/make-point-site lipas-id) kvs)
                   (assoc-in [:location :geometries]
                             {:type "FeatureCollection"
                              :features [{:type "Feature" :geometry geometry}]}))
               :sync))

(deftest second-sort-column-test
  (doseq [[id name year] [[1 "Beeta" 1990] [2 "Alfa" 1990] [3 "Alfa" 1980] [4 "Beeta" 2000]]]
    (index-site! (+ 982000 id) {:type "Point" :coordinates [25.0 62.0]}
                 :name name :construction-year year))
  (let [ids (fn [sort]
              (->> (search-query/->es-search-body (assoc base-params :sort sort) nil)
                   search! :hits :hits
                   (mapv #(- (get-in % [:_source :lipas-id]) 982000))))]
    (is (= [2 3 4 1] (ids {:sort-fn :name :asc? true :then {:sort-fn :construction-year :asc? false}})))
    (is (= [3 2 1 4] (ids {:sort-fn :name :asc? true :then {:sort-fn :construction-year :asc? true}})))
    (is (= [3 2 1 4] (ids {:sort-fn :construction-year :asc? true :then {:sort-fn :name :asc? true}})))
    (testing "without a second column equal rows are in id order"
      (is (= [2 3 1 4] (ids {:sort-fn :name :asc? true}))))))

(deftest largest-sites-in-view-test
  (let [area (fn [lon lat d] {:type "Polygon"
                              :coordinates [[[lon lat] [(+ lon d) lat] [(+ lon d) (+ lat d)] [lon (+ lat d)] [lon lat]]]})
        route (fn [lon lat d] {:type "LineString" :coordinates [[lon lat] [(+ lon d) lat]]})
        largest (fn [params]
                  (let [in-view (-> (search-query/->es-search-body (merge base-params params) nil true)
                                    search! :aggregations :in-view)]
                    (update-vals (select-keys in-view [:areas :routes])
                                 (fn [kind]
                                   (mapv #(- (get-in % [:_source :lipas-id]) 983000)
                                         (-> kind :top :hits :hits))))))]
    (index-site! 983001 {:type "Point" :coordinates [25.0 62.0]})
    (index-site! 983002 (area 24.0 62.0 0.1))
    ;; Starts outside the view
    (index-site! 983003 (area 22.0 62.0 1.5))
    (index-site! 983004 (area 28.0 62.0 1.5))
    (index-site! 983005 (route 24.0 62.0 0.1))
    (index-site! 983006 (route 24.0 62.0 0.5) :status "planned")
    (testing "in order of size, no points, nothing out of view"
      (is (= {:areas [3 2] :routes [6 5]} (largest {}))))
    (testing "filters apply"
      (is (= {:areas [3 2] :routes [5]} (largest {:filters {:statuses #{"active"}}}))))
    (testing "whole country when zoomed far out"
      (is (= [3 4 2] (:areas (largest {:zoom 2})))))
    (testing "fewer when zoomed in, as they come with full geometries"
      (let [size #(get-in (search-query/->es-search-body (assoc base-params :zoom %) nil true)
                          [:aggs :in-view :aggs :routes :aggs :top :top_hits :size])]
        (is (= [25 25 5 5] (map size [3 8 9 14])))))
    (testing "no extra sites without a usable view, and the search still works"
      (doseq [bbox [nil
                    {:top-left nil :bottom-right nil}
                    {:top-left [23.0 61.0] :bottom-right [27.0 63.0]}
                    {:top-left [27.0 63.0] :bottom-right [23.0 61.0]}]]
        (is (= {} (largest {:bbox bbox})))
        (testing "unless the whole country is in view"
          (is (= [3 4 2] (:areas (largest {:bbox bbox :zoom 2})))))))
    (testing "an index without the sizes gives nothing, not an error"
      (let [{:keys [client]} (:lipas/search @test-system)
            idx "largest_sites_probe_test"
            body (search-query/->es-search-body base-params nil true)]
        (try
          (search/create-index! client idx
                                (update-in (:sports-site search/mappings) [:mappings :properties]
                                           #(apply dissoc % (keys search/added-sports-site-fields))))
          (is (= 200 (:status (search/search client idx body))))
          (finally
            (try (search/delete-index! client idx) (catch Exception _ nil))))))
    (testing "only for the map"
      (is (nil? (:aggs (search-query/->es-search-body base-params nil false)))))))
