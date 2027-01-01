(ns lipas.ui.search.views
  (:require ["@mui/material/Alert$default" :as Alert]
            ;; Used as [:> Box ...], which clj-kondo resolves to cljs.core/Box
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/Box$default" :as Box]
            ["@mui/material/Button$default" :as Button]
            ["@mui/material/CircularProgress$default" :as CircularProgress]
            ["@mui/material/Dialog$default" :as Dialog]
            ["@mui/material/DialogActions$default" :as DialogActions]
            ["@mui/material/DialogContent$default" :as DialogContent]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Stack$default" :as Stack]
            ["@mui/material/Tab$default" :as Tab]
            ["@mui/material/TablePagination$default" :as TablePagination]
            ["@mui/material/Tabs$default" :as Tabs]
            ["@mui/material/TextField$default" :as TextField]
            ["@mui/material/ToggleButton$default" :as ToggleButton]
            ["@mui/material/ToggleButtonGroup$default" :as ToggleButtonGroup]
            ["@mui/material/Tooltip$default" :as Tooltip]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.data.prop-types :as prop-types]
            [lipas.roles :as roles]
            [lipas.ui.components.autocompletes :as autocompletes :refer [autocomplete2]]
            [lipas.ui.components.checkboxes :as checkboxes]
            [lipas.ui.components.layouts :as layouts]
            [lipas.ui.components.lists :as lists]
            [lipas.ui.components.scrolling :as scrolling]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.components.tables :as tables]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.mui :as mui]
            [lipas.ui.reports.views :as reports]
            [lipas.ui.search.events :as events]
            [lipas.ui.search.subs :as subs]
            [lipas.ui.utils :refer [<== ==>] :as utils]
            [malli.core :as m]
            [re-frame.core :as rf]
            [reagent.core :as r]))

(defn- filter-layout
  [{:keys [size] :as _props} & children]
  [:> Grid (merge {:item true} (when (= "large" size) {:xs 12 :md 6 :lg 4}))
   (into [:> Grid {:container true :direction "column"}]
         (for [c children]
           [:> Grid {:item true}
            c]))])

;; Text-fields are nasty to reset and filters contain many of
;; them. Therefore we use this ugly hack to change react-key for the
;; filter container component when "clear filters" button is clicked.
(def ugly-forcer (r/atom 0))

(defn- localized
  "The current locale's text of a {:fi .. :se .. :en ..} map, Finnish when
  that locale has none."
  [tr m]
  (or (not-empty (get m (tr))) (get m :fi)))

