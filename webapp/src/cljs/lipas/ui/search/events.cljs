(ns lipas.ui.search.events
  (:require [ajax.core :as ajax]
            [clojure.string :as str]
            [lipas.search-query :as search-query]
            [lipas.search-views :as search-views]
            [lipas.ui.search.db :as db]
            [lipas.ui.sports-sites.events :as sports-site-events]
            [lipas.ui.sports-sites.save :as save]
            [lipas.ui.utils :as utils]
            [re-frame.core :as rf]))

(def ^:private fit-to-current
  {:sports-site [:lipas.ui.map.events/fit-to-current-vectors]
   :loi [:lipas.ui.map.events/fit-to-current-lois]})

(defn- fit-to-results
  "Effects for a `db` with new results of `kind` (:sports-site or :loi), or
  with its tab just opened: fit the map to them if that's still to be done
  (lipas.search-views/fit-now?)."
  [db kind]
  (if (search-views/fit-now? db kind)
    {:db (search-views/forget-fit db kind)
     :fx [[:dispatch (fit-to-current kind)]]}
    {:db db}))

(rf/reg-event-fx ::search
  (fn [{:keys [db]} [_ params fit-view?]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/search")
      :params (search-query/->es-search-body params (-> db :user :login))
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::search-success fit-view?]
      :on-failure [::search-failure]}
     :db (assoc-in db [:search :in-progress?] true)}))

(rf/reg-event-fx ::search-success
  (fn [{:keys [db]} [_ fit-view? resp]]
    {:db (-> db
             (assoc-in [:search :results] resp)
             (assoc-in [:search :in-progress?] false))
     :dispatch-n [(when fit-view? [:lipas.ui.map.events/fit-to-current-vectors])]}))

(rf/reg-event-fx ::search-failure
  (fn [{:keys [db]} [_ error]]
    (let [tr (:translator db)]
      {:db (-> db
               (assoc-in [:errors :search (utils/timestamp)] error)
               (search-views/forget-fit :sports-site)
               (assoc-in [:search :in-progress?] false))
       :dispatch [:lipas.ui.events/set-active-notification
                  {:message (tr :notifications/get-failed)
                   :success? false}]})))

(rf/reg-event-fx ::search-fast
  (fn [{:keys [db]} [_ params fit-view? terse?]]
    (let [request-id (inc (get-in db [:search :request-id] 0))]
      {:http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/search")
        :params (search-query/->es-search-body params (-> db :user :login) terse?)
        :format (ajax/json-request-format)
        :response-format (ajax/raw-response-format)
        :on-success [::search-success-fast request-id]
        :on-failure [::search-failure-fast request-id]}
       :db (cond-> (-> db
                       (assoc-in [:search :request-id] request-id)
                       (assoc-in [:search :in-progress?] true))
             fit-view? (search-views/ask-fit :sports-site))})))

(rf/reg-event-fx ::search-failure-fast
  (fn [{:keys [db]} [_ request-id error]]
    ;; A newer search is still on its way or done
    (when (= request-id (get-in db [:search :request-id]))
      {:dispatch [::search-failure error]})))

(rf/reg-event-fx ::search-success-fast
  (fn [{:keys [db]} [_ request-id resp]]
    ;; TODO: Not sure if calling JSON.parse here is any faster than letting ajax lib call it?
    ;; or well, that probably ALSO does clj conversion which we don't want.
    ;; What about fetch and .json method?
    ;; Consider also using cljs-bean. - Juho
    ;;
    ;; A response that's no longer the latest may be for another view, page
    ;; or area than the one on screen.
    (when (= request-id (get-in db [:search :request-id]))
      (let [^js results (js/JSON.parse resp)
            total (or (some-> results .-hits .-total .-value) 0)
            {:keys [page page-size]} (get-in db [:search :pagination])
            last-page (search-views/last-page total page-size)]
        (if (> page last-page)
          ;; The search has fewer results than before
          {:db (assoc-in db [:search :pagination :page] last-page)
           :dispatch [::submit-search]}
          (-> db
              (assoc-in [:search :results-fast] results)
              (assoc-in [:search :in-progress?] false)
              (fit-to-results :sports-site)))))))

