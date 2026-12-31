(ns lipas.search-views
  "Search results are shown either as a table over the whole map, or on
  the map with a list beside it. Both show the same search, but each has
  paging and sorting of its own: a table is read a page at a time in the
  order the user picks, the map wants plenty of sites near its center.

  `[:search :pagination]`, `[:search :sort]` and `[:search :results-fast]`
  belong to the view on screen. `switch` puts them aside when the other
  view comes on screen, and brings them back later. The functions here take
  and return the app db.

  Users who may see LOIs have two tabs in the search: Liikuntapaikat, which
  is the above, and Muut kohteet, whose LOIs are always listed beside the
  map."
  (:require [lipas.roles :as roles]))

(def defaults
  {:table {:sort {:asc? false :sort-fn :score}
           :pagination {:page 0 :page-size 25}}
   :map {:sort {:asc? false :sort-fn :score}
         :pagination {:page 0 :page-size 250}}})

(def ^:private area-keys
  [:center-wgs84 :zoom :top-left-wgs84 :bottom-right-wgs84 :width :height])

(defn detail-open? [db]
  (boolean (or (get-in db [:map :mode :lipas-id])
               (get-in db [:loi :selected-loi]))))

(defn can-view-lois?
  "The LOI search answers only users with :loi/view (activities managers and
  admins today; everyone once it's in the :default role). LOIs carry no
  type-code, city-code or activity, so any context will do."
  [db]
  (roles/check-privilege (get-in db [:user :login])
                         {:city-code ::roles/any
                          :type-code ::roles/any
                          :activity ::roles/any}
                         :loi/view))

(defn active-tab
  "The open tab, `:sports-site` or `:loi`. Users without :loi/view have only
  Liikuntapaikat."
  [db]
  (if (and (= :loi (get-in db [:search :tab])) (can-view-lois? db))
    :loi
    :sports-site))

(defn table-chosen? [db]
  (and (= :table (get-in db [:search :results-view]))
       (= :sports-site (active-tab db))))

(defn on-screen
  "The view on screen by the current state, `:table` or `:map`. A site
  opened from the table, or closing the side panel, brings up the map."
  [db]
  (if (and (table-chosen? db)
           (get-in db [:map :drawer-open?])
           (not (detail-open? db)))
    :table
    :map))

(defn shown
  "The view whose paging, sorting and results are in use."
  [db]
  (get-in db [:search :shown-view] :map))

(defn search-area
  "The part of the map to search in and to measure distances from. For a
  table returned to from a site it's what it was before the site moved
  the map, so that the sites are the same and in the same order."
  [db]
  (or (get-in db [:search :area])
      (select-keys (:map db) area-keys)))

(defn- own-state [search]
  {:sort (:sort search)
   :pagination (select-keys (:pagination search) [:page :page-size])})

(defn- leave [db view]
  (let [search (:search db)]
    (assoc-in db [:search :saved-views view]
              (cond-> (own-state search)
                ;; To come back to the very same rows
                (and (= :table view) (detail-open? db))
                (assoc :return {:results-fast (:results-fast search)
                                :scroll-top (:table-scroll-top search)
                                :area (search-area db)})))))

(defn- enter [db view]
  (let [{:keys [sort pagination return]} (merge (defaults view)
                                                (get-in db [:search :saved-views view]))]
    (-> db
        (assoc-in [:search :shown-view] view)
        (assoc-in [:search :sort] sort)
        (update-in [:search :pagination] merge pagination
                   ;; The nearest sites, not the ones of page 2
                   (when (= :map view) {:page 0}))
        (assoc-in [:search :area] (:area return))
        (assoc-in [:search :table-scroll-top] (:scroll-top return))
        (cond->
          (:results-fast return)
          (assoc-in [:search :results-fast] (:results-fast return))))))

(defn switch
  "Call after changing anything `on-screen` depends on. When the result has
  another `shown` view than `db`, a new search is needed."
  [db]
  (let [from (shown db)
        to (on-screen db)]
    (if (= from to)
      db
      (-> db (leave from) (enter to)))))

(defn forget-return
  "The table won't be returned to as it was, only to its page and order."
  [db]
  (-> db
      (update-in [:search :saved-views :table] dissoc :return)
      (assoc-in [:search :area] nil)))

(defn to-first-page
  "For a changed search: both views start from the beginning."
  [db]
  (-> db
      forget-return
      (assoc-in [:search :pagination :page] 0)
      (assoc-in [:search :table-scroll-top] nil)
      (cond->
        (get-in db [:search :saved-views :table :pagination])
        (assoc-in [:search :saved-views :table :pagination :page] 0))))

(defn last-page
  "Index of the last page that has any of `total` results."
  [total page-size]
  (if (and (pos? total) (pos? page-size))
    (quot (dec total) page-size)
    0))

;;; Fitting the map to the results ;;;

;; A search the user starts (a search string, a filter) fits the map to what
;; it finds: to the open tab's results when they arrive, and to the other
;; tab's once that tab is opened, e.g. from the hint that it has the hits.
;; `[:search :pending-fit]` is the set of the kinds of results (`:sports-site`
;; and `:loi`, as the tabs) still to be fitted to. It's not in the request, as
;; its reply may never be shown: a newer search, such as one by the map
;; moving, may replace it before it's done.

(defn ask-fit [db kind]
  (update-in db [:search :pending-fit] (fnil conj #{}) kind))

(defn forget-fit [db kind]
  (update-in db [:search :pending-fit] (fnil disj #{}) kind))

(defn forget-other-tabs-fit
  "For a search that lets the map stay: an earlier fit isn't left waiting
  for the other tab to be opened. The open tab's is still waiting only when
  its results haven't arrived yet, and stays."
  [db]
  (update-in db [:search :pending-fit]
             #(into #{} (filter #{(active-tab db)}) %)))

(defn fit-now?
  "Whether to fit the map to the results of `kind`, which are up to date."
  [db kind]
  (and (= kind (active-tab db))
       (contains? (get-in db [:search :pending-fit] #{}) kind)))
