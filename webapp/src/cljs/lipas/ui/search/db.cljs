(ns lipas.ui.search.db)

(def default-db
  {:save-dialog-open? false
   :string nil
   :filters
   {:statuses #{"active" "out-of-service-temporarily"}
    :type-codes #{}
    :geometry-types #{}
    :city-codes #{}
    :bounding-box? false
    :properties-filters {}
    ;; Muut kohteet (LOI) tab
    :loi-types #{}}
   ;; Which kind of results the drawer lists: :sports-site or :loi. Only
   ;; users who may see LOIs get to switch (lipas.ui.user.subs/can-view-lois?).
   :tab :sports-site
   :lois
   {:results nil
    :total nil
    :in-progress? false
    :pagination {:page 0 :page-size 250}}
   :sort
   {:asc? false
    :sort-fn :score}
   :results-view :list
   :selected-results-table-columns
   [:name :event-date :admin.name :owner.name :type.name :location.city.name]
   :pagination
   {:page 0
    :page-size 250
    :page-sizes [25 50 100 250 500 1000]}})

(def default-db-logged-in
  (update-in default-db [:filters :statuses] conj "planned"))