(rf/reg-event-db ::update-search-string
  (fn [db [_ s]]
    (assoc-in db [:search :string] s)))

(defn analysis-mode? [db]
  (and (= :default (-> db :map :mode :name))
       (= :analysis (-> db :map :mode :sub-mode))
       (-> db :analysis :center :lon)
       (-> db :analysis :center :lat)))

(defn- collect-search-data [db]
  (let [analysis? (analysis-mode? db)
        area (search-views/search-area db)]
    (-> db
        :search
        (select-keys [:string :filters :sort :pagination])
        (assoc :locale ((-> db :translator)))
        (assoc :decay? (not analysis?))
        (assoc :zoom (:zoom area))
        (assoc :bbox {:top-left (:top-left-wgs84 area)
                      :bottom-right (:bottom-right-wgs84 area)})
        (assoc :center (if analysis?
                         (-> db :analysis :center)
                         (:center-wgs84 area)))
        (assoc :geom (-> db :analysis :buffer-geom :features first :geometry))
        (assoc :distance (if analysis?
                           (-> db :analysis :distance-km (* 1000))
                           (/ (max (:width area) (:height area)) 2))))))

(rf/reg-event-fx ::submit-search
  (fn [{:keys [db]} [_ fit-view?]]
    (let [params (collect-search-data db)
          terse? (= :map (search-views/shown db))]
      {:dispatch [::search-fast params fit-view? terse?]})))

(rf/reg-event-fx ::search-with-keyword
  (fn [{:keys [db]} [_ fit-view?]]
    (let [kw (-> db :search :string)]
      {:dispatch [::filters-updated fit-view?]
       :tracker/search! [(or kw "")]})))

(rf/reg-event-fx ::filters-updated
  ;; The search string, map area, region and status are shared by both
  ;; tabs, so a change to any filter runs both searches.
  (fn [{:keys [db]} [_ fit-view?]]
    {:db (cond-> (-> db
                     search-views/to-first-page
                     (assoc-in [:search :lois :pagination :page] 0))
           (not fit-view?) search-views/forget-other-tabs-fit)
     :fx [[:dispatch [::submit-search fit-view?]]
          [:dispatch [::search-lois fit-view?]]]}))

;;; Muut kohteet (LOI) ;;;

(defn- ->loi-search-params
  "Body for /actions/search-lois from the shared search state and the LOI
  tab's own filters and paging."
  [db]
  (let [{:keys [string filters]} (:search db)
        {:keys [statuses city-codes loi-types bounding-box?]} filters
        {:keys [page page-size]} (-> db :search :lois :pagination)
        {:keys [lon lat]} (-> db :map :center-wgs84)
        distance (max (-> db :map :width) (-> db :map :height))
        bbox? (and bounding-box? (> (-> db :map :zoom) 3))]
    (cond-> {:loi-statuses (vec statuses)
             :loi-types (vec loi-types)
             :city-codes (vec city-codes)
             :page page
             :page-size page-size}
      (not (str/blank? string)) (assoc :search-string string)
      (and lon lat distance) (assoc :location {:lon lon :lat lat :distance distance})
      bbox? (assoc :bbox {:top-left (vec (-> db :map :top-left-wgs84))
                          :bottom-right (vec (-> db :map :bottom-right-wgs84))}))))

(rf/reg-event-fx ::search-lois
  (fn [{:keys [db]} [_ fit-view?]]
    (if (search-views/can-view-lois? db)
      ;; Typing fires a search per keystroke and replies can arrive out of
      ;; order: only the latest request's reply is kept.
      (let [request-id (inc (-> db :search :lois :request-id (or 0)))]
        {:db (cond-> (-> db
                         (assoc-in [:search :lois :request-id] request-id)
                         (assoc-in [:search :lois :in-progress?] true))
               fit-view? (search-views/ask-fit :loi))
         :http-xhrio
         {:method :post
          :uri (str (:backend-url db) "/actions/search-lois")
          :params (->loi-search-params db)
          :headers {:Authorization (str "Token " (-> db :user :login :token))}
          :format (ajax/json-request-format)
          :response-format (ajax/json-response-format {:keywords? true})
          :on-success [::search-lois-success request-id]
          :on-failure [::search-lois-failure request-id]}})
      {})))

