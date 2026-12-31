(ns lipas.ui.map.events
  (:require ["@turf/simplify$default" :as turf-simplify]
            ["ol/proj" :as proj]
            [ajax.core :as ajax]
            [goog.string :as gstring]
            [goog.string.format]
            [lipas.data.ptv-review :as ptv-sync]
            [lipas.gpx :as gpx]
            [lipas.polygon-checks :as polygon-checks]
            [lipas.roles :as roles]
            [lipas.route-join :as route-join]
            [lipas.route-parts :as route-parts]
            [lipas.search-views :as search-views]
            [lipas.ui.map.db :as map-db]
            [lipas.ui.map.hooks :as hooks]
            [lipas.ui.map.utils :as map-utils]
            [lipas.ui.ptv.review-data :as ptv-review]
            [lipas.ui.ptv.review-fetch :as review-fetch]
            [lipas.ui.search.db :as search-db]
            [lipas.ui.sports-sites.events :as sports-site-events]
            [lipas.ui.sports-sites.save :as save]
            [lipas.ui.utils :refer [==>] :as utils]
            [lipas.view-link :as view-link]
            [re-frame.core :as rf]
            [reitit.frontend.easy :as rfe]))

(defn wgs84->epsg3067 [wgs84-coords]
  (let [proj (proj/get "EPSG:3067")
        [lon lat] (js->clj (proj/fromLonLat (clj->js wgs84-coords) proj))]
    {:lon lon :lat lat}))

(defn epsg3067->wgs84-fast [wgs84-coords]
  (let [proj (proj/get "EPSG:3067")]
    (proj/toLonLat wgs84-coords proj)))

