(ns lipas.search-views-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.search-views :as sut]))

(def page-sizes [25 50 100 250 500 1000])

(def db
  {:search {:results-view :list
            :sort {:asc? false :sort-fn :score}
            :pagination {:page 0 :page-size 250 :page-sizes page-sizes}
            :results-fast :map-results}
   :map {:drawer-open? true
         :center-wgs84 {:lat 62 :lon 25}
         :zoom 5
         :mode {:name :default}}})

(defn choose [db view]
  (-> db sut/forget-return (assoc-in [:search :results-view] view) sut/switch))

(defn open-site [db id]
  (-> db
      (assoc-in [:map :mode :lipas-id] id)
      sut/switch
      ;; The map moves to the site and new results arrive
      (assoc-in [:map :center-wgs84] {:lat 60 :lon 24})
      (assoc-in [:search :results-fast] :sites-near)))

(defn close-site [db]
  (-> db (assoc-in [:map :mode :lipas-id] nil) sut/switch))

(def table
  (-> db
      (choose :table)
      (assoc-in [:search :pagination :page-size] 100)
      (assoc-in [:search :pagination :page] 2)
      (assoc-in [:search :sort] {:asc? true :sort-fn :name})
      (assoc-in [:search :results-fast] :table-results)
      (assoc-in [:search :table-scroll-top] 1234)))

(defn own [db]
  (-> db :search (select-keys [:sort :pagination])))

(deftest manual-switch-test
  (testing "the map starts from its first page, by distance"
    (let [m (choose table :list)]
      (is (= {:page 0 :page-size 250 :page-sizes page-sizes} (-> m :search :pagination)))
      (is (= :score (-> m :search :sort :sort-fn)))
      (testing "and the table comes back with its own paging and order"
        (is (= (own table) (own (choose m :table))))
        (testing "from the top, around the current center"
          (is (nil? (-> m (choose :table) :search :table-scroll-top)))
          (is (= {:lat 62 :lon 25}
                 (:center-wgs84 (sut/search-area (choose m :table)))))))))
  (testing "a page size picked for the list stays"
    (is (= 500 (-> db
                   (assoc-in [:search :pagination :page-size] 500)
                   (choose :table)
                   (choose :list)
                   :search :pagination :page-size))))
  (testing "choosing the view already chosen changes nothing"
    (is (= (own table) (own (choose table :table))))))

(deftest site-from-table-test
  (let [site (open-site table 1)
        back (close-site site)]
    (testing "the map shows what's near the site"
      (is (= :map (sut/shown site)))
      (is (= 0 (-> site :search :pagination :page)))
      (is (= :score (-> site :search :sort :sort-fn)))
      (is (= {:lat 60 :lon 24} (:center-wgs84 (sut/search-area site)))))
    (testing "closing it brings back the same rows in the same place"
      (is (= (own table) (own back)))
      (is (= :table-results (-> back :search :results-fast)))
      (is (= 1234 (-> back :search :table-scroll-top)))
      (is (= {:lat 62 :lon 25} (:center-wgs84 (sut/search-area back)))))
    (testing "also after another site, or a save that closes and opens it"
      (is (= (:search back) (:search (close-site (open-site site 2)))))
      (is (= (:search back) (:search (close-site (open-site back 1))))))
    (testing "but a changed search starts from the top"
      (let [changed (close-site (sut/to-first-page site))]
        (is (= 0 (-> changed :search :pagination :page)))
        (is (= 100 (-> changed :search :pagination :page-size)))
        (is (= :sites-near (-> changed :search :results-fast)))
        (is (nil? (-> changed :search :table-scroll-top)))
        (is (= {:lat 60 :lon 24} (:center-wgs84 (sut/search-area changed))))))))

(deftest side-panel-test
  (let [closed (sut/switch (assoc-in table [:map :drawer-open?] false))]
    (is (= :map (sut/shown closed)))
    (is (= (own table)
           (own (sut/switch (assoc-in closed [:map :drawer-open?] true)))))))

(deftest tabs-test
  (let [admin {:login {:permissions {:roles [{:role :admin}]}}}
        open-tab (fn [db tab] (sut/switch (assoc-in db [:search :tab] tab)))
        sites (assoc table :user admin)
        lois (open-tab sites :loi)]
    (testing "LOIs are beside the map, with plenty of sites on it, also when sites are in a table"
      (is (= :loi (sut/active-tab lois)))
      (is (not (sut/table-chosen? lois)))
      (is (= :map (sut/shown lois)))
      (is (= {:page 0 :page-size 250 :page-sizes page-sizes} (-> lois :search :pagination))))
    (testing "the table comes back with the sites, as it was"
      (is (= :table (sut/shown (open-tab lois :sports-site))))
      (is (= (own table) (own (open-tab lois :sports-site)))))
    (testing "users who may not see LOIs have only the sites"
      (let [db (open-tab table :loi)]
        (is (= :sports-site (sut/active-tab db)))
        (is (= :table (sut/shown db)))))))

(deftest fit-test
  (let [db (-> db
               (assoc :user {:login {:permissions {:roles [{:role :admin}]}}})
               (sut/ask-fit :sports-site)
               (sut/ask-fit :loi))
        open-tab (fn [db tab] (assoc-in db [:search :tab] tab))]
    (testing "to the results of the open tab, once"
      (is (sut/fit-now? db :sports-site))
      (is (not (sut/fit-now? db :loi)))
      (is (not (sut/fit-now? (sut/forget-fit db :sports-site) :sports-site))))
    (testing "to the other tab's when it's opened"
      (is (sut/fit-now? (-> db (sut/forget-fit :sports-site) (open-tab :loi)) :loi)))
    (testing "a search that lets the map stay"
      (let [db (sut/forget-other-tabs-fit db)]
        (is (sut/fit-now? db :sports-site)
            "doesn't cancel a fit whose results haven't arrived")
        (is (not (sut/fit-now? (open-tab db :loi) :loi))
            "leaves nothing waiting for the other tab")))
    (testing "nothing asked for"
      (is (not (sut/fit-now? (update db :search dissoc :pending-fit) :sports-site)))
      (is (= #{} (-> (update db :search dissoc :pending-fit)
                     sut/forget-other-tabs-fit :search :pending-fit))))))

(defspec last-page-has-results 200
  (prop/for-all [total gen/nat
                 size (gen/elements page-sizes)]
                (let [page (sut/last-page total size)]
                  (and (or (zero? total) (< (* page size) total))
                       (>= (* (inc page) size) total)))))