(defn property-filter-input
  "Renders an input component for a single property filter based on its data type"
  [{:keys [tr prop-def filter-value on-change]}]
  (let [data-type (:data-type prop-def)
        prop-name (localized tr (:name prop-def))]

    (case data-type
      "numeric"
      [:> Grid {:container true :spacing 2}
       [:> Grid {:item true :xs 6}
        [text-fields/text-field
         {:label "Min"
          :defer-ms 500
          :type "number"
          :value (:min filter-value)
          :on-change #(on-change (assoc filter-value :type :range :min %))}]]
       [:> Grid {:item true :xs 6}
        [text-fields/text-field
         {:label "Max"
          :defer-ms 500
          :type "number"
          :value (:max filter-value)
          :on-change #(on-change (assoc filter-value :type :range :max %))}]]]

      "boolean"
      [:> ToggleButtonGroup
       {:value (case (:value filter-value)
                 true "yes"
                 false "no"
                 "all")
        :exclusive true
        :size "small"
        :on-change (fn [_event new-value]
                     (when new-value
                       (on-change {:type :boolean
                                   :value (case new-value
                                            "yes" true
                                            "no" false
                                            "all" nil)})))}
       [:> ToggleButton {:value "all"}
        (tr :search/boolean-filter-all)]
       [:> ToggleButton {:value "yes"}
        (tr :search/boolean-filter-yes)]
       [:> ToggleButton {:value "no"}
        (tr :search/boolean-filter-no)]]

      "string"
      [text-fields/text-field
       {:label (tr :search/contains-text)
        :placeholder (str prop-name "...")
        :defer-ms 500
        :value (:text filter-value)
        :on-change #(on-change {:type :string :text %})}]

      "enum"
      (let [options (->> (:opts prop-def)
                         (map (fn [[k v]]
                                {:key k
                                 :label (or (localized tr (:label v)) k)}))
                         (sort-by :label))]
        [autocompletes/autocomplete
         {:label prop-name
          :value (first (:values filter-value))
          :items options
          :value-fn :key
          :label-fn :label
          :key-fn :key
          :on-change #(when % (on-change {:type :enum :values [%]}))}])

      "enum-coll"
      (let [options (->> (:opts prop-def)
                         (map (fn [[k v]]
                                {:value k
                                 :label (or (localized tr (:label v)) k)}))
                         (sort-by :label))
            ;; Map stored keyword values back to full option objects
            selected-values (set (:values filter-value))
            selected-options (filter #(contains? selected-values (:value %)) options)]
        (r/as-element
          [autocomplete2
           {:label prop-name
            :multiple true
            :value (to-array selected-options)
            :options options
            :onChange (fn [_event selected-items]
                        (let [values (vec (map :value (js->clj selected-items :keywordize-keys true)))]
                          (on-change {:type :enum :values values})))}]))

      ;; Default fallback
      [:> Typography {:variant "caption"}
       (str "Unsupported type: " data-type)])))

(defn- get-available-properties
  "Returns a vector of all available properties with their metadata for
  autocomplete. Deprecated props are left out — they can still be queried
  through the API, just not offered as a filter here."
  [tr]
  (->> prop-types/active
       (map (fn [[prop-key prop-def]]
              {:key prop-key
               :label (or (localized tr (:name prop-def)) (name prop-key))
               :data-type (:data-type prop-def)
               :def prop-def}))
       (sort-by :label)
       vec))

(defn add-property-filter
  "Component for adding a new property filter via autocomplete"
  [{:keys [tr size]}]
  (let [prop-filters (<== [::subs/properties-filters])
        available-props (get-available-properties tr)

        ;; Filter out already added properties
        unselected-props (remove (fn [prop]
                                   (contains? prop-filters (:key prop)))
                                 available-props)]

    [filter-layout {:size size}
     [autocompletes/autocomplete
      {:label (tr :search/add-property-filter)
       :value nil
       :items unselected-props ; Pass full property objects
       :value-fn :key ; Extract :key for values
       :label-fn :label ; Extract :label for display
       :key-fn :key ; Use :key for React keys (ensures uniqueness)
       :on-change (fn [prop-key]
                    (when prop-key
                      (let [prop-def (get prop-types/all prop-key)
                            data-type (:data-type prop-def)
                            initial-value (case data-type
                                            "numeric" {:type :range}
                                            "boolean" {:type :boolean :value nil}
                                            "string" {:type :string :text ""}
                                            "enum" {:type :enum :values []}
                                            "enum-coll" {:type :enum :values []}
                                            {})]
                        (==> [::events/set-property-filter prop-key initial-value]))))}]]))

(defn active-property-filter
  "Component for displaying and editing a single active property filter"
  [{:keys [tr size prop-key]}]
  (let [prop-filters (<== [::subs/properties-filters])
        filter-value (get prop-filters prop-key)
        prop-def (get prop-types/all prop-key)
        prop-name (or (localized tr (:name prop-def)) (name prop-key))]

    (when (and filter-value prop-def)
      [filter-layout {:size size}
       [:> Stack {:spacing 1 :direction "column"}
        [:> Stack {:direction "row" :spacing 1 :align-items "center"}
         [:> Typography {:variant "caption" :sx {:flex-grow 1}}
          prop-name]
         [:> IconButton
          {:size "small"
           :on-click #(==> [::events/remove-property-filter prop-key])}
          [:> Icon "close"]]]

        [property-filter-input
         {:tr tr
          :prop-key prop-key
          :prop-def prop-def
          :filter-value filter-value
          ;; Always update the filter value, never auto-remove
          ;; Filters are only removed when user clicks the X button
          :on-change #(==> [::events/set-property-filter prop-key %])}]]])))

(defn property-filters
  "Inline property filters with Add Filter button"
  [{:keys [tr size]}]
  (let [prop-filters (<== [::subs/properties-filters])
        active-filter-keys (keys prop-filters)]

    [:<>
     ;; Render active property filters
     (for [prop-key active-filter-keys]
       ^{:key prop-key}
       [active-property-filter {:tr tr :size size :prop-key prop-key}])

     ;; Add Filter button
     [add-property-filter {:tr tr :size size}]

     ;; Clear all property filters button (only show when filters exist)
     (when (not-empty prop-filters)
       [filter-layout {:size size}
        [:> Button
         {:color "secondary"
          :variant "outlined"
          :size "small"
          :on-click #(==> [::events/clear-property-filters])}
         (tr :search/clear-property-filters)]])]))

(defn- permissions-filter [{:keys [tr size]}]
  (let [has-edit-permission? (<== [::subs/edit-permission-filter])]
    (when (<== [:lipas.ui.user.subs/check-privilege
                {:city-code ::roles/any
                 :type-code ::roles/any
                 :lipas-id ::roles/any}
                :site/create-edit])
      [filter-layout {:size size}
       [checkboxes/checkbox
        {:value has-edit-permission?
         :label (tr :search/permissions-filter)
         :on-change #(==> [::events/set-filters-by-permissions %])}]])))

(defn- types-filter [{:keys [tr size]}]
  (let [type-codes (<== [::subs/types-filter])
        geometry-types (<== [::subs/geometry-types-filter])]
    [filter-layout {:size size}
     [:> Typography {:variant "caption"}
      (tr :actions/select-types)]
     [selects/type-category-selector
      {:tr tr
       :value type-codes
       :on-change #(==> [::events/set-type-filter %])}]

     ;; Points, routes, areas
     (into [:<>]
           (for [geometry-type ["Point" "LineString" "Polygon"]]
             [checkboxes/checkbox
              {:value (contains? geometry-types geometry-type)
               :label (tr (keyword :type geometry-type))
               :on-change #(==> [::events/toggle-geometry-type-filter geometry-type %])}]))]))

;; Regions: cities, avis and provinces
(defn- regions-filter [{:keys [tr size]}]
  (let [city-codes (<== [::subs/cities-filter])]
    [filter-layout {:size size}
     [:> Typography {:variant "caption"}
      (tr :actions/select-cities)]
     [selects/region-selector
      {:value city-codes
       :on-change #(==> [::events/set-city-filter %])}]]))

(defn- admins-filter [{:keys [tr size]}]
  (let [admins (<== [::subs/admins-filter])]
    [filter-layout {:size size}
     [:> Typography {:variant "caption"}
      (tr :actions/select-admins)]
     [selects/admin-selector
      {:tr tr
       :value admins
       :on-change #(==> [::events/set-admins-filter %])}]]))

(defn- owners-filter [{:keys [tr size]}]
  (let [owners (<== [::subs/owners-filter])]
    [filter-layout {:size size}
     [:> Typography {:variant "caption"}
      (tr :actions/select-owners)]
     [selects/owner-selector
      {:tr tr
       :value owners
       :on-change #(==> [::events/set-owners-filter %])}]]))

(defn- construction-year-filter [{:keys [tr size]}]
  (let [year-min (<== [::subs/construction-year-min-filter])
        year-max (<== [::subs/construction-year-max-filter])]
    [filter-layout {:size size}
     [:> Typography {:variant "caption"}
      (tr :actions/filter-construction-year)]

     [:> Grid {:container true :spacing 2}
      [:> Grid {:item true :xs 6}
       [text-fields/text-field
        {:label "Min"
         :defer-ms 500
         :type "number"
         :value year-min
         :on-change #(==> [::events/set-construction-year-min-filter %])}]]
      [:> Grid {:item true :xs 6}
       [text-fields/text-field
        {:label "Max"
         :defer-ms 500
         :type "number"
         :value year-max
         :on-change #(==> [::events/set-construction-year-max-filter %])}]]]]))

(defn- statuses-filter [{:keys [size label]}]
  (let [statuses (<== [::subs/statuses-filter])]
    [filter-layout {:size size}
     [selects/status-selector
      {:multi? true
       :value statuses
       :label label
       :on-change #(==> [::events/set-status-filter %])}]]))

(defn- loi-types-filter [{:keys [tr size]}]
  (let [loi-types (<== [::subs/loi-types-filter])]
    [filter-layout {:size size}
     [:> Typography {:variant "caption"}
      (tr :actions/select-types)]
     [selects/loi-type-selector
      {:value loi-types
       :on-change #(==> [::events/set-loi-type-filter %])}]]))

(defn- filter-grid [{:keys [size]} & children]
  ^{:key @ugly-forcer}
  (into [:> Grid
         {:container true
          :spacing 3
          :direction (if (= "large" size) "row" "column")}]
        children))

(defn sports-site-filters [props]
  [filter-grid props
   [permissions-filter props]
   [types-filter props]
   [regions-filter props]
   [admins-filter props]
   [owners-filter props]
   [construction-year-filter props]
   [statuses-filter props]
   [property-filters props]])

(defn loi-filters [props]
  [filter-grid props
   [loi-types-filter props]
   [regions-filter props]
   [statuses-filter props]])

(defn pagination
  [{:keys [tr page page-size page-sizes total change-page-size?] :as props}]
  [:> TablePagination
   (merge
     {:component "div"
      :rows-per-page page-size
      :rows-per-page-options #js [page-size]
      :label-displayed-rows
      (fn [^js props]
        (tr :search/pagination (.-from props) (.-to props) (.-count props) (.-page props)))
      :count (or total 0)
      :on-page-change #(==> [::events/change-result-page %2])

      :page page
      :sx (fn [^js theme]
            #js {;; Adjust flexbox shrink so that "Näytä kerralla" and "Tuloset x-y"
                ;; shrink on narrow (mobile screens).
                ;; Enable text-overflow ellipsis for them.
                ;; Try responsive reduce margins on small screens to allow text to fit better.
                 ".MuiTablePagination-spacer" #js {:flex "1 1 0%"}
                 ".MuiTablePagination-selectLabel" #js {:flexBasis "auto"
                                                        :flexShrink 1
                                                        :white-space "nowrap"
                                                        :overflow "hidden"
                                                        :textOverflow "ellipsis"}
                 ".MuiTablePagination-input" (clj->js {:mr 1
                                                       :ml 0.5
                                                       (.. theme -breakpoints (up "sm")) #js {:ml 4
                                                                                              :mr 1}})
                 ".MuiTablePagination-displayedRows" #js {:flexBasis "auto"
                                                          :flexShrink 1
                                                          :white-space "nowrap"
                                                          :overflow "hidden"
                                                     ;; Change right-to-left text to get the ellipsis in the beginning...
                                                     ;; does this have other undesired side-effects?
                                                          :direction "rtl"
                                                          :textOverflow "ellipsis"}
                 ".MuiTablePagination-actions" (clj->js {:ml 0.5
                                                         (.. theme -breakpoints (up "sm")) #js {:ml 2.5}})})}
     (when change-page-size?
       {:rows-per-page-options (clj->js page-sizes)
        :on-rows-per-page-change #(==> [::events/change-result-page-size
                                        (-> %1 .-target .-value)])
        :label-rows-per-page (tr :search/page-size)})
     (dissoc props :tr :change-page-size? :total :page-sizes :page-size))])

(defn- keep-scroll
  "A `:ref` for something inside the scrolling side panel. Scrolls the panel
  to `scroll-top`, and keeps the panel in the `panel` atom."
  [panel scroll-top]
  (fn [^js el]
    (reset! panel (some-> el (.closest ".MuiDrawer-paper")))
    (when (and @panel scroll-top)
      (set! (.-scrollTop ^js @panel) scroll-top))))

(defn- results-table* [{:keys [on-result-click content-ref]}]
  (let [tr (<== [:lipas.ui.subs/translator])
        specs (<== [::subs/results-table-specs])
        headers (<== [::subs/results-table-headers])
        selected-columns (<== [::subs/selected-results-table-columns])
        sort-opts (<== [::subs/sort-opts])
        in-progress? (<== [::subs/in-progress?])
        quick-edit (<== [::subs/quick-edit])
        saving? (<== [:lipas.ui.sports-sites.subs/save-in-progress?])
        results (<== [::subs/search-results-table-data])
        total (<== [::subs/search-results-total-count])
        pagination-opts (<== [::subs/pagination])
        page-sizes (-> pagination-opts :page-sizes)
        page-size (-> pagination-opts :page-size)
        page (-> pagination-opts :page)]

    [:> Grid
     {:container true
      :align-items "center"
      :justify-content "space-between"
      :ref content-ref
      :style {:padding "0.5em"}}

     ;; Pagination
     [:> Grid {:item true}
      [pagination
       {:tr tr
        :total total
        :page page
        :page-size page-size
        :page-sizes page-sizes
        :change-page-size? true
        :style {:margin-right "2em"}}]]

     [:> Grid {:item true}
      [reports/dialog {:tr tr}]]

     ;; Rank results close to map center higher
     [:> Grid {:item true}
      [checkboxes/checkbox
       {:style {:height "100%"}
        :label (tr :search/display-closest-first)
        :value (= :score (:sort-fn sort-opts))
        :on-change #(==> [::events/toggle-sorting-by-distance])}]]

     ;; Select table columns
     [:> Grid {:item true :style {:padding-right "0.5em"}}
      [selects/search-results-column-selector
       {:value selected-columns
        :on-change #(==> [::events/select-results-table-columns %])}]]

     ;; The table
     [:> Grid {:item true :xs 12}
      [scrolling/floating-scrollbar
       {:render
        (fn [ref]
          [tables/table-v2
           {:key (:sort-fn sort-opts)
            :container-ref ref
            ;; Sorting happens in ES (see search-query/resolve-sort) -- the table
            ;; renders the hits in the order they arrive.
            :server-sorted? true
            :sort-fn (:sort-fn sort-opts)
            :in-progress? in-progress?
            :items results
            :action-icon "location_on"
            :action-label (tr :map/zoom-to-site)
            :edit-label (tr :actions/edit)
            :save-label (tr :actions/save)
            :discard-label (tr :actions/discard)
            :on-select #(on-result-click %)
            :sort-asc? (:asc? sort-opts)
            :sort-then (:then sort-opts)
            :sort-hints [(tr :search/sorted-first) (tr :search/sorted-then)]
            :allow-editing? :permission?
            :allow-saving? (fn [item]
                             (and
                               (get-in quick-edit [(:lipas-id item) :fetched?])
                               (not saving?)
                               (->> item
                                    (reduce
                                      (fn [res [k v]]
                                        (if-let [spec (and (or (-> k specs :required?)
                                                               (some? v))
                                                           (-> k specs :spec))]
                                          (conj res (m/validate spec v))
                                          (conj res true)))
                                      [])
                                    (every? true?))))
            :on-item-save #(==> [::events/save-edits %1 %2])
            :on-sort-change #(==> [::events/change-sort-order %])
            :on-edit-start #(==> [::events/start-quick-edit (:lipas-id %)])
            :headers headers}])}]]

     ;; Pagination vol 2
     [:> Grid {:item true}
      [pagination
       {:tr tr
        :total total
        :page page
        :page-size page-size
        :page-sizes page-sizes
        :change-page-size? true}]]

     [scrolling/back-to-top {:label (tr :actions/back-to-top)}]]))

(defn results-table [_props]
  (r/with-let [panel (atom nil)
               content-ref (keep-scroll panel @(rf/subscribe [::subs/table-scroll-top]))]
    (fn [{:keys [on-result-click]}]
      [results-table*
       {:content-ref content-ref
        :on-result-click (fn [item]
                           (when-let [^js el @panel]
                             (==> [::events/remember-table-scroll (.-scrollTop el)]))
                           (on-result-click item))}])))

(defn- loading-overlay []
  [:> Stack
   {:sx {:position "absolute"
         :top 0
         :bottom 0
         :left 0
         :right 0
         :backgroundColor "rgba(255, 255, 255, 0.6)"
         :zIndex 1000
         :alignItems "center"}}
   [:> CircularProgress {:style {:margin-top "1em"}}]])

(defn results-list [{:keys [on-result-click]}]
  (let [tr (<== [:lipas.ui.subs/translator])
        in-progress? (<== [::subs/in-progress?])
        results (<== [::subs/search-results-list-data])
        total (<== [::subs/search-results-total-count])

        pagination-opts (<== [::subs/pagination])

        page-sizes (-> pagination-opts :page-sizes)
        page-size (-> pagination-opts :page-size)
        page (-> pagination-opts :page)]

    [:> Stack
     {:flexGrow 1
      :direction "column"}
     [pagination
      {:tr tr
       :total total
       :page page
       :page-size page-size
       :page-sizes page-sizes
       :change-page-size? true
       :style {:padding-right 0 :padding-left 0}}]

     ;; Results
     [:> Stack
      {:flexGrow 1
       :direction "column"
       :sx {:position "relative"}}
      ;; Keep the results list in React tree even when loading new results.
      ;; Unmounting and mounting the virtualized-list would force e.g.
      ;; new measurement, which causes extra rendering flashing.
      ;; When loading new results, show a overlay and a spinner over the results
      ;; list.
      (when in-progress?
        [loading-overlay])
      (r/as-element
        [lists/virtualized-list
         {:items results
          :key-fn :lipas-id
          :landing-bay? true
          :label-fn :name
          :label2-fn (fn [search-doc]
                       (when search-doc
                         (r/as-element
                           [:<>
                            (when-let [closed (:closed search-doc)]
                              [:> Typography {:component "span" :variant "inherit" :color "error"}
                               closed " · "])
                            (str (-> search-doc :type.name) ", "
                                 (-> search-doc :location.city.name)
                                 ;; uncomment for search tuning
                                 ;;" " (-> % :score)
                                 )])))
          :on-item-click on-result-click}])]]))

(defn loi-results-list []
  (let [tr (<== [:lipas.ui.subs/translator])
        in-progress? (<== [::subs/loi-in-progress?])
        results (<== [::subs/loi-results-list-data])
        total (<== [::subs/loi-results-total-count])
        {:keys [page page-size]} (<== [::subs/loi-pagination])]
    [:> Stack
     {:flexGrow 1
      :direction "column"}
     [pagination
      {:tr tr
       :total total
       :page page
       :page-size page-size
       :on-page-change #(==> [::events/change-loi-result-page %2])
       :style {:padding-right 0 :padding-left 0}}]

     [:> Stack
      {:flexGrow 1
       :direction "column"
       :sx {:position "relative"}}
      (when in-progress?
        [loading-overlay])
      (r/as-element
        [lists/virtualized-list
         {:items results
          :key-fn :id
          :landing-bay? true
          :label-fn :name
          :label2-fn (fn [{:keys [type-name city-name]}]
                       (str/join ", " (remove nil? [type-name city-name])))
          :on-item-click (fn [{:keys [id]}]
                           (==> [:lipas.ui.map.events/show-loi id]))}])]]))

(defn- filters-dot [{:keys [tr]}]
  [:> Box {:component "span"
           :title (tr :search/tab-filters-active)
           :sx {:width 8 :height 8 :border-radius "50%"
                :bgcolor "secondary.main" :display "inline-block"}}])

(defn- tab-label [{:keys [tr label total filters-active?]}]
  ;; On a phone the count and the dot wrap under the label together instead
  ;; of overflowing it.
  [:> Stack {:direction "row"
             :align-items "center"
             :justify-content "center"
             :flex-wrap "wrap"
             :sx {:column-gap 1}}
   [:span label]
   [:> Stack {:direction "row" :align-items "center" :sx {:column-gap 1}}
    (when total
      [:> Typography {:variant "body2" :component "span" :sx {:opacity 0.7}}
       total])
    (when filters-active?
      [filters-dot {:tr tr}])]])

(defn search-tabs
  "Liikuntapaikat | Muut kohteet, each with its hit count, so the user sees
  where the hits are whichever tab is open, and a dot while its own
  filters are on: those still shape the map from the other tab."
  [{:keys [tr]}]
  (let [tab (<== [::subs/tab])
        sports-site-total (<== [::subs/search-results-total-count])
        loi-total (:total (<== [::subs/loi-search]))
        sports-site-filters? (<== [::subs/sports-site-filters-active?])
        loi-filters? (<== [::subs/loi-filters-active?])
        aria-label (fn [label total filters?]
                     (str label (when total (str ", " total))
                          (when filters? (str ", " (tr :search/tab-filters-active)))))]
    [:> Tabs
     {:value (name tab)
      :on-change #(==> [::events/select-tab (keyword %2)])
      :variant "fullWidth"
      :indicator-color "secondary"
      :text-color "inherit"
      ;; Not equal halves: sports sites are the main thing
      :sx {:width "100%" :border-bottom 1 :border-color "divider"}}
     [:> Tab
      {:value "sports-site"
       :sx {:min-width 0 :px 1 :flex "2 1 auto" :font-size "1.1rem" :font-weight 700}
       :aria-label (aria-label (tr :search/tab-sports-sites) sports-site-total sports-site-filters?)
       :label (r/as-element
                [tab-label {:tr tr
                            :label (tr :search/tab-sports-sites)
                            :total sports-site-total
                            :filters-active? sports-site-filters?}])}]
     [:> Tab
      {:value "loi"
       :sx {:min-width 0 :px 1 :flex "1 1 auto" :font-size "0.8rem" :font-weight 400}
       :aria-label (aria-label (tr :search/tab-lois) loi-total loi-filters?)
       :label (r/as-element
                [tab-label {:tr tr
                            :label (tr :search/tab-lois)
                            :total loi-total
                            :filters-active? loi-filters?}])}]]))

(defn other-tab-hint
  "When the open tab has no hits but the other does, says so: a search
  that finds nothing here may well have found what the user meant there."
  [{:keys [tr]}]
  (let [tab (<== [::subs/tab])
        sports-site-total (<== [::subs/search-results-total-count])
        loi-total (<== [::subs/loi-results-total-count])
        sports-site-results (<== [::subs/search-results-fast])
        loi-search (<== [::subs/loi-search])
        sports-site-in-progress? (<== [::subs/in-progress?])
        loi-in-progress? (<== [::subs/loi-in-progress?])
        ;; Not before both searches have answered: one tab's count would
        ;; otherwise read as 0 for a moment.
        settled? (and (some? sports-site-results)
                      (some? (:total loi-search))
                      (not sports-site-in-progress?)
                      (not loi-in-progress?))
        [other n] (case tab
                    :sports-site (when (and (zero? sports-site-total) (pos? loi-total))
                                   [:loi loi-total])
                    :loi (when (and (zero? loi-total) (pos? sports-site-total))
                           [:sports-site sports-site-total]))
        msg (case [other (= 1 n)]
              [:loi true] :search/hit-in-lois
              [:loi false] :search/hits-in-lois
              [:sports-site true] :search/hit-in-sports-sites
              [:sports-site false] :search/hits-in-sports-sites
              nil)]
    (when (and settled? other)
      [:> Alert
       {:severity "info"
        :sx {:width "100%" :box-sizing "border-box"}
        :action (r/as-element
                  [:> Button {:color "inherit"
                              :size "small"
                              :on-click #(==> [::events/select-tab other])}
                   (tr :search/show-hits)])}
       (tr msg n)])))

(def ^:private search-input-sx
  "As on lvv.fi: a dark blue outline, rounded but for the lower right corner."
  {"& .MuiOutlinedInput-root"
   {:height 44 :pl 1 :pr 0.5 :border-radius "22px 22px 0 22px" :bgcolor "background.paper"}
   "& .MuiOutlinedInput-root .MuiOutlinedInput-notchedOutline"
   {:border-width 2 :border-color "primary.main"}
   ;; The outline is as thick without focus, so focus needs a mark of its own
   "& .MuiOutlinedInput-root.Mui-focused"
   {:box-shadow (str "0 0 0 4px " mui/turquoise)}})

(defn search-input
  [{:keys [max-width]}]
  (let [tr (<== [:lipas.ui.subs/translator])
        search-str (<== [::subs/search-string])
        search #(==> [::events/search-with-keyword :fit-view])]
    [:> Box {:sx (merge {:width "100%"} (when max-width {:max-width max-width}))}
     [text-fields/text-field
      {:value search-str
       :placeholder (tr :search/placeholder)
       :variant "outlined"
       :size "small"
       :sx search-input-sx
       :fullWidth true
       :defer-ms 10
       :adornment [:> IconButton {:color "primary"
                                  :aria-label (tr :search/search)
                                  :title (tr :search/search)
                                  :on-click search}
                   [:> Icon "search"]]
       :on-change #(==> [::events/update-search-string %])
       :on-key-press (fn [e]
                       (when (= 13 (.-charCode e)) ; Enter
                         (search)))}]]))

(defn save-dialog []
  (r/with-let [name' (r/atom nil)]
    (let [tr (<== [:lipas.ui.subs/translator])
          open? (<== [::subs/save-dialog-open?])]
      [:> Dialog {:open open?}
       [:> DialogContent
        [text-fields/text-field
         {:label (tr :general/name)
          :value @name'
          :on-change #(reset! name' %)}]]
       [:> DialogActions
        [:> Button {:on-click #(==> [::events/toggle-save-dialog])}
         (tr :actions/cancel)]
        [:> Button
         {:disabled (empty? @name')
          :on-click #(==> [::events/save-current-search @name'])}
         (tr :actions/save)]]])))

(defn- clear-filters-button [{:keys [tr]}]
  [:> Button
   {:color "secondary"
    :size "small"
    :on-click (fn []
                (==> [::events/clear-filters])
                (swap! ugly-forcer inc))}
   (tr :search/clear-filters)])

(defn- copy-link-button [{:keys [tr]}]
  [:> Tooltip {:title (tr :search/copy-link-tooltip)
               ;; The button's name is its text
               :describe-child true}
   [:> Button
    {:size "small"
     :start-icon (r/as-element [:> Icon "link"])
     :on-click #(==> [:lipas.ui.map.events/copy-view-link])}
    (tr :search/copy-link)]])

(defn- link-dialog
  "The link for copying by hand"
  [{:keys [tr]}]
  (let [url (<== [:lipas.ui.map.subs/view-link])
        close #(==> [:lipas.ui.map.events/show-view-link nil])]
    [:> Dialog {:open (some? url) :on-close close :full-width true}
     [:> DialogContent
      [:> Typography {:sx {:mb 2}} (tr :search/copy-link-by-hand)]
      [:> TextField
       {:value (or url "")
        :full-width true
        :multiline true
        :auto-focus true
        :on-focus (fn [^js e] (.select (.-target e)))
        :slot-props #js {:htmlInput #js {:readOnly true
                                         :aria-label (tr :search/copy-link)}}}]]
     [:> DialogActions
      [:> Button {:on-click close} (tr :actions/close)]]]))

(defn- sports-site-results-header
  "Results count, clear filters button and result view selectors"
  [{:keys [tr]}]
  (let [total (<== [::subs/search-results-total-count])
        result-view (<== [::subs/search-results-view])
        filters-active? (<== [::subs/filters-active?])
        saved-searches (<== [:lipas.ui.user.subs/saved-searches])
        logged-in? (<== [:lipas.ui.subs/logged-in?])]
    [:div {:style {:width "100%"}}
     [:> Stack
      {:align-items "center"
       :spacing 1
       :justify-content "space-between"
       :direction "row"
       :style {:padding-top "0.5em" :padding-bottom "0.5em" :flex-wrap "wrap"}}

      ;; Results ocunt
      [:> Typography
       {:variant "body2" :style {:font-weight 600 :font-size "0.9rem" :margin-left "0.5em"}}
       (tr :search/results-count total)]

      ;; Clear filters button
      (when (and filters-active? (= :table result-view))
        [clear-filters-button {:tr tr}])

      ;; Save search btn
      (when (and filters-active? logged-in? (= :table result-view))
        [:> Tooltip {:title (tr :search/save-search)}
         [:> Button {:on-click #(==> [::events/toggle-save-dialog])}
          [:> Icon "save"]]])

      ;; Saved searches select
      (when (and logged-in? (= :table result-view) saved-searches)
        [selects/select
         {:style {:width "170px"}
          :items saved-searches
          :value "dummy"
          :render-value (constantly (str (tr :lipas.user/saved-searches) "..."))
          :label-fn :name
          :value-fn identity
          :on-change #(==> [::events/select-saved-search %])}])

      (when (and filters-active? (= :list result-view))
        [clear-filters-button {:tr tr}])

      ;; Copy link, change result view (list | table)
      ;; On the right also when there's no room for them on the first row
      [:> Stack {:direction "row" :align-items "center" :style {:margin-left "auto"}}
       [copy-link-button {:tr tr}]
       [:> Tooltip {:title (tr :search/list-view)}
        [:> IconButton {:on-click #(==> [::events/set-results-view :list])}
         [:> Icon {:color (if (= :list result-view)
                            "secondary"
                            "inherit")}
          "view_stream"]]]

       [:> Tooltip {:title (tr :search/table-view)}
        [:> IconButton {:on-click #(==> [::events/set-results-view :table])}
         [:> Icon {:color (if-not (= :list result-view)
                            "secondary"
                            "inherit")}
          "view_column"]]]]]]))

(defn- loi-results-header
  "LOIs are listed, never tabled: just the count and clearing the filters."
  [{:keys [tr]}]
  (let [total (<== [::subs/loi-results-total-count])
        filters-active? (<== [::subs/filters-active?])]
    [:div {:style {:width "100%"}}
     [:> Stack
      {:align-items "center"
       :spacing 1
       :justify-content "space-between"
       :direction "row"
       ;; as tall as the sports-site header with its icon buttons
       :style {:padding-top "0.5em" :padding-bottom "0.5em" :min-height "40px"}}
      [:> Typography
       {:variant "body2" :style {:font-weight 600 :font-size "0.9rem" :margin-left "0.5em"}}
       (tr :search/results-count total)]
      (when filters-active?
        [clear-filters-button {:tr tr}])]]))

(defn- bounding-box-filter
  "Only from the area visible on the map"
  [{:keys [tr]}]
  [checkboxes/checkbox
   {:label (tr :map/bounding-box-filter)
    :disabled (not (<== [::subs/allow-changing-bounding-box-filter?]))
    :value (<== [::subs/bounding-box-filter])
    :on-change #(==> [::events/set-bounding-box-filter %])}])

(defn- filters-box
  "The filters of the open tab. Closed it tells by a dot that some are on:
  the hits they leave out would seem to be missing."
  [{:keys [tr size result-view lois?]}]
  (let [tab (<== [::subs/active-tab])
        props (cond-> {:tr tr :size size}
                ;; Not "Liikuntapaikan tila": it filters LOIs too.
                lois? (assoc :label (tr :search/status-filter)))]
    [layouts/expansion-panel
     {:label (r/as-element
               [:> Stack {:component "span" :direction "row" :align-items "center"
                          :sx {:column-gap 1}}
                [:span (tr :search/filters)]
                (when (<== [::subs/open-tab-filters-active?])
                  [filters-dot {:tr tr}])])
      :style {:width "100%"}
      :default-expanded false}
     (when (= :list result-view)
       [:> Box {:sx {:mb 2}}
        [bounding-box-filter {:tr tr}]])
     (case tab
       :sports-site [sports-site-filters props]
       :loi [loi-filters props])]))

(defn search-view [{:keys [tr on-result-click]}]
  (let [result-view (<== [::subs/shown-results-view])
        ;; Users who may see LOIs search them on a tab of their own. Everyone
        ;; else gets the sports-site search alone, as before.
        tabs? (<== [:lipas.ui.user.subs/can-view-lois?])
        tab (<== [::subs/active-tab])
        filter-size (if (= :list result-view) "small" "large")]

    [:> Stack
     {:flexGrow 1
      :direction "column"}

     (when (= result-view :table)
       [save-dialog])

     [link-dialog {:tr tr}]

     [:> Stack
      {:sx {:px 2
            :pb 1}
       :spacing 1
       :align-items "flex-start"
       :direction "column"}

      (when tabs?
        [:> Box {:sx {:width "100%" :pb 1.5}}
         [search-tabs {:tr tr}]])

      ;; Search input and button: full width like the list view; capped in
      ;; the wide table view so the field doesn't stretch across the screen.
      (if (= :list result-view)
        [search-input]
        [search-input {:max-width "800px"}])

      [filters-box {:tr tr
                    :size filter-size
                    :result-view result-view
                    :lois? tabs?}]

      (case tab
        :sports-site [sports-site-results-header {:tr tr}]
        :loi [loi-results-header {:tr tr}])

      (when tabs?
        [other-tab-hint {:tr tr}])]

     ;; Results
     (case tab
       :sports-site (if (= :list result-view)
                      [results-list {:on-result-click on-result-click}]
                      [results-table {:on-result-click on-result-click}])
       :loi [loi-results-list])]))