(rf/reg-event-fx ::search-lois-success
  (fn [{:keys [db]} [_ request-id {:keys [results total]}]]
    (when (= request-id (-> db :search :lois :request-id))
      (-> db
          (update-in [:search :lois] assoc
                     :results results
                     :total total
                     :in-progress? false)
          (fit-to-results :loi)))))

(rf/reg-event-fx ::search-lois-failure
  (fn [{:keys [db]} [_ request-id _resp]]
    (when (= request-id (-> db :search :lois :request-id))
      (let [tr (:translator db)]
        {:db (-> db
                 (assoc-in [:search :lois :in-progress?] false)
                 (search-views/forget-fit :loi))
         :fx [[:dispatch [:lipas.ui.events/set-active-notification
                          {:message (tr :notifications/get-failed)
                           :success? false}]]]
         :tracker/event! ["error" "search-loi-failure"]}))))

(rf/reg-event-fx ::select-tab
  (fn [{:keys [db]} [_ tab]]
    (let [new-db (-> db (assoc-in [:search :tab] tab) search-views/switch)
          ;; To or from a table of Liikuntapaikat, see lipas.search-views
          switched? (not= (search-views/shown db) (search-views/shown new-db))
          results-coming? (case tab
                            :sports-site (or switched? (-> db :search :in-progress?))
                            :loi (-> db :search :lois :in-progress?))]
      ;; While the tab's search is still out, its results are the last
      ;; query's: the reply fits instead.
      (cond-> (if results-coming? {:db new-db} (fit-to-results new-db tab))
        switched? (update :fx conj [:dispatch [::submit-search]])))))

(rf/reg-event-fx ::set-loi-type-filter
  (fn [{:keys [db]} [_ loi-types]]
    {:db (assoc-in db [:search :filters :loi-types] (set loi-types))
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::change-loi-result-page
  (fn [{:keys [db]} [_ page]]
    {:db (assoc-in db [:search :lois :pagination :page] page)
     :dispatch [::search-lois]}))

(rf/reg-event-fx ::set-status-filter
  (fn [{:keys [db]} [_ statuses append?]]
    {:db (if append?
           (update-in db [:search :filters :statuses] into statuses)
           (assoc-in db [:search :filters :statuses] statuses))
     ;; The sites are in the same places as before: the map can stay.
     :dispatch [::filters-updated]}))

(rf/reg-event-fx ::remove-status-filter
  (fn [{:keys [db]} [_ status]]
    {:db (update-in db [:search :filters :statuses] (comp disj set) status)
     :dispatch [::filters-updated]}))

(rf/reg-event-fx ::set-type-filter
  (fn [{:keys [db]} [_ type-codes append?]]
    {:db (if append?
           (update-in db [:search :filters :type-codes] into type-codes)
           (assoc-in db [:search :filters :type-codes] type-codes))
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::toggle-geometry-type-filter
  (fn [{:keys [db]} [_ geometry-type on?]]
    {:db (update-in db [:search :filters :geometry-types]
                    #((if on? conj disj) (set %) geometry-type))
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-city-filter
  (fn [{:keys [db]} [_ city-codes append?]]
    {:db (if append?
           (update-in db [:search :filters :city-codes] into city-codes)
           (assoc-in db [:search :filters :city-codes] city-codes))
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-construction-year-min-filter
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:search :filters :construction-year-min] v)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-construction-year-max-filter
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:search :filters :construction-year-max] v)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-admins-filter
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:search :filters :admins] v)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-owners-filter
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:search :filters :owners] v)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-bounding-box-filter
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:search :filters :bounding-box?] v)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-logged-in-filters
  (fn [{:keys [db]} [_]]
    {:db (update-in db [:search :filters :statuses] conj "planned")
     :dispatch [::filters-updated]}))

