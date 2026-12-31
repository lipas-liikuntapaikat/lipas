(ns lipas.ui.analysis.diversity.view
  (:require ["@mui/material/Button$default" :as Button]
            ["@mui/material/FormGroup$default" :as FormGroup]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Link$default" :as Link]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Tab$default" :as Tab]
            ["@mui/material/Table$default" :as Table]
            ["@mui/material/TableBody$default" :as TableBody]
            ["@mui/material/TableCell$default" :as TableCell]
            ["@mui/material/TableHead$default" :as TableHead]
            ["@mui/material/TableRow$default" :as TableRow]
            ["@mui/material/Tabs$default" :as Tabs]
            ;; Aliased (not `Tooltip`) because "recharts/es6/component/Tooltip"
            ;; below is also bound to `Tooltip` for the chart's hover content;
            ;; this one is MUI's Tooltip, used for plain hover-text wrappers.
            ["@mui/material/Tooltip$default" :as MuiTooltip]
            ["@mui/material/Typography$default" :as Typography]
            ["rc-slider$default" :as Slider]
            ["recharts/es6/cartesian/Bar" :refer [Bar]]
            ["recharts/es6/cartesian/CartesianGrid" :refer [CartesianGrid]]
            ["recharts/es6/cartesian/XAxis" :refer [XAxis]]
            ["recharts/es6/cartesian/YAxis" :refer [YAxis]]
            ["recharts/es6/chart/BarChart" :refer [BarChart]]
            ["recharts/es6/component/Cell" :refer [Cell]]
            ["recharts/es6/component/Legend" :refer [Legend]]
            ["recharts/es6/component/ResponsiveContainer" :refer [ResponsiveContainer]]
            ["recharts/es6/component/Tooltip" :refer [Tooltip]]
            [clojure.string :as str]
            [goog.color :as gcolor]
            [lipas.ui.analysis.diversity.events :as events]
            [lipas.ui.analysis.diversity.subs :as subs]
            [lipas.ui.charts :as charts]
            [lipas.ui.components.autocompletes :as autocompletes]
            [lipas.ui.components.checkboxes :as checkboxes]
            [lipas.ui.components.dialogs :as dialogs]
            [lipas.ui.components.layouts :as layouts]
            [lipas.ui.components.misc :as misc]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.components.tables :as tables]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.mui :as mui]
            [lipas.ui.utils :refer [<== ==>] :as utils]
            [reagent.core :as r]
            [reagent.hooks :as hooks]))

(def import-formats [".zip" ".kml" ".json" ".geojson"])
(def geom-type "Polygon")

(defn helper [{:keys [label tooltip]}]
  [:> MuiTooltip {:title tooltip}
   [:> Link
    {:style {:font-family "Lato" :font-size "0.9em" :margin "0.5em"}
     :underline "always"}
    label]])

