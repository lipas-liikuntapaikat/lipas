(ns lipas.results-views
  "Search results are shown either as a table over the whole map, or on
  the map with a list beside it. Both show the same search, but each has
  paging and sorting of its own: a table is read a page at a time in the
  order the user picks, the map wants plenty of sites near its center.

  `[:search :pagination]`, `[:search :sort]` and `[:search :results-fast]`
  belong to the view on screen. `switch` puts them aside when the other
  view comes on screen, and brings them back later. The functions here take
  and return the app db.")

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

(defn table-chosen? [db]
  (= :table (get-in db [:search :results-view])))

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