(rf/reg-event-fx ::clear-filters
  (fn [{:keys [db]} _]
    (let [defaults (-> (if (:logged-in? db) db/default-db-logged-in db/default-db)
                       (select-keys [:filters :sort :string])
                       (assoc-in [:filters :bounding-box?] false))
          fit-view? false]
      {:db (update db :search merge defaults)
       :dispatch [::filters-updated fit-view?]})))

(rf/reg-event-fx ::replace-filters
                 ;; Replace the whole search spec (string + filters) starting
                 ;; from clean defaults and run a single search. Used by the
                 ;; AI assistant's action buttons.
  (fn [{:keys [db]} [_ {:keys [search-text city-codes type-codes edit-permission?]}]]
    (let [defaults (-> (if (:logged-in? db) db/default-db-logged-in db/default-db)
                       (select-keys [:filters :sort :string]))
          spec (cond-> defaults
                 search-text (assoc :string search-text)
                 (seq city-codes) (assoc-in [:filters :city-codes] (set city-codes))
                 (seq type-codes) (assoc-in [:filters :type-codes] (set type-codes))
                 edit-permission? (assoc-in [:filters :edit-permission?] true))]
      {:db (update db :search merge spec)
       :dispatch [::filters-updated :fit-view]})))

(rf/reg-event-fx ::create-report-from-current-search
  (fn [{:keys [db]} [_ fmt]]
    (let [params (-> db
                     collect-search-data
                     (search-query/->es-search-body (-> db :user :login))
                     (assoc-in [:_source :includes] ["*"])
                     (assoc-in [:_source :excludes] ["location.geometries"])
                    ;; :track_total_hits is not supported by scroll
                    ;; :from doesn't make sense when creating a report
                     (dissoc :track_total_hits :from)
                    ;; :size is set to a 'good guess' for optimal
                    ;; scrolling
                     (assoc :size 1000))
          fields (-> db :reports :selected-fields)]
      {:dispatch [:lipas.ui.reports.events/create-report params fields fmt]})))

(rf/reg-event-fx ::set-results-view
  (fn [{:keys [db]} [_ view]]
    (let [new-db (-> db
                     search-views/forget-return
                     (assoc-in [:search :results-view] view)
                     search-views/switch)]
      {:db new-db
       :fx [(when (not= (search-views/shown db) (search-views/shown new-db))
              [:dispatch [::submit-search]])]})))

(rf/reg-event-db ::remember-table-scroll
  (fn [db [_ scroll-top]]
    (assoc-in db [:search :table-scroll-top] scroll-top)))

(rf/reg-event-db ::select-results-table-columns
  (fn [db [_ v]]
    (assoc-in db [:search :selected-results-table-columns] v)))

(rf/reg-event-fx ::change-sort-order
  (fn [{:keys [db]} [_ sort]]
    {:db (update-in db [:search :sort] search-query/change-sort sort)
     :dispatch [::submit-search]}))

(rf/reg-event-fx ::toggle-sorting-by-distance
  (fn [{:keys [db]} _]
    {:db (assoc-in db [:search :sort]
                   (if (= :score (get-in db [:search :sort :sort-fn]))
                     {:sort-fn :name :asc? true}
                     {:sort-fn :score :asc? false}))
     :dispatch [::submit-search]}))

(rf/reg-event-fx ::change-result-page
  (fn [{:keys [db]} [_ page]]
    {:db (assoc-in db [:search :pagination :page] page)
     :dispatch [::submit-search]}))

(rf/reg-event-fx ::change-result-page-size
  (fn [{:keys [db]} [_ page-size fit-view?]]
    {:db (assoc-in db [:search :pagination :page-size] page-size)
     :dispatch-n
     [[::submit-search fit-view?]
      #_(when (> page-size 500)
          [::set-bounding-box-filter true])]}))