(defn top-left [extent]
  (epsg3067->wgs84-fast #js [(aget extent 0) (aget extent 3)]))

(defn bottom-right [extent]
  (epsg3067->wgs84-fast #js [(aget extent 2) (aget extent 1)]))

(rf/reg-event-fx ::set-view-wgs84
  ;; [lon lat] in WGS84 → map center + zoom. Registered in the lazy :map
  ;; module; base-module callers (the AI assistant) dispatch this via
  ;; [:lipas.ui.lazy/load-then :map …] so the projection setup is loaded.
  (fn [_ [_ wgs84-coords zoom]]
    {:fx [[:dispatch [::focus-on (wgs84->epsg3067 wgs84-coords) zoom]]]}))

(rf/reg-event-db ::focus-on
  ;; Brings a point to the middle of the visible part of the map, i.e.
  ;; beside the side panel. ::set-center is for the middle of the whole map.
  (fn [db [_ {:keys [lon lat]} zoom]]
    (assoc-in db [:map :focus] {:lon lon
                                :lat lat
                                :zoom zoom
                                ;; the same point can be focused on again
                                :nonce (str (gensym))})))

(rf/reg-event-db ::forget-focus
  (fn [db _]
    (update db :map dissoc :focus)))

(defn- switch-results-view
  "Effects for a `new-db` in which the results may be on another view, the
  table or the map, than in `db`."
  [db new-db]
  (let [new-db (search-views/switch new-db)]
    {:db new-db
     :fx [(when (not= (search-views/shown db) (search-views/shown new-db))
            [:dispatch [:lipas.ui.search.events/submit-search]])]}))

(rf/reg-event-fx ::update-results-view
  ;; After something else than the events here has changed the state
  (fn [{:keys [db]} _]
    (switch-results-view db db)))

(defn- small-screen? [db]
  (contains? #{"xs" "sm"} (:screen-size db)))

(rf/reg-event-fx ::toggle-drawer
  (fn [{:keys [db]} _]
    (switch-results-view db (update-in db [:map :drawer-open?] not))))

;; Width and height are in meters when using EPSG:3067 projection
(rf/reg-event-fx ::set-view
  (fn [{:keys [db]} [_ center lonlat zoom extent width height]]
    (let [center {:lat (aget center 1) :lon (aget center 0)}
          center-wgs84 {:lat (aget lonlat 1) :lon (aget lonlat 0)}]
      {:db (-> db
               (assoc-in [:map :center] center)
               (assoc-in [:map :center-wgs84] center-wgs84)
               (assoc-in [:map :zoom] zoom)
               (assoc-in [:map :extent] extent)
               (assoc-in [:map :top-left-wgs84] (top-left extent))
               (assoc-in [:map :bottom-right-wgs84] (bottom-right extent))
               (assoc-in [:map :width] width)
               (assoc-in [:map :height] height)
               ;; Searching the map area, the view decides the hits: page 2
               ;; of the old area's hits may not exist in the new one.
               (cond-> (-> db :search :filters :bounding-box?)
                 (-> (assoc-in [:search :pagination :page] 0)
                     (assoc-in [:search :lois :pagination :page] 0))))
       ;; NOTE: This is also dispatched after new search results (from filter change)
       ;; are shown on the map and the map is focused on the items. This
       ;; causes an extra unncesssary search call.
       :dispatch-n
       [(when (and extent width) [:lipas.ui.search.events/submit-search])
        (when (and extent width) [:lipas.ui.search.events/search-lois])
        (when (and extent width (hooks/installed?))
                        ;; handler lives in the lazy :analysis module
          [:lipas.ui.analysis.heatmap.events/map-view-changed])]})))

;; Map displaying events ;;

(rf/reg-event-db ::fit-to-current-vectors
  (fn [db _]
    (-> db
        (assoc-in [:map :mode :fit-nonce] (str (gensym)))
        (assoc-in [:map :mode :fit-layer] :vectors))))

(rf/reg-event-db ::fit-to-current-lois
  (fn [db _]
    (-> db
        (assoc-in [:map :mode :fit-nonce] (str (gensym)))
        (assoc-in [:map :mode :fit-layer] :lois))))

(rf/reg-event-fx ::zoom-to-site
  (fn [{:keys [db]} [_ lipas-id width]]
    (let [latest (get-in db [:sports-sites lipas-id :latest])
          rev (get-in db [:sports-sites lipas-id :history latest])
          geom (-> rev :location :geometries :features first :geometry)
          wgs-coords (case (:type geom)
                       "Point" (-> geom :coordinates)
                       "LineString" (-> geom :coordinates first)
                       "Polygon" (-> geom :coordinates first first))
          center (wgs84->epsg3067 wgs-coords)
          zoom 14]
      {:db (-> db
               (assoc-in [:map :zoom] zoom)
               (assoc-in [:map :center] center))
       :dispatch-n [(case width ("xs" "sm") [::toggle-drawer] nil)]})))

(rf/reg-event-fx ::zoom-to-loi
  (fn [{:keys [db]} [_ loi width]]
    (let [geom (-> loi :geometries :features first :geometry)
          wgs-coords (case (:type geom)
                       "Point" (-> geom :coordinates)
                       "LineString" (-> geom :coordinates first)
                       "Polygon" (-> geom :coordinates first first))
          center (wgs84->epsg3067 wgs-coords)
          zoom 14]
      {:db (-> db
               (assoc-in [:map :zoom] zoom)
               (assoc-in [:map :center] center))
       :dispatch-n [(case width ("xs" "sm") [::toggle-drawer] nil)]})))

(rf/reg-event-fx ::zoom-to-users-position
  (fn [_ _]
    {:lipas.ui.effects/request-geolocation!
     (fn [position]
       (let [lon* (-> position .-coords .-longitude)
             lat* (-> position .-coords .-latitude)
             {:keys [lon lat]} (wgs84->epsg3067 [lon* lat*])]
         (when (and lon lat)
           (==> [::focus-on {:lon lon :lat lat} 12]))))}))

(rf/reg-event-db ::set-center
  (fn [db [_ lat lon]]
    (assoc-in db [:map :center] {:lat lat :lon lon})))

(rf/reg-event-db ::set-zoom
  (fn [db [_ zoom]]
    (assoc-in db [:map :zoom] zoom)))

(rf/reg-event-db ::select-basemap
  (fn [db [_ basemap]]
    (assoc-in db [:map :basemap :layer] basemap)))

(rf/reg-event-db ::set-basemap-opacity
  (fn [db [_ opacity]]
    (assoc-in db [:map :basemap :opacity] opacity)))

(rf/reg-event-db ::toggle-overlay
  (fn [db [_ k]]
    (let [op (if (-> db :map :selected-overlays (contains? k))
               disj
               conj)]
      (update-in db [:map :selected-overlays] op k))))

(rf/reg-event-db ::show-popup
  (fn [db [_ feature]]
    (assoc-in db [:map :popup] feature)))

;; Ruler ;;

(rf/reg-event-fx ::set-ruler
  (fn [{:keys [db]} [_ on?]]
    (let [popup-type (-> db :map :popup :type)]
      {:db (assoc-in db [:map :ruler-on?] on?)
       :fx [;; The one under the pointer: it wouldn't go away by itself.
            ;; The others belong to an editing tool.
            (when (and on? (not (#{:route-part-difficulty :itrs-segment} popup-type)))
              [:dispatch [::show-popup nil]])]})))

(defn- ruler-off
  "For the events that start a map tool: its clicks would go to the ruler."
  [db]
  (assoc-in db [:map :ruler-on?] false))

(rf/reg-event-db ::show-elevation-marker
  (fn [db [_ js-obj]]
    (assoc-in db [:map :mode :elevation] js-obj)))

(rf/reg-event-db ::hide-elevation-marker
  (fn [db _]
    (assoc-in db [:map :mode :elevation] nil)))

(rf/reg-event-fx ::show-sports-site*
                 ;; Reset the tab to "perustiedot" only when switching to a
                 ;; *different* sports-site. The save flow routes through
                 ;; `nil → X` to make the map refocus on updated entries
                 ;; (see ::save-edits below), which would otherwise clobber
                 ;; the user's current tab — confusing if e.g. they were on
                 ;; the PTV tab when a sync error needs surfacing.
  (fn [{:keys [db]} [_ lipas-id]]
    (let [closed-site (when-not lipas-id (-> db :map :mode :lipas-id))
          drawer-open? (or (some? lipas-id)
                           (not (small-screen? db))
                           ;; back to the list or table it was picked from
                           (boolean (and closed-site
                                         (-> db :map :opened-from-results?))))
          last-shown (-> db :map :last-shown-lipas-id)
          different? (and lipas-id (not= last-shown lipas-id))]
      (switch-results-view
        db
        (cond-> db
          true       (assoc-in [:map :mode :lipas-id] lipas-id)
          true       (assoc-in [:map :drawer-open?] drawer-open?)
          lipas-id   (assoc-in [:map :last-shown-lipas-id] lipas-id)
          different? (assoc-in [:map :selected-sports-site-tab] 0))))))

;; Links to a view of the map ;;

(defn- default-search [db]
  (if (:logged-in? db) search-db/default-db-logged-in search-db/default-db))

(defn- link-opts [db]
  (let [statuses (set (keys (get-in db [:sports-sites :statuses])))]
    {:default-statuses (get-in (default-search db) [:filters :statuses])
     ;; As the status filter offers them (lipas.ui.search.subs/statuses)
     :visible-statuses (cond-> statuses
                         (not (roles/check-privilege
                                (get-in db [:user :login])
                                {:city-code ::roles/any
                                 :type-code ::roles/any
                                 :activity ::roles/any
                                 :lipas-id ::roles/any
                                 :org-id ::roles/any}
                                :site/edit-any-status))
                         (disj "incorrect-data"))}))

(defn- beside-panel
  "How many meters the middle of the whole map is to the left of the middle
  of the part that the side panel leaves visible. That's the point in a
  link: a window of another size, such as a phone's, has another middle of
  the whole map. The panel counts also when the table covers the map, but
  not on small screens, where it's closed to begin with."
  [db zoom]
  (if (small-screen? db)
    0
    (* (/ map-db/side-panel-width 2) (/ 8192 (Math/pow 2 zoom)))))

(rf/reg-event-fx ::copy-view-link
  (fn [{:keys [db]} _]
    (let [{:keys [string filters results-view]} (:search db)
          ;; A table returned to from a site is of the area before the site
          {:keys [center-wgs84 zoom]} (search-views/search-area db)
          {:keys [lon lat]} (wgs84->epsg3067 [(:lon center-wgs84) (:lat center-wgs84)])
          lonlat (epsg3067->wgs84-fast #js [(+ lon (beside-panel db zoom)) lat])
          view {:center {:lon (aget lonlat 0) :lat (aget lonlat 1)}
                :zoom zoom
                :string string
                :filters filters
                :results-view results-view
                :basemap (get-in db [:map :basemap :layer])}
          url (str (.. js/window -location -origin)
                   (rfe/href :lipas.ui.routes.map/map)
                   "?"
                   (view-link/->query (view-link/->params view (link-opts db))))]
      {:lipas.ui.effects/write-clipboard!
       {:text url
        :on-success [::view-link-copied]
        :on-failure [::show-view-link url]}
       :tracker/event! ["map" "copy-view-link"]})))

(rf/reg-event-fx ::view-link-copied
  (fn [{:keys [db]} _]
    (let [tr (:translator db)]
      {:dispatch [:lipas.ui.events/set-active-notification
                  {:message (if (get-in db [:search :filters :edit-permission?])
                              (tr :search/link-copied-without-permissions)
                              (tr :search/link-copied))
                   :success? true}]})))

(rf/reg-event-db ::show-view-link
  ;; For copying by hand. Nil closes the dialog.
  (fn [db [_ url]]
    (assoc-in db [:map :view-link] url)))

(rf/reg-cofx ::history-entry
  ;; The browser's name for the page of its history that's shown. The same
  ;; one again after Back, another one for a link followed again. Nil in
  ;; browsers without the Navigation API.
  (fn [cofx _]
    (let [^js navigation (.-navigation js/window)
          ^js entry (some-> navigation .-currentEntry)]
      (assoc cofx ::history-entry (some-> entry .-key)))))

(defn- show-place [db {:keys [lon lat]} zoom]
  (update db :map merge {:center (-> (wgs84->epsg3067 [lon lat])
                                     (update :lon - (beside-panel db zoom)))
                         :zoom zoom}))

(rf/reg-event-fx ::open-view-link
  ;; `params` are the query parameters of the map's address. They stay in
  ;; the address bar, for a reload or a bookmark, until the user goes on to
  ;; another page. Coming back with Back mustn't undo what the user has done
  ;; since, so each link is opened once.
  [(rf/inject-cofx ::history-entry)]
  (fn [{:keys [db] ::keys [history-entry]} [_ params]]
    (let [view (view-link/<-params params (link-opts db))
          link (or history-entry view)]
      (when (and view (not (contains? (get-in db [:map :opened-links]) link)))
        (let [{:keys [center zoom string filters results-view basemap]} view
              search (-> (default-search db)
                         (merge (select-keys (:search db) [:request-id :results-fast :lois
                                                           :selected-results-table-columns]))
                         (assoc-in [:lois :pagination :page] 0)
                         (assoc :string string)
                         (update :filters merge filters)
                         (cond->
                           results-view (assoc :results-view results-view)
                           ;; Without a place, to where the results are
                           (and (not center) (or string filters)) (assoc :pending-fit #{:sports-site :loi})))]
          {:db (-> db
                   (assoc :search search)
                   (update :map merge (select-keys map-db/default-db [:basemap :selected-overlays]))
                   (update-in [:map :opened-links] (fnil conj #{}) link)
                   (cond->
                     center (show-place center zoom)
                     basemap (assoc-in [:map :basemap :layer] basemap)
                     ;; Closed on phones to begin with
                     (= :table results-view) (assoc-in [:map :drawer-open?] true))
                   search-views/switch)
           ;; A map not shown yet searches when it knows its area
           :fx (when (get-in db [:map :extent])
                 [[:dispatch [:lipas.ui.search.events/submit-search]]
                  [:dispatch [:lipas.ui.search.events/search-lois]]])})))))

;; Geom editing events ;;

(defn- get-latest-rev [db lipas-id]
  (or (get-in db [:sports-sites lipas-id :editing])
      (let [latest (get-in db [:sports-sites lipas-id :latest])]
        (get-in db [:sports-sites lipas-id :history latest]))))

(rf/reg-event-fx ::start-editing
  (fn [{:keys [db]} [_ lipas-id sub-mode geom-type]]
    (let [site (get-latest-rev db lipas-id)
          geoms (-> site
                    (utils/->feature)
                    (map-utils/strip-z))
          tool-change? (= :editing (-> db :map :mode :name))]
      {:db (-> db
               (cond-> tool-change? ruler-off)
               (update-in [:map :mode] merge {:name :editing
                                              :lipas-id lipas-id
                                              :geoms geoms
                                              :sub-mode sub-mode
                                              :geom-type geom-type
                                              :join nil}))
       :dispatch-n [[::show-problems (map-utils/find-problems geoms)]
                    [::show-popup nil]]})))

(rf/reg-event-fx ::continue-editing
  (fn [{:keys [db]} [_ view-only?]]
    (let [geoms (-> db :map :mode :geoms)
          sub-mode (if view-only? :view-only :editing)]
      {:db (update-in db [:map :mode] merge {:name :editing :sub-mode sub-mode})
       :dispatch-n
       [[::show-problems (map-utils/find-problems geoms)]]})))

(rf/reg-event-fx ::stop-editing
  (fn [{:keys [db]} [_]]
    {:db (update-in db [:map :mode] merge {:name :default :join nil})
     :fx [[:dispatch [::clear-undo-redo]]]}))

(rf/reg-event-db ::start-adding-geom
  (fn [db [_ geom-type]]
    (-> db
        ruler-off
        (update-in [:map :mode] merge {:name :adding
                                       :temp {}
                                       :geom-type geom-type
                                       :sub-mode :drawing}))))

(rf/reg-event-db ::start-deleting-geom
  (fn [db [_ geom-type]]
    (-> db
        ruler-off
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :deleting}))))

(rf/reg-event-db ::stop-deleting-geom
  (fn [db [_ geom-type]]
    (-> db
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :editing}))))

(rf/reg-event-db ::start-drawing-hole
  (fn [db [_ geom-type]]
    (-> db
        ruler-off
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :drawing-hole}))))

(rf/reg-event-db ::stop-drawing-hole
  (fn [db [_ geom-type]]
    (-> db
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :editing}))))

(rf/reg-event-db ::start-splitting-geom
  (fn [db [_ geom-type]]
    (-> db
        ruler-off
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :splitting}))))

(rf/reg-event-db ::stop-splitting-geom
  (fn [db [_ geom-type]]
    (-> db
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :editing}))))

(rf/reg-event-db ::start-joining-geom
  (fn [db [_ geom-type]]
    (-> db
        ruler-off
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :joining
                                       :join nil}))))

(rf/reg-event-db ::stop-joining-geom
  (fn [db [_ geom-type]]
    (-> db
        (update-in [:map :mode] merge {:name :adding
                                       :geom-type geom-type
                                       :sub-mode :editing}))))

(defn- step-in-history
  "Moves the current geometries to the stack `to` and has the map draw the
  last ones of the stack `from`, which ends in `::undo-done`. A second click
  before that does nothing: the current geometries aren't known yet."
  [db edit-id from to]
  (let [{:keys [geoms sub-mode]} (-> db :map :mode)
        stack (get-in db [:map :temp edit-id from])]
    (if (or (= :undo sub-mode) (empty? stack))
      db
      (-> db
          (update-in [:map :mode] merge {:sub-mode :undo
                                         ;; to return to afterwards
                                         :prev-sub-mode sub-mode
                                         :undo-geoms (peek stack)})
          (update-in [:map :temp edit-id from] pop)
          (update-in [:map :temp edit-id to] conj geoms)))))

(rf/reg-event-db ::undo
  (fn [db [_ lipas-id]]
    (step-in-history db lipas-id :undo-stack :redo-stack)))

(rf/reg-event-db ::redo
  (fn [db [_ lipas-id]]
    (step-in-history db lipas-id :redo-stack :undo-stack)))

(defn- activities-path
  "Where the activities of the site being edited are. `edit-id` is its
  lipas-id, or \"new\" for one being added."
  [edit-id]
  (if (= "new" edit-id)
    [:new-sports-site :data :activities]
    [:sports-sites edit-id :editing :activities]))

(defn- set-history
  "Sets the undo history of the site being edited, and its activities (if it
  has any) when the parts of its route changed. Then what was last selected
  on the map for one of their routes is forgotten: the next route to be added
  would start from it."
  [db edit-id [history activities]]
  (let [history-path [:map :temp edit-id]
        path (activities-path edit-id)]
    (cond-> (assoc-in db history-path history)
      (not= (:changes history) (:changes (get-in db history-path)))
      (assoc-in [:map :mode :selected-features] #{})

      (get-in db path)
      (assoc-in path activities))))

(defn- change-geoms
  "Every change to the geometries of the site being edited goes through
  this. `became` tells which parts became which (see `lipas.route-parts`)."
  [db edit-id geoms became]
  (-> db
      (set-history edit-id (route-parts/change (get-in db [:map :temp edit-id])
                                               (get-in db (activities-path edit-id))
                                               (-> db :map :mode :geoms)
                                               geoms
                                               became))
      (assoc-in [:map :mode :geoms] geoms)))

(defn- sync-references [db edit-id]
  (set-history db edit-id (route-parts/sync-references (get-in db [:map :temp edit-id])
                                                       (get-in db (activities-path edit-id)))))

;; Callback from OpenLayers
(rf/reg-event-fx ::undo-done
  (fn [{:keys [db]} [_ lipas-id geoms]]
    (let [path [:sports-sites lipas-id :editing :location :geometries]]
      {:db (cond-> (sync-references db lipas-id)
             true (update-in [:map :mode] merge {:geoms geoms
                                                 :join nil
                                                             ;; Restore the previous sub-mode
                                                 :sub-mode (or (-> db :map :mode :prev-sub-mode) :editing)
                                                 :prev-sub-mode nil})
             lipas-id (assoc-in path geoms))
       :dispatch-n [[::show-problems (map-utils/find-problems geoms)]]})))

(rf/reg-event-db ::clear-undo-redo
  (fn [db _]
    (assoc-in db [:map :temp] {})))

(def ensure-fids utils/ensure-fids)

(rf/reg-event-fx ::update-geometries
  (fn [{:keys [db]} [_ lipas-id geoms became]]
    (let [geoms (ensure-fids (polygon-checks/clean geoms))]
      {:db (-> db
               (change-geoms lipas-id geoms became)
               (assoc-in [:sports-sites lipas-id :editing :location :geometries] geoms))
       :dispatch-n
       [[::show-problems (map-utils/find-problems geoms)]]})))

(rf/reg-event-fx ::new-geom-drawn
  (fn [{:keys [db]} [_ geoms]]
    (let [geoms (ensure-fids (polygon-checks/clean geoms))]
      {:db (-> db
               (change-geoms "new" geoms nil)
               (update-in [:map :mode] merge {:name :adding
                                              :sub-mode :editing}))

       :dispatch-n [[::show-problems (map-utils/find-problems geoms)]]})))

(rf/reg-event-fx ::update-new-geom
  (fn [{:keys [db]} [_ geoms became]]
    (let [geoms (ensure-fids (polygon-checks/clean geoms))]
      {:db (change-geoms db "new" geoms became)
       :dispatch-n [[::show-problems (map-utils/find-problems geoms)]]})))

(def polygon-problem-msg
  "Translation key of each `lipas.polygon-checks/problem`."
  {:too-few-points :map/polygon-too-few-points
   :no-area :map/polygon-no-area})

(rf/reg-event-fx ::polygon-not-added
  ;; A polygon just drawn was broken (see lipas.polygon-checks), so
  ;; editing/start-drawing! threw it away; say why.
  (fn [{:keys [db]} [_ problem]]
    (let [tr (:translator db)]
      {:dispatch [:lipas.ui.events/set-active-notification
                  {:message (tr :map/polygon-not-added (tr (polygon-problem-msg problem)))
                   :success? false}]})))

(rf/reg-event-fx ::confirm-remove-segment
  (fn [{:keys [db]} [_ callback]]
    (let [tr (-> db :translator)
          geom-type (-> db :map :mode :geom-type)]
      {:dispatch
       [:lipas.ui.events/confirm (tr :map/confirm-remove geom-type) callback]})))

(rf/reg-event-fx ::confirm-remove-hole
  (fn [{:keys [db]} [_ callback]]
    (let [tr (:translator db)]
      {:dispatch
       [:lipas.ui.events/confirm (tr :map/confirm-remove-hole) callback]})))

(rf/reg-event-fx ::discard-drawing
  (fn [{:keys [db]} _]
    {:db (assoc-in db [:map :mode] {:name :default})
     :dispatch [:lipas.ui.search.events/submit-search]}))

(rf/reg-event-fx ::finish-adding-geom
  (fn [{:keys [db]} [_ geoms type-code]]
    (let [geoms (ensure-fids geoms)]
      {:db (assoc-in db [:map :mode :sub-mode] :finished)
       :dispatch-n [[:lipas.ui.sports-sites.events/init-new-site type-code geoms]]})))

;; Joining route parts ;;

(rf/reg-event-db ::select-join-part
  ;; A click on a part: the first and then the second one to join, or one
  ;; of those again to leave it out.
  (fn [db [_ fid]]
    (let [locale ((:translator db))]
      (update-in db [:map :mode :join]
                 (fn [{first-id :first second-id :second}]
                   (merge {:locale locale}
                          (condp = fid
                            first-id {:first second-id}
                            second-id {:first first-id}
                            (if first-id
                              {:first first-id :second fid}
                              {:first fid}))))))))

(rf/reg-event-db ::choose-join-details
  ;; Which `part`, :first or :second, the joined part gets these details from
  (fn [db [_ detail-keys part]]
    (update-in db [:map :mode :join :choices] merge (zipmap detail-keys (repeat part)))))

(rf/reg-event-db ::cancel-join
  (fn [db _]
    (assoc-in db [:map :mode :join] nil)))

(rf/reg-event-fx ::close-join-tool
  (fn [{:keys [db]} _]
    (let [{:keys [name lipas-id geom-type]} (-> db :map :mode)]
      {:dispatch (if (= :adding name)
                   [::stop-joining-geom geom-type]
                   [::start-editing lipas-id :editing geom-type])})))

(rf/reg-event-fx ::join-parts
  (fn [{:keys [db]} _]
    (let [{:keys [name lipas-id geoms join]} (-> db :map :mode)
          {first-id :first second-id :second choices :choices} join
          joined (route-join/join geoms first-id second-id choices)
          became (route-join/became first-id second-id)]
      {:db (assoc-in db [:map :mode :join] nil)
       :dispatch (if (= :adding name)
                   [::update-new-geom joined became]
                   [::update-geometries lipas-id joined became])})))

(rf/reg-event-db ::open-more-tools-menu
  (fn [db [_ el]]
    (assoc-in db [:map :more-tools-menu :anchor] el)))

(rf/reg-event-db ::close-more-tools-menu
  (fn [db _]
    (assoc-in db [:map :more-tools-menu :anchor] nil)))

;;; Map events ;;;

(rf/reg-event-fx ::map-clicked
  (fn [{:keys [db]} [_ ^js event]]
    (when-not (-> db :map :ruler-on?)
      (let [fids (atom #{})
            lmap (.-map event)
            opts #js {:layerFilter (fn [layer] (= "edits" (.get layer "name")))
                      :hitTolerance 5}
            selecting? (= :selecting (-> db :map :mode :sub-mode))
            pixel (.-pixel event)]
        #_(js/console.log event)
        (when (and pixel selecting?)
          (.forEachFeatureAtPixel lmap pixel
                                  (fn [^js f]
                                    (swap! fids conj (.getId f)))
                                  opts))
        {:fx (into [[:dispatch [::hide-address]]]
                   (if (seq @fids)
                     (for [fid @fids]
                       [:dispatch [::toggle-selected-feature-id fid]])
                     [(when-not selecting?
                        [:dispatch [::clear-highlight]])]))}))))

(rf/reg-event-fx ::sports-site-selected
  (fn [{:keys [db]} [_ _ lipas-id]]
    (let [mode (-> db :map :mode :name)]
      {:fx
       [(when (= mode :analysis)
          [:dispatch [:lipas.ui.analysis.reachability.events/show-analysis lipas-id]])
        (when (not= mode :analysis)
          [:dispatch [::show-sports-site lipas-id {:from-results? false}]])]})))

(rf/reg-event-fx ::loi-selected
  (fn [_ [_ _event loi-id]]
    {:fx
     [[:dispatch [::show-loi loi-id]]]}))

(rf/reg-event-fx ::unselected
  (fn [{:keys [db]} [_ event]]
    (cond
      (= :analysis (-> db :map :mode :name))
      {}

      ;; Closing a site or LOI would cover the map with the table, which a
      ;; click on the map isn't meant to do. They're closed with the button.
      (and (search-views/table-chosen? db) (search-views/detail-open? db))
      {::keep-selected event}

      :else
      {:fx
;; After a click on the map, the map is what the user wants to see
       [[:dispatch [::show-sports-site nil {:from-results? false}]]
        [:dispatch [::show-loi nil]]]})))

(rf/reg-fx ::keep-selected
  ;; OpenLayers has already taken the selection off
  (fn [^js event]
    (.extend (.getFeatures (.-target event)) (.-deselected event))))

;;; Higher order events ;;;

(rf/reg-event-fx ::show-loi
  (fn [_ [_ loi-id]]
    {:fx
     [[:dispatch [:lipas.ui.loi.events/select-loi loi-id]]
      [:dispatch [::update-results-view]]
      (if loi-id
        [:dispatch [:lipas.ui.events/navigate :lipas.ui.routes.map/loi-view {:loi-id loi-id}]]
        [:dispatch [:lipas.ui.events/navigate :lipas.ui.routes.map/map]])]}))

(rf/reg-event-fx ::show-loi*
  (fn [{:keys [db]} [_ loi-id]]
    (let [loi (get-in db [:lois loi-id])
          width (:screen-size db)
          drawer-open? (or (some? loi-id) (not (small-screen? db)))]
      {:db (assoc-in db [:map :drawer-open?] drawer-open?)
       :fx [[:dispatch [:lipas.ui.loi.events/select-loi loi-id]]
            [:dispatch [::update-results-view]]
            (when loi [:dispatch [::zoom-to-loi loi width]])]})))

(rf/reg-event-fx ::show-sports-site
  ;; `from-results?` tells if the site was picked from the list or table of
  ;; results. When left out, it stays as it was for a site opened again,
  ;; e.g. after saving.
  (fn [{:keys [db]} [_ lipas-id {:keys [from-results?]}]]
    {:db (cond-> db
           (or (some? from-results?)
               (and lipas-id (not= lipas-id (-> db :map :last-shown-lipas-id))))
           (assoc-in [:map :opened-from-results?] (boolean from-results?)))
     :dispatch-n
     (if lipas-id
       (let [params {:lipas-id lipas-id}]
         [[:lipas.ui.events/navigate :lipas.ui.routes.map/details-view params]
          [:lipas.ui.accessibility.events/get-statements lipas-id]])
       [[:lipas.ui.events/navigate :lipas.ui.routes.map/map]])}))

(defn- drop-fetched-review
  "`db` without the site's fetched PTV review (::fetch-ptv-site-review),
   and with any fetch of it still on its way stale."
  [db lipas-id]
  (-> db
      (update-in [:ptv :review :site] dissoc lipas-id)
      (review-fetch/forget lipas-id)))

(rf/reg-event-fx ::edit-site
  (fn [{:keys [db]} [_ lipas-id geom-type can-publish? edit-activities? edit-floorball?]]
    (let [sub-mode (if (not can-publish?) :view-only :editing)]
      {;; the edit's save reviews what the edit's own fetch brings, never
       ;; what an earlier one brought (the view's, a previous edit's)
       :db (drop-fetched-review db lipas-id)
       :dispatch-n
       [[:lipas.ui.sports-sites.events/edit-site lipas-id]
       ;;[::zoom-to-site lipas-id]
        [::clear-undo-redo]
        ;; a save syncs a site with PTV sync on: review PTV's changes
        ;; first. Save waits for it (::fetch-ptv-site-review).
        [::fetch-ptv-site-review lipas-id]
        [::start-editing lipas-id sub-mode geom-type]
       ;; Also jump to activities/floorball tab if user doesn't have permission to
       ;; edit the basic site data.
       ;; Currently there is no type-code WITH activities AND floorball
       ;; Add
        (when (and (not can-publish?)
                   (not edit-floorball?)
                   edit-activities?
                   (not= 5 (:selected-sports-site-tab (:map db))))
          [::select-sports-site-tab 5])

        (when (and (not can-publish?)
                   (not edit-activities?)
                   edit-floorball?
                   (not= 3 (:selected-sports-site-tab (:map db))))
          [::select-sports-site-tab 3])]})))

(defn- on-success-default [{:keys [lipas-id synced? gone]} & [result]]
  (cond-> [[::stop-editing]
           [::clear-ptv-site-review lipas-id]
           [:lipas.ui.search.events/submit-search]
           [:lipas.ui.map.events/show-sports-site lipas-id]]
    ;; only after a save that synced: an editor's save (D2) carries the
    ;; error of an earlier sync, which isn't theirs to hear about
    (and synced? (some-> result :ptv :error))
    ;; The handler lives in the lazy :ptv module; load it on this (rare)
    ;; error path so the warning toast is never silently dropped.
    (conj [:lipas.ui.lazy/load-then :ptv
           [:lipas.ui.ptv.events/notify-if-sync-failed result]])

    ;; services PTV no longer has, which the review named (`gone`): the
    ;; sync dropped their connections, said in place of the success
    (and synced? (seq gone))
    (conj [:lipas.ui.lazy/load-then :ptv
           [:lipas.ui.ptv.events/notify-dropped-services gone result]])))

(defn- on-failure-default [{:keys [lipas-id]}]
  [[:lipas.ui.map.events/show-sports-site lipas-id]])

(rf/reg-event-fx ::save-edits
  ;; A PTV manager's save of a site with PTV sync on syncs it over PTV:
  ;; while a change made in PTV has no choice in the PTV tab's review, ask
  ;; first. `overwrite-ptv?` is the user's answer: those keep Lipas's
  ;; value. Anyone else's save stays in Lipas (D2): no review, no question.
  ;; Nor while PTV holds an unpublished draft of the location: PTV refuses
  ;; the write, so nothing is overwritten, and the save says why.
  (fn [{:keys [db]} [_ lipas-id overwrite-ptv?]]
    (let [tr (:translator db)
          editing (get-in db [:sports-sites lipas-id :editing])
          ;; the form closes at once, but a save that writes to PTV takes
          ;; PTV's time: say so until the save's own notification replaces
          ;; this (sports-sites.events/save-success, save-failure)
          syncs? (ptv-review/save-syncs? (ptv-review/app-user db) editing)
          on-failure (fn [error]
                       (cond-> (on-failure-default {:lipas-id lipas-id})
                         (sports-site-events/site-changed? error)
                         (conj [:lipas.ui.sports-sites.events/site-changed lipas-id
                                (tr :confirm/site-changed-form)])))
          fetched (get-in db (ptv-review/site-path lipas-id))
          review (when syncs?
                   (ptv-review/site-form-review fetched
                                                (get-in db [:sports-sites lipas-id :history
                                                            (get-in db [:sports-sites lipas-id :latest])])
                                                editing))
          choices (get-in db (ptv-review/choices-path lipas-id))
          open (ptv-sync/open-review-rows (:rows review) choices)
          draft? (= "Modified" (-> fetched :channel :publishingStatus))
          ;; what the review was made against: the backend refuses the sync
          ;; over a change made in PTV since, and saves Lipas only
          reviewed (when syncs? (ptv-review/reviewed (:channel fetched)))
          ;; the services PTV no longer has, whose connections the sync
          ;; drops: the save's notification says so
          on-success (partial on-success-default {:lipas-id lipas-id :synced? syncs?
                                                  :gone (:gone-services review)})]
      (if (and (seq open) (not overwrite-ptv?) (not draft?))
        {:dispatch [:lipas.ui.events/confirm-with
                    (ptv-review/overwrite-confirmation
                      tr
                      {:open open
                       :languages (ptv-review/language-removals (:rows review))
                       :action :save
                       :on-overwrite #(==> [::save-edits lipas-id true])
                       :on-review #(==> [::open-ptv-review lipas-id])})]}
        ;; the edit holds the decisions
        {:db (cond-> db
               reviewed (assoc-in [:sports-sites lipas-id :editing :reviewed] reviewed)
               ;; set before the save's own request (commit-rev) as the
               ;; site is unselected first: routing away from an edit
               ;; being saved is no leaving of unsaved edits (lipas.ui.unsaved)
               true (assoc-in [:sports-sites :save-in-progress?] true))
         :dispatch-n
         ;; We "unselect" sports-site while saving to make the
         ;; map "forget" and focus on updated entries once they're saved.
         ;; Some more elegant solution could be possibly implemented in
         ;; the future.
         [[:lipas.ui.map.events/show-sports-site nil]
          (when syncs?
            [:lipas.ui.events/set-active-notification
             {:message (tr :ptv/saving-and-syncing)
              :severity :info
              :sticky? true
              :progress? true}])
          [:lipas.ui.sports-sites.events/save-edits lipas-id on-success on-failure]]}))))

(rf/reg-event-fx ::fetch-ptv-site-review
  ;; What the site form reviews a site against PTV with
  ;; (lipas.ui.ptv.review-data/site-form-review). Only a site synced to a
  ;; location has anything to review, and only a PTV manager's save syncs
  ;; it (D2). Fetched during an edit, the site's Save waits for it, so a
  ;; quick save can't skip the question (lipas.ui.ptv.review-fetch). Only
  ;; the site's latest fetch lands: an earlier one's late response is
  ;; dropped.
  (fn [{:keys [db]} [_ lipas-id]]
    (let [latest (get-in db [:sports-sites lipas-id :history
                             (get-in db [:sports-sites lipas-id :latest])])
          token (-> db :user :login :token)]
      (when (and token
                 (ptv-review/ptv-manager-for? (ptv-review/app-user db) latest)
                 (-> latest :ptv :last-sync)
                 (-> latest :ptv :service-channel-ids first))
        (let [id (random-uuid)
              edit? (some? (get-in db [:sports-sites lipas-id :editing]))]
          {:db (review-fetch/start db lipas-id id edit?)
           :http-xhrio
           {:method :post
            :headers {:Authorization (str "Token " token)}
            :uri (str (:backend-url db) "/actions/fetch-ptv-site-review")
            :params {:lipas-id lipas-id}
            :format (ajax/transit-request-format)
            :response-format (ajax/transit-response-format)
            ;; a hanging PTV can't keep Save waiting
            :timeout review-fetch/timeout-ms
            :on-success [::fetch-ptv-site-review-success lipas-id id]
            :on-failure [::fetch-ptv-site-review-failure lipas-id id]}})))))

(rf/reg-event-db ::fetch-ptv-site-review-success
  (fn [db [_ lipas-id id resp]]
    (if (review-fetch/latest? db lipas-id id)
      (-> db
          (assoc-in (ptv-review/site-path lipas-id) resp)
          (review-fetch/forget lipas-id))
      db)))

(rf/reg-event-fx ::fetch-ptv-site-review-failure
  ;; Without the review the save syncs as it always has, and the backend
  ;; refuses the sync over a change made in PTV that nobody has decided
  ;; about (ptv-not-reviewed). Save is released; an edit's user hears why
  ;; nothing will be asked.
  (fn [{:keys [db]} [_ lipas-id id _resp]]
    (when (review-fetch/latest? db lipas-id id)
      (cond-> {:db (drop-fetched-review db lipas-id)}
        (review-fetch/save-waits? db lipas-id)
        (assoc :dispatch [:lipas.ui.events/set-active-notification
                          {:message ((:translator db) :ptv/review-fetch-failed)
                           :severity :warning
                           :sticky? true}])))))

(rf/reg-event-fx ::open-ptv-review
  ;; The site form's PTV tab with the review open and in sight.
  (fn [{:keys [db]} [_ lipas-id]]
    {:db (-> db
             (assoc-in [:map :selected-sports-site-tab] 6)
             (assoc-in (ptv-review/open-path lipas-id) true))
     :fx [[:lipas.ui.effects/scroll-into-view! (ptv-review/panel-dom-id lipas-id)]
          [:lipas.ui.effects/focus! (ptv-review/first-open-dom-id lipas-id)]]}))

(rf/reg-event-db ::clear-ptv-site-review
  ;; After a save: it synced, so the review's base and choices are spent.
  ;; After a cancel: the choices went with the edit, and so does a fetch
  ;; still on its way.
  (fn [db [_ lipas-id]]
    (-> db
        (update-in [:ptv :review] (fn [review]
                                    (-> review
                                        (update :site dissoc lipas-id)
                                        (update :choices dissoc lipas-id)
                                        (update :undo dissoc lipas-id)
                                        (update :open dissoc lipas-id))))
        (review-fetch/forget lipas-id))))

(rf/reg-event-fx ::delete-site
  (fn [_]
    {:dispatch-n
     [[:lipas.ui.sports-sites.events/toggle-delete-dialog]]}))

(rf/reg-event-fx ::resurrect
  (fn [{:keys [db]} [_ lipas-id]]
    (let [tr (:translator db)]
      {:dispatch
       [:lipas.ui.events/confirm
        (tr :confirm/resurrect?)
        (fn []
          (==> [:lipas.ui.sports-sites.events/resurrect
                lipas-id
                on-success-default
                (fn [error]
                  (cond-> (on-failure-default {:lipas-id lipas-id})
                    (sports-site-events/site-changed? error)
                    (conj [:lipas.ui.sports-sites.events/get lipas-id])))]))]})))

(rf/reg-event-fx ::start-adding-new-site
  (fn [{:keys [db]} [_ template opts]]
    {:db (-> db ;; cleanup
             (assoc-in [:map :mode] {:name :default})
             (update-in [:map :temp] dissoc "new"))
     :dispatch-n [[:lipas.ui.search.events/set-results-view :list]
                  [:lipas.ui.sports-sites.events/start-adding-new-site template opts]
                  [:lipas.ui.loi.events/start-adding-new-loi]]}))

(rf/reg-event-fx ::discard-edits-confirmed
  ;; Without asking: Discard once confirmed, and leaving the edit
  ;; (lipas.ui.unsaved)
  (fn [_ [_ lipas-id]]
    {:fx [[:dispatch [:lipas.ui.sports-sites.events/discard-edits lipas-id]]
          ;; the PTV choices were part of the edit
          [:dispatch [::clear-ptv-site-review lipas-id]]
          [:dispatch [::stop-editing]]
          [:dispatch [:lipas.ui.search.events/submit-search]]]}))

(rf/reg-event-fx ::discard-edits
  (fn [{:keys [db]} [_ lipas-id]]
    (let [tr (-> db :translator)]
      {:dispatch
       [:lipas.ui.events/confirm
        (tr :confirm/discard-changes?)
        #(==> [::discard-edits-confirmed lipas-id])]})))

(rf/reg-event-fx ::discard-new-site-confirmed
  ;; Without asking: Discard once confirmed, and leaving the new site
  ;; (lipas.ui.unsaved)
  (fn [_ _]
    {:fx [[:dispatch [:lipas.ui.sports-sites.events/discard-new-site]]
          [:dispatch [::discard-drawing]]]}))

(rf/reg-event-fx ::discard-new-site
  (fn [{:keys [db]} _]
    (let [tr (-> db :translator)]
      {:dispatch
       [:lipas.ui.events/confirm
        (tr :confirm/discard-changes?)
        #(==> [::discard-new-site-confirmed])]})))

(defn- on-success-new [{:keys [lipas-id]}]
  [[:lipas.ui.sports-sites.events/discard-new-site]
   [:lipas.ui.map.events/stop-editing]
   [:lipas.ui.map.events/show-sports-site lipas-id]
   [:lipas.ui.search.events/submit-search]
   [:lipas.ui.login.events/refresh-login]])

(rf/reg-event-fx ::save-new-site
  ;; A double-click on Save dispatches this twice, before the button has
  ;; time to turn disabled. The second save would create another site.
  (fn [{:keys [db]} [_ data]]
    (if (get-in db [:sports-sites :save-in-progress?])
      {}
      (let [draft? false
            data (save/new-site->revision (get-in db [:sports-sites :types])
                                          data
                                          (utils/timestamp))]
        ;; commit-rev sets the flag too, but only after the second click's
        ;; event if that is already in the queue
        {:db (assoc-in db [:sports-sites :save-in-progress?] true)
         :dispatch
         [:lipas.ui.sports-sites.events/commit-rev data draft? on-success-new]}))))

;; Import geoms ;;

(defn- clear-import-candidates
  "Forgets the imported file and what was selected from it."
  [db]
  (update-in db [:map :import] merge {:data nil
                                      :batch-id nil
                                      :error nil
                                      :selected-items #{}}))

(rf/reg-event-db ::toggle-import-dialog
  (fn [db _]
    (-> db
        clear-import-candidates
        (update-in [:map :import :dialog-open?] not))))

(rf/reg-event-db ::select-import-file-encoding
  (fn [db [_ encoding]]
    (assoc-in db [:map :import :selected-encoding] encoding)))

;; Especially GPX tracks are way to dense so we simplify all geoms
;; by default.
(defn process-imports
  [geoJSON geom-type]
  (let [fcoll (-> geoJSON
                  map-utils/strip-null-geoms
                  (turf-simplify #js {:mutate true
                                      :tolerance (map-utils/simplify-scale 3)
                                      :highQuality true})
                  (js->clj :keywordize-keys true))]
    (->> fcoll
         :features
         (filter (comp #{geom-type} :type :geometry))
         (reduce (fn [res f]
                   (let [id (str (gensym))]
                     (assoc res id (assoc-in f [:properties :id] id))))
                 {})
         (merge (map-utils/normalize-geom-colls fcoll geom-type)
                (map-utils/normalize-multi-geoms fcoll geom-type)))))

(rf/reg-event-db ::set-import-candidates
  (fn [db [_ geoJSON geom-type]]
    (try
      (let [valid? (map-utils/every-coord-in-wgs84-finland-bounds? geoJSON)]
        (if valid?
          (-> db
              (assoc-in [:map :import :data] (process-imports geoJSON geom-type))
              (assoc-in [:map :import :batch-id] (str (gensym))))
          (assoc-in db [:map :import :error] {:type :coords-not-in-finland-wgs84-bounds})))
      (catch js/Error e
        ;; The dialog can only show a generic message, so make sure the
        ;; actual cause is at least visible in the console.
        (js/console.error "Geometry import failed:" e)
        (assoc-in db [:map :import :error] {:type :unknown-error :error e})))))

(rf/reg-event-fx ::load-geoms-from-file
  (fn [{:keys [db]} [_ files geom-type]]
    (let [file (aget files 0)
          params {:enc (-> db :map :import :selected-encoding)
                  :file file
                  :ext (map-utils/parse-ext file)
                  :cb (fn [data] (==> [::set-import-candidates data geom-type]))}]

      (if-let [ext (:unknown (map-utils/file->geoJSON params))]
        {:dispatch-n [(let [tr (-> db :translator)]
                        [:lipas.ui.events/set-active-notification
                         {:message (tr :map.import/unknown-format ext)
                          :success? false}])]}
        {:db (clear-import-candidates db)}))))

(rf/reg-event-db ::select-import-items
  (fn [db [_ ids]]
    (assoc-in db [:map :import :selected-items] (set ids))))

(rf/reg-event-db ::toggle-replace-existing-selection
  (fn [db _]
    (update-in db [:map :import :replace-existing?] not)))

(defn- imported-features [db existing-features]
  (let [{:keys [selected-items data]} (-> db :map :import)]
    (-> (select-keys data selected-items)
        vals
        (->> (map #(dissoc % :properties)))
        (route-parts/imported existing-features))))

(rf/reg-event-fx ::import-selected-geoms
  (fn [{:keys [db]} _]
    (let [{:keys [name lipas-id geoms]} (-> db :map :mode)
          existing (when-not (-> db :map :import :replace-existing?)
                     (:features geoms))
          fcoll (map-utils/strip-z
                  {:type "FeatureCollection"
                   :features (into (vec existing) (imported-features db existing))})]
      {:fx [[:dispatch (if (= :adding name)
                         [::update-new-geom fcoll]
                         [::update-geometries lipas-id fcoll])]
            [:dispatch [::show-imported-geoms]]
            [:dispatch [::toggle-import-dialog]]]})))

(rf/reg-event-db ::show-imported-geoms
  (fn [db _]
    (assoc-in db [:map :mode :sub-mode] :importing)))

(rf/reg-event-db ::imported-geoms-shown
  (fn [db _]
    (assoc-in db [:map :mode :sub-mode] :editing)))

(rf/reg-event-fx ::import-selected-geoms-to-new
  (fn [{:keys [db]} _]
    (let [fcoll (map-utils/strip-z
                  {:type "FeatureCollection"
                   :features (imported-features db nil)})]
      {:dispatch-n [[::new-geom-drawn fcoll]
                    [::toggle-import-dialog]]})))

(defn- add-gpx-props [{:keys [locale types cities site]} feature]
  (let [city-code (-> site :location :city :city-code)
        type-code (-> site :type :type-code)
        props {:name (-> site :name)
               :type (get-in types [type-code :name locale])
               :city (get-in cities [city-code :name locale])}]
    (assoc feature :properties props)))

(rf/reg-event-fx ::download-gpx
  (fn [{:keys [db]} [_ lipas-id]]
    (let [locale (-> db :translator (apply []))
          latest (get-in db [:sports-sites lipas-id :latest])
          site (get-in db [:sports-sites lipas-id :history latest])
          data {:site site
                :cities (-> db :cities)
                :types (get-in db [:sports-sites :types])
                :locale locale}
          fname (gstring/urlEncode (str (:name site) ".gpx"))
          xml-str (-> site :location :geometries
                      (update :features #(mapv (partial add-gpx-props data) %))
                      (gpx/geojson->gpx {:creator "LIPAS"}))]
      {:lipas.ui.effects/save-as! {:blob (js/Blob. #js [xml-str])
                                   :filename fname}})))

;; Geom simplification ;;

(rf/reg-event-fx ::open-simplify-tool
  (fn [{:keys [db]} _]
    {:db (-> db
             ruler-off
             (assoc-in [:map :mode :sub-mode] :simplifying))
     :fx [[:dispatch [::set-simplify-tolerance 0]]
          [:dispatch [::toggle-simplify-dialog]]]}))

(rf/reg-event-fx ::close-simplify-tool
  (fn [_ _]
    {:fx [[:dispatch [::toggle-simplify-dialog]]
          [:dispatch [::continue-editing]]]}))

(rf/reg-event-db ::toggle-simplify-dialog
  (fn [db _]
    (update-in db [:map :simplify :dialog-open?] not)))

(rf/reg-event-db ::set-simplify-tolerance
  (fn [db [_ v]]
    (assoc-in db [:map :simplify :tolerance] v)))

(rf/reg-event-fx ::simplify
  (fn [_ [_ lipas-id geoms tolerance]]
    (let [simplified (map-utils/simplify geoms (map-utils/simplify-scale tolerance))]
      {:fx [[:dispatch [::update-geometries lipas-id simplified]]
            [:dispatch [::close-simplify-tool]]
            [:dispatch [::continue-editing]]]})))

(rf/reg-event-fx ::simplify-new
  (fn [_ [_ geoms tolerance]]
    (let [simplified (map-utils/simplify geoms (map-utils/simplify-scale tolerance))]
      {:fx [[:dispatch [::new-geom-drawn simplified]]
            [:dispatch [::toggle-simplify-dialog]]]})))

;; Address search ;;

(rf/reg-event-db ::toggle-address-search-dialog
  (fn [db _]
    (-> db
        (update-in [:map :address-search :dialog-open?] not)
        (assoc-in [:map :address-search :keyword] "")
        (assoc-in [:map :address-search :results] []))))

(rf/reg-event-db ::clear-address-search-results
  (fn [db _]
    (assoc-in db [:map :address-search :results] [])))

(rf/reg-event-fx ::update-address-search-keyword
  (fn [{:keys [db]} [_ s]]
    {:db (assoc-in db [:map :address-search :keyword] s)
     :dispatch-n [[::search-address s]]}))

;; https://www.digitransit.fi/en/developers/apis/2-geocoding-api/autocomplete/
(rf/reg-event-fx ::search-address
  (fn [_ [_ s]]
    (if (not-empty s)
      {:http-xhrio
       {:method :get
        :uri (str "https://"
                  (utils/domain)
                  "/digitransit"
                  "/geocoding/v1"
                  "/autocomplete?"
                  "sources=oa,osm"
                  "&text=" s)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success [::address-search-success]
        :on-failure [::address-search-failure]}}
      {:dispatch [::clear-address-search-results]})))

(rf/reg-event-fx ::address-search-success
  (fn [{:keys [db]} [_ resp]]
    {:db (assoc-in db [:map :address-search :results] resp)}))

(rf/reg-event-fx ::address-search-failure
  (fn [{:keys [db]} [_ error]]
    (let [tr (:translator db)]
      {:db (assoc-in db [:errors :address-search (utils/timestamp)] error)
       :dispatch [:lipas.ui.events/set-active-notification
                  {:message (tr :notifications/get-failed)
                   :success? false}]})))

(rf/reg-event-fx ::show-address
  (fn [{:keys [db]} [_ {:keys [label geometry]}]]
    (let [feature {:type "Feature" :geometry geometry :properties {:name label}}]
      {:db (assoc-in db [:map :mode :address] feature)
       :fx
       [;; On a small screen the panel covers the map
        (when (and (small-screen? db) (-> db :map :drawer-open?))
          [:dispatch [::toggle-drawer]])
        [:dispatch [::focus-on (wgs84->epsg3067 (:coordinates geometry)) 14]]
        [:dispatch [::toggle-address-search-dialog]]]})))

(rf/reg-event-db ::hide-address
  ;; Dispatched at every click on the map. Without an address nothing
  ;; changes, as a changed mode brings an open site back into view.
  (fn [db _]
    (update-in db [:map :mode] dissoc :address)))

(defn- problems->fcoll [tr {:keys [intersections kinks geom-type]}]
  (let [kfs (-> kinks
                :features
                (->> (map #(assoc-in % [:properties :name]
                                     (tr (if (= "Polygon" geom-type)
                                           :map/polygon-kink
                                           :map/kink)))))
                not-empty)
        ifs (-> intersections
                :features
                (->> (map #(assoc-in % [:properties :name] (tr :map/intersection))))
                not-empty)]
    {:type "FeatureCollection"
     :features (into [] cat [kfs ifs])}))

(rf/reg-event-db ::show-problems
  (fn [db [_ problems]]
    (let [tr (-> db :translator)]
      (assoc-in db [:map :mode :problems] {:data (problems->fcoll tr problems)
                                           :show? true}))))

(defn- geom-type [fcoll]
  (-> fcoll :features first :geometry :type))

(rf/reg-event-fx ::duplicate-sports-site
  (fn [{:keys [db]} [_ lipas-id]]
    (let [ts (get-in db [:sports-sites lipas-id :latest])
          latest (get-in db [:sports-sites lipas-id :history ts])
          geoms (get-in latest [:location :geometries])
          ;; Strip Z coordinates to prevent issues with editing tools (e.g. split)
          ;; that don't handle 3D geometries correctly
          geoms (map-utils/strip-z geoms)
          geoms (if (= "Point" (geom-type geoms))
                  ;; Shift point by ~11m so it doesn't overlap 1:1
                  ;; with the original point.
                  (update-in geoms [:features 0 :geometry :coordinates 0] + 0.0001)
                  geoms)]
      {:dispatch-n
       [[:lipas.ui.map.events/show-sports-site nil]
        [::start-adding-new-site]
        [::new-geom-drawn geoms]
        [:lipas.ui.sports-sites.events/duplicate latest]]})))

(rf/reg-event-fx ::set-overlay
  (fn [{:keys [db]} [_ val layer]]
    {:db (update-in db [:map :selected-overlays] (if val conj disj) layer)}))

;; Takes coll of pairs like [:analysis true] [:population false]
(rf/reg-event-fx ::set-overlays
  (fn [{:keys [db]} [_ layers]]
    (let [adds (->> layers (filter second) (map first))
          removes (->> layers (filter (complement second)) (map first))]
      {:db (update-in db [:map :selected-overlays]
                      (fn [current-layers]
                        (as-> (set current-layers) $
                          (apply conj $ adds)
                          (apply disj $ removes))))})))

(rf/reg-event-fx ::enable-overlays
  (fn [{:keys [db]} [_ layers]]
    {:db (update-in db [:map :selected-overlays] into layers)}))

(rf/reg-event-fx ::show-analysis*
  (fn [{:keys [db]} _]
    {:db (-> db
             (assoc-in [:map :mode :name] :analysis)
             (assoc-in [:map :mode :sub-mode] :reachability))
     :dispatch-n
     [[::set-overlays [[:vectors true]
                       [:lois false]
                       [:schools true]
                       [:population true]
                       [:diversity-grid false]
                       [:diversity-area false]
                       [:heatmap false]
                       [:analysis true]]]
      [:lipas.ui.search.events/set-status-filter ["planning"] :append]]}))

(rf/reg-event-fx ::show-analysis
  (fn [_ [_ lipas-id]]
    {:dispatch-n
     [(when-not lipas-id
        [::show-analysis*])
                     ;; reachability events live in the lazy :analysis module
      [:lipas.ui.lazy/load-then :analysis
       [:lipas.ui.analysis.reachability.events/show-analysis lipas-id]]]}))

(rf/reg-event-fx ::hide-analysis
  (fn [{:keys [db]} _]
    {:db (-> db
             (assoc-in [:map :mode :name] :default)
             (update-in [:map :mode] dissoc :sub-mode))
     :dispatch-n [[:lipas.ui.analysis.reachability.events/clear]
                  [::set-overlays [[:vectors true]
                                   [:lois true]
                                   [:schools false]
                                   [:population false]
                                   [:diversity-grid false]
                                   [:diversity-area false]
                                   [:heatmap false]
                                   [:analysis false]]]
                  [:lipas.ui.search.events/remove-status-filter "planning"]
                  [:lipas.ui.search.events/clear-filters]]}))

(rf/reg-event-fx ::add-analysis-target
  (fn [_ _]
    (let [template {:status "planning"
                    :name "Analyysikohde"
                    :owner "unknown"
                    :admin "unknown"
                    :location
                    {:address "Testikatu 123"
                     :postal-code "12345"}}]
      {:dispatch-n
       [[::start-adding-new-site template {:adding-planning-site? true}]]})))

(rf/reg-event-fx ::add-point-from-coords
  (fn [_ [_ {:keys [crs lon lat]}]]
    (let [coords (if (= :epsg3067 crs)
                   (epsg3067->wgs84-fast #js [lat lon])
                   [lon lat])
          fcoll {:type "FeatureCollection"
                 :features [{:type "Feature" :geometry {:type "Point" :coordinates coords}}]}]
      {:dispatch-n [[::new-geom-drawn fcoll]]})))

(rf/reg-event-db ::select-sports-site-tab
  (fn [db [_ tab]]
    (assoc-in db [:map :selected-sports-site-tab] tab)))

(rf/reg-event-db ::select-new-sports-site-tab
  (fn [db [_ tab]]
    (assoc-in db [:map :selected-new-sports-site-tab] tab)))

(rf/reg-event-db ::toggle-selected-feature-id
  (fn [db [_ fid]]
    (update-in db [:map :mode :selected-features] (fn [fids]
                                                    (let [fids (or fids #{})]
                                                      (if (contains? fids fid)
                                                        (disj fids fid)
                                                        (conj fids fid)))))))

(rf/reg-event-db ::highlight-features
  (fn [db [_ fids]]
    (assoc-in db [:map :mode :selected-features] fids)))

;; Also at every click on the map, see ::hide-address
(rf/reg-event-db ::clear-highlight
  (fn [db _]
    (cond-> db
      (seq (get-in db [:map :mode :selected-features]))
      (assoc-in [:map :mode :selected-features] #{}))))

(rf/reg-event-db ::select-add-mode
  (fn [db [_ add-mode]]
    (assoc-in db [:map :add-mode] add-mode)))

(defn update-feature-properties [features fid f & args]
  ;; features seems to be LazySeq already
  (map (fn [{:keys [id] :as feature}]
         (if (= id fid)
           (apply update feature :properties f args)
           feature))
       features))

(rf/reg-event-fx ::toggle-travel-direction
  (fn [{:keys [db]} [_ lipas-id fid]]
    (let [geoms (-> db
                    (get-in [:map :mode :geoms])
                    (update :features
                            (fn [fs]
                              (update-feature-properties fs fid (fn [properties]
                                                                  (let [curr-direction (:travel-direction properties)
                                                                        new-direction (case curr-direction
                                                                                        nil "start-to-end"
                                                                                        "start-to-end" "end-to-start"
                                                                                        "end-to-start" nil)]
                                                                    (assoc properties :travel-direction new-direction)))))))]
      {:fx [[:dispatch [::update-geometries lipas-id geoms]]]})))

(rf/reg-event-fx ::set-route-part-difficulty
  (fn [{:keys [db]} [_ lipas-id fid v]]
    (let [geoms (-> db
                    (get-in [:map :mode :geoms])
                    (update :features
                            (fn [fs]
                              (if (seq v)
                                (update-feature-properties fs fid assoc :route-part-difficulty v)
                                (update-feature-properties fs fid dissoc :route-part-difficulty)))))]
      {:fx [[:dispatch [::update-geometries lipas-id geoms]]]})))

(rf/reg-event-fx ::set-itrs-technical
  (fn [{:keys [db]} [_ lipas-id fid v]]
    (let [geoms (-> db
                    (get-in [:map :mode :geoms])
                    (update :features
                            (fn [fs]
                              (if (seq v)
                                (update-feature-properties fs fid assoc :itrs-technical v)
                                (update-feature-properties fs fid dissoc :itrs-technical)))))]
      {:fx [[:dispatch [::update-geometries lipas-id geoms]]]})))

;; Reverse geocoding

(rf/reg-event-fx ::resolve-address
  (fn [_ [_ {:keys [lat lon on-success]}]]
    (when (and lat lon)
      {:http-xhrio
       {:method :get
        :uri (str "https://"
                  (utils/domain)
                  "/digitransit"
                  "/geocoding/v1"
                  "/reverse?"
                  "point.lat=" lat
                  "&point.lon=" lon
                  "&sources=nlsfi,oa,osm"
                  "&layers=street"
                  "&size=" 25)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success on-success
        :on-failure [::reverse-geocoding-search-failure]}})))

(rf/reg-event-fx ::reverse-geocoding-search-failure
  (fn [{:keys [db]} [_ resp]]
    (let [tr (:translator db)]
      {:db (assoc-in db [:map :address-locator :error] resp)
       :fx [[:dispatch [:lipas.ui.events/set-active-notification
                        {:message (tr :notifications/get-failed)
                         :success? false}]]]})))

(rf/reg-event-fx ::on-reverse-geocoding-success
  (fn [{:keys [db]} [_ resp]]
    (let [addresses (->> resp
                         :features
                         (map :properties)
                         (map #(select-keys % [:name :localadmin :postalcode :locality :label :confidence :distance])))]
      {:db (assoc-in db [:map :address-locator :reverse-geocoding-results] addresses)})))

(rf/reg-event-fx ::populate-address-with-reverse-geocoding-results
  (fn [{:keys [db]} [_ lipas-id cities reverse-geocoding-results]]
    (let [results (->> reverse-geocoding-results
                       :features
                       (map :properties)
                       (map #(select-keys % [:name :localadmin :postalcode :locality :label :confidence :distance])))
          first-result (first results)
          city-match (first (filter #(= (:localadmin first-result) (get-in % [:name :fi])) cities))
          path->val {[:location :address] (:name first-result)
                     [:location :postal-code] (:postalcode first-result)
                     [:location :postal-office] (:locality first-result)
                     [:location :city :city-code] (:city-code city-match)}]
      {:db (assoc-in db [:map :address-locator :reverse-geocoding-results] results)
       :fx [[:dispatch [:lipas.ui.map.events/select-address-locator-address first-result]]
            (cond
              ;; new sports site
              (not lipas-id)
              [:dispatch [:lipas.ui.sports-sites.events/edit-new-site-fields path->val]]
              ;; existing sports site, while its edit is open: after a Save
              ;; or Discard it would make an edit nobody sees, which
              ;; lipas.ui.unsaved would then ask about
              (get-in db [:sports-sites lipas-id :editing])
              [:dispatch [:lipas.ui.sports-sites.events/edit-fields lipas-id path->val]])]})))

(rf/reg-event-db ::select-address-locator-address
  (fn [db [_ m]]
    (assoc-in db [:map :address-locator :selected-address] m)))

(rf/reg-event-db ::open-address-locator-dialog
  (fn [db _]
    (assoc-in db [:map :address-locator :dialog-open?] true)))

(rf/reg-event-db ::close-address-locator-dialog
  (fn [db _]
    (assoc-in db [:map :address-locator :dialog-open?] false)))

(rf/reg-event-fx ::download-site-backup
  (fn [{:keys [db]} [_ lipas-id]]
    (let [fname (str "lipas_" lipas-id "_edit_data.json")
          data (-> db
                   (get-in [:sports-sites lipas-id :editing])
                   utils/clean
                   clj->js
                   js/JSON.stringify)]
      {:lipas.ui.effects/save-as! {:blob (js/Blob. #js [data])
                                   :filename fname}})))

(rf/reg-event-fx ::download-new-site-backup
  (fn [{:keys [db]} _]
    (let [data (-> db
                   (get-in [:new-sports-site :data])
                   utils/clean
                   clj->js
                   js/JSON.stringify)]
      {:lipas.ui.effects/save-as! {:blob (js/Blob. #js [data])
                                   :filename "new_sports_site_data.json"}})))

(rf/reg-event-fx ::restore-site-backup*
  ;; The backup replaces the whole edit, except what PTV has told about the
  ;; site, and which version the edit was started from. Undo doesn't reach past it: that would bring back the geometries
  ;; alone.
  (fn [{:keys [db]} [_ json lipas-id]]
    (let [edit (get-in db [:sports-sites lipas-id :editing])
          site (-> (js->clj json :keywordize-keys true)
                   (dissoc :lipas-id :ptv :reviewed :based-on)
                   (merge (select-keys edit [:lipas-id :ptv :reviewed :based-on]))
                   utils/backup->editable)
          geoms (get-in site [:location :geometries])]
      (if (empty? (:features geoms))
        {:db (assoc-in db [:map :restore-site-backup-dialog :error] :no-geometries)}
        {:db (-> db
                 (assoc-in [:sports-sites lipas-id :editing] site)
                 (update-in [:map :temp] dissoc lipas-id)
                 (update-in [:map :mode] merge {:geoms geoms
                                                :selected-features #{}
                                                :join nil
                                                ;; draws them on the map
                                                :sub-mode :importing}))
         :fx [;; the open forms have the old values
              [:dispatch [::select-sports-site-tab 0]]
              [:dispatch [:lipas.ui.sports-sites.activities.events/clear]]
              [:dispatch [::close-restore-site-backup-dialog]]]}))))

(rf/reg-event-fx ::restore-site-backup
  (fn [_ [_ files lipas-id]]
    (let [file (aget files 0)
          cb (fn [json]
               (rf/dispatch [::restore-site-backup* json lipas-id]))
          _ (map-utils/file->geoJSON {:file file :ext "json" :enc "utf-8" :cb cb})]
      {})))

(rf/reg-event-fx ::open-restore-site-backup-dialog
  (fn [{:keys [db]} [_ lipas-id]]
    {:db (-> db
             (assoc-in [:map :restore-site-backup-dialog :open?] true)
             (assoc-in [:map :restore-site-backup-dialog :error] nil)
             (assoc-in [:map :restore-site-backup-dialog :lipas-id] lipas-id))}))

(rf/reg-event-fx ::close-restore-site-backup-dialog
  (fn [{:keys [db]} _]
    {:db (-> db
             (assoc-in [:map :restore-site-backup-dialog :open?] false)
             (assoc-in [:map :restore-site-backup-dialog :lipas-id] nil))}))