(defn analysis-area-selector []
  (let [tr (<== [:lipas.ui.subs/translator])
        candidates (<== [::subs/analysis-candidates-table-rows])
        headers (<== [::subs/analysis-candidates-table-headers])
        loading? (<== [::subs/loading?])]

    [:> Grid {:container true :spacing 2}

     [:> Grid {:item true :xs 12}
      [layouts/expansion-panel {:label "Info"
                                :default-expanded false}
       [:> Paper
        {:style
         {:padding "1em" :background-color "#f5e642"}}
        [:> Typography {:variant "body1" :paragraph true}
         (tr :analysis/diversity-help1)]
        [:> Typography {:variant "body1" :paragraph true}
         (tr :analysis/diversity-help2)]
        [:> Typography {:variant "body1" :paragraph true}
         (tr :analysis/description3)]
        [:> Typography {:variant "body1" :paragraph true}
         (tr :analysis/diversity-help3)]]]]

     [:> Grid {:item true :xs 12}

      [layouts/expansion-panel {:label (tr :analysis/use-postal-code-areas)
                                :default-expanded true}
       [:> Grid {:container true}
        [:> Grid {:item true :xs 12}
         [selects/city-selector-single
          {:on-change #(==> [::events/fetch-postal-code-areas %])}]]]]

      [layouts/expansion-panel {:label (tr :analysis/import-own-areas)
                                :default-expanded false}
       [:<>
        [:> Grid {:item true :xs 12}
         [:> Typography {:variant "body2" :sx {:font-weight 600}}
          (str (tr :map.import/headline) " (polygon)")]]
        [:> Grid {:item true}
         [:input
          {:type "file"
           :accept (str/join "," import-formats)
           :on-change #(==> [::events/load-geoms-from-file
                             (-> % .-target .-files)
                             geom-type])}]]
        [:> Grid {:item true}
         [:> Typography {:display "inline"} (str (tr :help/headline) ":")]
         [helper {:label "Shapefile" :tooltip (tr :map.import/shapefile)}]
         [helper {:label "GeoJSON" :tooltip (tr :map.import/geoJSON)}]
         [helper {:label "KML" :tooltip (tr :map.import/kml)}]]]]

      (when (seq candidates)
        [:<>
         [:> Grid {:item true :xs 12 :style {:margin-top "0.5em"}}
          [:> Button {:on-click #(==> [::events/calc-all-diversity-indices])}
           [:> Icon {:style {:margin-right "0.25em"}} "refresh"]
           (tr :analysis/calculate-all)]]
         [tables/table-v2
          {:headers headers
           :items candidates
           :in-progress? loading?
           :action-icon "refresh"
           :action-label (tr :analysis/calculate-diversity)
           :on-select #(==> [::events/calc-diversity-indices %])
           #_#_:allow-editing? (constantly true)
           #_#_:multi-select? true}]])]]))

(defn seq-indexed [coll]
  (map-indexed vector coll))

(defn category-name-input [{:keys [value placeholder on-save]}]
  (r/with-let [local (r/atom value)]
    [text-fields/text-field
     {:full-width true
      :value @local
      :placeholder placeholder
      :on-change #(reset! local %)
      :on-blur #(on-save @local)}]))

(defn category-builder []
  (let [tr (<== [:lipas.ui.subs/translator])
        categories (<== [::subs/categories])]
    [:> Table
     [:> TableHead
      [:> TableRow
       [:> TableCell (tr :loi/category)]
       [:> TableCell (tr :type/sports-site-types)]]]
     (into [:> TableBody {:key (count categories)}]
           (for [[idx category] (seq-indexed categories)]
             [:> TableRow {}

              ;; Category name. Keyed by the name too: the input keeps its
              ;; own state, so it must remount when the name changes
              ;; underneath it (preset switch, language switch).
              [:> TableCell {:style {:width "40%"}}
               ^{:key (str idx "-" (:name category))}
               [category-name-input
                {:value (:name category)
                 :placeholder (tr :analysis/new-category)
                 :on-save #(==> [::events/set-category-name idx %])}]]

              ;; Types + delete
              [:> TableCell {:style {:width "60%"}}
               [:> Grid {:container true :align-items "center" :spacing 2}

                ;; Type selector
                [:> Grid {:item true :xs 8}
                 [selects/type-selector
                  {:value (:type-codes category)
                   :on-change #(==> [::events/set-category-type-codes idx %])}]]

                ;; Factor selector
                [:> Grid {:item true :xs 2}
                 [selects/select
                  {:label (tr :analysis/factor)
                   :items (map (fn [n] {:label n :value n}) [0 1 2 3 4 5])
                   :on-change #(==> [::events/set-category-factor idx %])
                   :value (:factor category)}]]

                ;; Delete category button
                [:> Grid {:item true :xs 2}
                 [:> MuiTooltip {:title (tr :analysis/delete-category)}
                  [:> IconButton
                   {:color "error"
                    :on-click #(==> [::events/delete-category idx])}
                   [:> Icon "delete"]]]]]]]))]))

(defn overlay-switches []
  (let [tr (<== [:lipas.ui.subs/translator])
        show-diversity-area? (<== [:lipas.ui.map.subs/overlay-visible? :diversity-area])
        show-diversity-grid? (<== [:lipas.ui.map.subs/overlay-visible? :diversity-grid])
        show-sports-sites? (<== [:lipas.ui.map.subs/overlay-visible? :vectors])]
    [:> Grid {:container true :style {:padding "1em"}}

     ;; Sports facilities
     [:> Grid {:item true}
      [checkboxes/switch
       {:label (tr :sport/headline)
        :value show-sports-sites?
        :on-change #(==> [:lipas.ui.map.events/set-overlay % :vectors])}]]

     ;; Diversity area
     [:> Grid {:item true}
      [checkboxes/switch
       {:label (tr :analysis/analysis-areas)
        :value show-diversity-area?
        :on-change #(==> [:lipas.ui.map.events/set-overlay % :diversity-area])}]]

     ;; Diversity grid
     [:> Grid {:item true}
      [checkboxes/switch
       {:label (tr :analysis/diversity-grid)
        :value show-diversity-grid?
        :on-change #(==> [:lipas.ui.map.events/set-overlay % :diversity-grid])}]]]))

(defn categories-settings []
  (let [tr (<== [:lipas.ui.subs/translator])
        selected-preset (<== [::subs/selected-category-preset])
        category-presets (<== [::subs/category-presets])
        summer-enabled? (<== [::subs/seasonality-enabled? "summer"])
        winter-enabled? (<== [::subs/seasonality-enabled? "winter"])
        all-year-enabled? (<== [::subs/seasonality-enabled? "all-year"])
        save-dialog-open? (<== [::subs/category-save-dialog-open?])
        new-preset-name (<== [::subs/new-preset-name])
        new-preset-name-valid? (<== [::subs/new-preset-name-valid?])]

    [:> Grid {:container true :spacing 1}

     ;; Helper text
     [:> Grid {:item true :xs 12 :style {:margin-bottom "0.5em"}}
      [:> Paper {:style {:padding "1em" :background-color "#f5e642"}}
       [:> Typography {:variant "body1" :paragraph false}
        (tr :analysis/categories-help)]]]

     ;; Preset category selector
     [:> Grid {:item true :xs 12 :md 12}
      [:> FormGroup {:style {:padding "0.5em" :margin-bottom "0.5em"}}
       [selects/select
        {:value selected-preset
         :on-change #(==> [::events/select-category-preset %])
         :label (tr :analysis/ready-classifications)
         :items category-presets}]]]

     ;; Seasonality switches
     [:> Grid {:item true :xs 12 :md 12}
      [:> Grid {:container true :style {:padding "0.5em"}}

       [:> Grid {:item true :xs 12}
        [:> Typography {:variant "caption"} (tr :analysis/constraints)]]

       ;; Summer season filter
       [:> Grid {:item true}
        [checkboxes/switch
         {:label (tr :analysis/in-use-summer)
          :value summer-enabled?
          :on-change #(==> [::events/toggle-seasonality "summer" %])}]]

       ;; Winter season filter
       [:> Grid {:item true}
        [checkboxes/switch
         {:label (tr :analysis/in-use-winter)
          :value winter-enabled?
          :on-change #(==> [::events/toggle-seasonality "winter" %])}]]

       ;; All-year filter
       [:> Grid {:item true}
        [checkboxes/switch
         {:label (tr :analysis/in-use-year-round)
          :value all-year-enabled?
          :on-change #(==> [::events/toggle-seasonality "all-year" %])}]]]]

     ;; Add new category button
     [:> Grid {:item true :xs 12}

      [:> Grid {:container true :align-items "center"}

       [:> Grid {:item true :xs 12 :md 4 :style {:text-align "center"}}
        [:> Button
         {:variant "text"
          :on-click #(==> [::events/add-new-category])}
         (tr :analysis/new-category)]]

       ;; Reset default categories button
       [:> Grid {:item true :xs 12 :md 4 :style {:text-align "center"}}
        [:> Button
         {:variant "text"
          :on-click (fn [_]
                      (==> [:lipas.ui.events/confirm
                            (tr :analysis/confirm-restore-defaults)
                            #(==> [::events/select-category-preset :default])
                            #()]))}
         (tr :analysis/restore-default-categories)]]

       [dialogs/dialog {:open? save-dialog-open?
                        :title (tr :analysis/save-categorization)
                        :on-close #(==> [::events/toggle-category-save-dialog])
                        :cancel-label (tr :actions/cancel)
                        :save-label (tr :actions/save)
                        :on-save #(==> [::events/save-category-preset new-preset-name])
                        :save-enabled? new-preset-name-valid?}
        [text-fields/text-field {:full-width true
                                 :label (tr :analysis/categorization-name)
                                 :value new-preset-name
                                 :on-change #(==> [::events/set-new-preset-name %])}]]

       ;; Save category preset button
       [:> Grid {:item true :xs 12 :md 4 :style {:text-align "center"}}
        [:> Button
         {:variant "text"
          :on-click #(==> [::events/toggle-category-save-dialog])}
         (tr :analysis/save-categories)]]]]

     ;; Category builder
     [:> Grid {:item true :xs 12 :style {:margin-top "2em"}}
      [category-builder]]]))

(defn distance-settings []
  (let [tr (<== [:lipas.ui.subs/translator])
        max-distance-m (<== [::subs/max-distance-m])]
    [:> Grid {:container true :spacing 2}

     ;; Helper text
     [:> Grid {:item true :xs 12 :style {:margin-bottom "1em"}}
      [:> Paper {:style {:padding "1em" :background-color "#f5e642"}}
       [:> Typography {:variant "body1" :paragraph false}
        (tr :analysis/diversity-help3)]]]

     ;; Distance zones selector
     [:> Grid {:item true :xs 12 :style {:margin-top "1em"
                                         :margin-left "1em"
                                         :margin-right "1em"
                                         :margin-bottom "5em"}}

      (let [min 500 max 1500 step 100]
        ;; TODO: Juho later, could use MUI slider
        [:> Slider
         {:min min
          :max max
          :step step
          :value max-distance-m
          :dots true
          :marks (into {}
                       (map (juxt identity #(str % "m")))
                       (range min (+ max step) step))
          :style {:font-family "Lato, sans-serif"}
          :on-change #(==> [::events/set-max-distance-m %])}])]]))

(defn settings []
  (let [tr (<== [:lipas.ui.subs/translator])]
    [:<>

     [:> Grid {:container true}

      ;; What's visible on map
      [:> Grid {:item true :xs 12}
       [layouts/expansion-panel
        {:label (tr :analysis/settings-map)
         :default-expanded false}
        [overlay-switches]]]

      ;; Categories
      [:> Grid {:item true :xs 12}
       [layouts/expansion-panel
        {:label (tr :analysis/categories)
         :default-expanded false}
        [categories-settings]]]

      ;; Distances
      [:> Grid {:item true :xs 12}
       [layouts/expansion-panel
        {:label (tr :analysis/distance)
         :default-expanded false}
        [distance-settings]]]]]))

(defn export []
  (let [tr (<== [:lipas.ui.subs/translator])
        fmt (<== [::subs/selected-export-format])]
    [:> Grid {:container true :spacing 2}

     ;; Format selector
     [:> Grid {:item true :xs 12}
      [selects/select
       {:label (tr :analysis/format)
        :items [{:label "Excel" :value "excel"}
                {:label "JSON" :value "geojson"}]
        :on-change #(==> [::events/select-export-format %])
        :value fmt}]]

     ;; Export aggregate results
     [:> Grid {:item true :xs 12}

      [:> Button
       {:on-click #(==> [::events/export-aggs fmt])}
       (tr :analysis/download-areas)]]

     ;; Export grid
     [:> Grid {:item true :xs 12}
      [:> Button
       {:on-click #(==> [::events/export-grid fmt])}
       (tr :analysis/download-grid)]]

     ;; Export categories
     [:> Grid {:item true :xs 12}
      [:> Button
       {:on-click #(==> [::events/export-categories fmt])}
       (tr :analysis/download-categories)]]

     ;; Export settings
     [:> Grid {:item true :xs 12}
      [:> Button
       {:on-click #(==> [::events/export-settings fmt])}
       (tr :analysis/download-parameters)]]]))

(def diversity-base-color "#9D191A")

(def diversity-colors
  (into {}
        (for [n (range 30)]
          [(- (dec 30) n)
           (-> diversity-base-color
               gcolor/hexToRgb
               (gcolor/lighten (/ n 40))
               gcolor/rgbArrayToHex)])))

(def population-base-color "#006190")

(comment
  (->> diversity-colors
       (sort-by first)))

(defn grid-chart []
  (let [tr (<== [:lipas.ui.subs/translator])
        chart-data (<== [::subs/grid-chart-data])
        labels {:population (tr :analysis/population-chart)
                :diversity-idx (tr :analysis/diversity-index-chart)}]
    [:> ResponsiveContainer {:width "100%" :height 300}
     (into
       [:> BarChart
        {:data chart-data
         :layout "horizontal"
         #_#_:on-click #(println %)
         :margin {:bottom 20 :left 20}}
        [:> CartesianGrid]
        [:> Tooltip
         {:content
          (fn [props]
            (charts/labeled-tooltip labels :label :hide-header identity props))}]
        [:> XAxis
         {:dataKey "diversity-idx"
          :type "number"
          :allowDecimals false
          :label (merge {:value (:diversity-idx labels) :position "bottom"}
                        charts/font-styles)
          :tick charts/font-styles
          :tickCount 10
          :domain #js ["dataMin" "dataMax"]
          :padding #js {:left 16 :right 16}}]

        [:> YAxis
         {:tick charts/font-styles
          :label (merge {:value (:population labels) :angle -90 :position "left"}
                        charts/font-styles)}]
        (into
          [:> Bar {:dataKey "population" :fill "#9D191A"}]
          (for [diversity-idx (->> chart-data (map :diversity-idx))]
            [:> Cell {:fill (diversity-colors diversity-idx)}]))])]))

(defn area-chart []
  (let [tr (<== [:lipas.ui.subs/translator])
        chart-data (<== [::subs/area-chart-data])
        labels {:population (tr :analysis/total-population-chart)
                :diversity-idx (tr :analysis/diversity-index-chart)
                :pwm (tr :analysis/population-weighted-diversity-chart)
                :anonymized-count (tr :general/age-anonymized)
                :population-age-0-14 (str "0-14" (tr :duration/years-short))
                :population-age-15-64 (str "15-64" (tr :duration/years-short))
                :population-age-65- (str "65" (tr :duration/years-short) "-")
                :name (tr :analysis/name-chart)}]

    [:> ResponsiveContainer
     {:width "100%"
      :height (+ 100 (* 50 (count chart-data)))}
     [:> BarChart
      {:data chart-data
       :layout "vertical"
       #_#_:on-click #(println %)
       :margin {:top 20 :bottom 20 :left 120}}
      [:> CartesianGrid]

      [:> Tooltip
       {:content (fn [^js props]
                   (charts/labeled-tooltip labels :label :hide-header identity props))}]

      [:> Legend
       {:verticalAlign "top"
        :content (fn [^js props]
                   #_(charts/legend labels props)
                   (let [payload (.-payload props)]
                     (r/as-element
                       (->> payload
                            (map
                              (fn [^js obj]
                                {:label (or (labels (.-value obj))
                                            (labels (keyword (.-value obj))))
                                 :color (.-color obj)
                                 :type (.-type obj)}))
                            (sort-by :label)
                            (map
                              (fn [{:keys [label color type]}]
                                [:> Grid {:item true}
                                 [misc/icon-text3
                                  {:icon (charts/legend-icons type)
                                   :icon-color color
                                   :text label}]]))
                            (into
                              [:> Grid
                               {:container true
                                :style {:margin-bottom "1.5em"}
                                :justify-content "center"}])))))}]

      ;; Area names on y-axis
      [:> YAxis
       {:dataKey "name"
        :type "category"
        :tick charts/font-styles}]

      ;; 1st x-axis for population bars
      [:> XAxis
       {:xAxisId "population"
        :orientation "top"
        :label (merge {:value (:population labels) :position "top"}
                      charts/font-styles)
        :type "number"
        :dataKey "population"
        :tick charts/font-styles
        :padding #js {:left 16
                      :right 16}}]

      [:> Bar
       {:xAxisId "population"
        :dataKey "population-age-0-14"
        :stackId "population"
        :fill (:age-0-14 charts/age-groups)}]
      [:> Bar
       {:xAxisId "population"
        :dataKey "population-age-15-64"
        :stackId "population"
        :fill (:age-15-64 charts/age-groups)}]
      [:> Bar
       {:xAxisId "population"
        :dataKey "population-age-65-"
        :stackId "population"
        :fill (:age-65- charts/age-groups)}]
      [:> Bar
       {:xAxisId "population"
        :dataKey "anonymized-count"
        :stackId "population"
        :fill mui/gray1}]

      ;; 2nd x-axis for population weighted mean diversity bars
      [:> XAxis
       {:xAxisId "pwm"
        :orientation "bottom"
        :label (merge {:value (:pwm labels) :position "bottom"}
                      charts/font-styles)
        :type "number"
        :dataKey "pwm"
        :tick charts/font-styles
        :padding #js {:left 16
                      :right 16}}]

      (into
        [:> Bar {:xAxisId "pwm" :dataKey "pwm" :fill (get diversity-colors 8)}]
        (for [diversity-idx (->> chart-data (map (comp js/Math.round :pwm)))]
          [:> Cell {:fill (get diversity-colors diversity-idx)}]))]]))

(defn areas-selector []
  (let [tr (<== [:lipas.ui.subs/translator])
        result-areas (<== [::subs/result-area-options])
        selected-areas (<== [::subs/selected-result-areas])]
    [autocompletes/autocomplete
     {:on-change #(==> [::events/select-analysis-chart-areas %])
      :multi? true
      :label (tr :analysis/select-areas)
      :items result-areas
      :value selected-areas}]))

(defn results []
  (let [tr (<== [:lipas.ui.subs/translator])
        selected-chart-tab (<== [::subs/selected-analysis-chart-tab])]
    [:<>
     [layouts/expansion-panel
      {:label (tr :analysis/graphs)
       :default-expanded true}
      [:> Grid {:container true :spacing 2}
       [:> Grid {:item true :xs 12}
        [areas-selector]]
       [:> Grid {:item true :xs 12}
        [:> Tabs
         {:size "small"
          :value selected-chart-tab
          :on-change #(==> [::events/select-analysis-chart-tab %2])
          :indicator-color "secondary"
          :text-color "inherit"}
         [:> Tab {:label (tr :analysis/by-areas) :value "area"}]
         [:> Tab {:label (tr :analysis/by-grid) :value "grid"}]]]
       [:> Grid {:item true :xs 12}
        (when (= "area" selected-chart-tab)
          [area-chart])
        (when (= "grid" selected-chart-tab)
          [grid-chart])]]]
     [layouts/expansion-panel
      {:label (tr :actions/load-as-file)
       :default-expanded false}
      [export]]]))

(r/defc category-names-localizer
  "Keeps built-in category names in the UI language: the defaults start
  out Finnish, and the language can change while the tool is open. Lives
  here because the names must be right before any calculation, which is
  only possible while this view is mounted."
  []
  (let [locale (<== [:lipas.ui.subs/locale])
        stale? (<== [::subs/categories-need-localizing?])]
    (hooks/use-effect
      (fn []
        (when stale?
          (==> [::events/localize-categories])))
      [stale? locale])
    nil))

(defn view []
  (let [tr (<== [:lipas.ui.subs/translator])
        selected-tab (<== [::subs/selected-analysis-tab])
        any-analysis-done? (<== [::subs/any-analysis-done?])]

    [:> Grid {:container true :spacing 2}

     [category-names-localizer]

     #_[:> Grid {:item true :xs 12}
        [overlay-switches]]

     [:> Grid {:item true :xs 12}
      [:> Tabs {:value selected-tab
                :on-change #(==> [::events/select-analysis-tab %2])
                :variant "fullWidth"
                :centered true
                :indicator-color "secondary"
                :text-color "secondary"}
       [:> Tab {:label (tr :analysis/analysis-areas) :value "analysis-area"}]
       [:> Tab {:label (tr :analysis/results) :value "results"}]
       [:> Tab {:label (tr :analysis/settings) :value "settings"}]]]

     [:> Grid {:item true :xs 12}
      (when (= selected-tab "analysis-area")
        [analysis-area-selector])

      (when (= selected-tab "settings")
        [settings])

      (when (= selected-tab "results")
        (if any-analysis-done?
          [results]
          [:> Typography (tr :analysis/no-analyses-done)]))]
     [:> Grid {:item true :xs 12 :style {:height "3em"}}]]))

(comment
  (==> [::events/toggle-category-save-dialog]))