(rf/reg-event-fx ::set-filters-by-permissions
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:search :filters :edit-permission?] v)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::set-property-filter
  (fn [{:keys [db]} [_ prop-key filter-spec]]
    {:db (assoc-in db [:search :filters :properties-filters prop-key] filter-spec)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::remove-property-filter
  (fn [{:keys [db]} [_ prop-key]]
    {:db (update-in db [:search :filters :properties-filters] dissoc prop-key)
     :dispatch [::filters-updated :fit-view]}))

(rf/reg-event-fx ::clear-property-filters
  (fn [{:keys [db]} _]
    {:db (assoc-in db [:search :filters :properties-filters] {})
     :dispatch [::filters-updated :fit-view]}))

;; Quick edit in the search results table. The edits are saved on top of the
;; site as it is in the database when editing the row starts. Until that has
;; been fetched the row can't be saved: app-db may have an older copy of the
;; site, and saving on top of it would undo what others have saved since.
;; Nor can it be saved while an earlier save is running, since the fetch may
;; have been answered before that save was stored.
;; `fetch-id` tells the fetch apart from one started by an earlier edit of the
;; same row.
(rf/reg-event-fx ::start-quick-edit
  (fn [{:keys [db]} [_ lipas-id]]
    (let [fetch-id (inc (get-in db [:quick-edit lipas-id :fetch-id] 0))]
      {:db (assoc-in db [:quick-edit lipas-id] {:fetch-id fetch-id :fetched? false})
       :dispatch [:lipas.ui.sports-sites.events/get lipas-id
                  [[::quick-edit-fetched lipas-id fetch-id]]]})))

(rf/reg-event-db ::quick-edit-fetched
  (fn [db [_ lipas-id fetch-id]]
    (cond-> db
      (= fetch-id (get-in db [:quick-edit lipas-id :fetch-id]))
      (assoc-in [:quick-edit lipas-id :fetched?] true))))

(rf/reg-event-fx ::save-edits
  ;; `on-done` is called with whether the row was saved. Until then the table
  ;; keeps the row open, so a failed save loses nothing.
  (fn [{:keys [db]} [_ {:keys [lipas-id] :as row} original-row on-done]]
   ;; TODO maybe this would be better implemented in the backend?

    (if-let [s (when (and (get-in db [:quick-edit lipas-id :fetched?])
                          (not (get-in db [:sports-sites :save-in-progress?])))
                 (get-in db [:sports-sites lipas-id]))]

     ;; When all is fine we create new revision merged with edits from
     ;; the table and commit the new revision to the backend.
      (let [r (save/quick-edit->revision (get-in db [:sports-sites :types])
                                         s original-row row (utils/timestamp))
            on-success (fn [_]
                         (on-done true)
                         [[::submit-search]])
            on-failure (fn [error]
                         (on-done false)
                         (when (sports-site-events/site-changed? error)
                           ;; The next save puts the edited cells on top of
                           ;; the newest version. If fetching it fails, that
                           ;; save is refused too, and it is fetched again.
                           [[:lipas.ui.sports-sites.events/get lipas-id]
                            [:lipas.ui.sports-sites.events/site-changed lipas-id
                             ((:translator db) :confirm/site-changed-row)]]))]
        {:dispatch-n
         [[:lipas.ui.sports-sites.events/commit-rev r false on-success on-failure]]})

     ;; If fetching failed we can't create revision and thus save the
     ;; edits.
      (do
        (on-done false)
        {:dispatch
         [:lipas.ui.events/set-active-notification
          {:message ((:translator db) :notifications/save-failed)
           :success? false}]}))))

;; Save search (for later use) ;;

(rf/reg-event-db ::toggle-save-dialog
  (fn [db _]
    (update-in db [:search :save-dialog-open?] not)))

(rf/reg-event-fx ::save-current-search
  (fn [{:keys [db]} [_ name]]
    (let [m {:name name
             :string (-> db :search :string)
             :filters (-> db :search :filters)}
          user-data (-> db
                        :user
                        :login
                        :user-data
                        (update :saved-searches conj m))]
      {:dispatch-n
       [[:lipas.ui.user.events/update-user-data user-data]
        [::toggle-save-dialog]]
       :tracker/event! ["user" "save-my-search"]})))

(rf/reg-event-fx ::select-saved-search
  (fn [{:keys [db]} [_ {:keys [string filters]}]]
    {:db (-> db
             (assoc-in [:search :filters] filters)
             (assoc-in [:search :string] string))
     :dispatch [::filters-updated]
     :tracker/event! ["user" "open-saved-search"]}))
