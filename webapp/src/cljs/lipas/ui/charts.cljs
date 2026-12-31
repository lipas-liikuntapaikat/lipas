(ns lipas.ui.charts
  (:require ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Table$default" :as Table]
            ["@mui/material/TableBody$default" :as TableBody]
            ["@mui/material/TableCell$default" :as TableCell]
            ["@mui/material/TableRow$default" :as TableRow]
            ["@mui/material/Typography$default" :as Typography]
            ["recharts/es6/cartesian/Area" :refer [Area]]
            ["recharts/es6/cartesian/Bar" :refer [Bar]]
            ["recharts/es6/cartesian/CartesianGrid" :refer [CartesianGrid]]
            ["recharts/es6/cartesian/Line" :refer [Line]]
            ["recharts/es6/cartesian/XAxis" :refer [XAxis]]
            ["recharts/es6/cartesian/YAxis" :refer [YAxis]]
            ["recharts/es6/chart/AreaChart" :refer [AreaChart]]
            ["recharts/es6/chart/BarChart" :refer [BarChart]]
            ["recharts/es6/chart/ComposedChart" :refer [ComposedChart]]
            ["recharts/es6/chart/PieChart" :refer [PieChart]]
            ["recharts/es6/component/Cell" :refer [Cell]]
            ["recharts/es6/component/LabelList" :refer [LabelList]]
            ["recharts/es6/component/Legend" :refer [Legend]]
            ["recharts/es6/component/ResponsiveContainer" :refer [ResponsiveContainer]]
            ["recharts/es6/component/Tooltip" :refer [Tooltip]]
            ["recharts/es6/polar/Pie" :refer [Pie]]
            [clojure.set :refer [map-invert rename-keys]]
            [clojure.string :as str]
            [goog.string :as gstring]
            [lipas.ui.components.misc :as misc]
            [lipas.ui.mui :as mui]
            [lipas.ui.utils :as utils]
            [reagent.core :as r]))

;; Tip: enable rainbow-mode in emacs.

(def colors
  {;; Energy

   :energy-mwh       "orange"
   :electricity-mwh  "#efc700"
   :heat-mwh         "#ff503c"
   :water-m3         "#0a9bff"
   :total-count      "#3367d6"
   :spectators-count "#72a4f7"

   ;; City finance
   :investments          "#1e6ed6"
   :operating-expenses   "#ff6f0f"
   :operating-incomes    "#3ba12f"
   :subsidies            "#8ddd21"
   :net-costs            "#d51a0d"
   :operational-expenses "#ff6f0f"
   :operational-income   "#3ba12f"
   :surplus              "#efc700"
   :deficit              "#ff503c"

   ;;; Age structure

   ;; Owners
   "other"                  "#7c5235"
   "registered-association" "#3ba12f"
   "state"                  "#8ddd21"
   "city"                   "orange"
   "city-main-owner"        "#efc700"
   "municipal-consortium"   "#bf682b"
   "company-ltd"            "#0a9bff"
   "foundation"             "#8E44AD"
   "unknown"                mui/gray1

   ;; Admins
   "city-sports"             "orange"
   "city-education"          "#efc700"
   "city-technical-services" "#ff503c"
   "city-other"              "#d51a0d"
   "private-association"     "#3ba12f"
   "private-company"         "#0a9bff"
   "private-foundation"      "#8E44AD"

   ;; Elevation
   :elevation-m "#bf682b"})

(def font-styles
  {:font-family "lato"})

(def font-styles-bold
  (merge font-styles
         {:font-weight "bold"}))

(def tooltip-styles
  {:itemStyle  font-styles-bold
   :labelStyle font-styles-bold})

(defn parse-number [s]
  (when (string? s)
    (js/Number.parseFloat (str/replace s #"[^\d\.]" ""))))

(defn energy-chart
  [{:keys [data energy energy-label]}]
  (let [data (map #(rename-keys % {energy energy-label}) data)]
    [:> ResponsiveContainer {:width "100%" :height 300}
     [:> BarChart {:data data}
      [:> CartesianGrid]
      [:> Legend {:wrapperStyle font-styles}]
      [:> Tooltip tooltip-styles]
      [:> YAxis {:tick font-styles}]
      [:> XAxis {:dataKey :name :label false :tick false}]
      [:> Bar {:dataKey energy-label :label false :fill (get colors energy)}]]]))

(defn monthly-chart
  [{:keys [data labels]}]
  (let [data-keys (vals (select-keys labels [:electricity-mwh
                                             :heat-mwh
                                             :cold-mwh
                                             :water-m3
                                             :total-count
                                             :spectators-count]))
        lookup    (map-invert labels)
        data      (->> data
                       (map #(rename-keys % labels))
                       (map #(update % :month labels)))]
    [:> ResponsiveContainer {:width "100%" :height 300}
     (into
       [:> BarChart {:data data}
        [:> Legend {:wrapperStyle font-styles}]
        [:> Tooltip tooltip-styles]
        [:> YAxis {:tick font-styles}]
        [:> XAxis {:dataKey :month :tick font-styles}]]
       (for [k data-keys]
         (when (some #(get % k) data)
           [:> Bar {:dataKey k :label false :fill (get colors (get lookup k))}])))]))

(defn yearly-chart
  [{:keys [data labels on-click]}]
  (let [data-keys (vals (select-keys labels [:electricity-mwh
                                             :heat-mwh
                                             :cold-mwh
                                             :water-m3
                                             :total-count
                                             :spectators-count]))
        lookup    (map-invert labels)
        data      (->> data (map #(rename-keys % labels)))]
    [:> ResponsiveContainer {:width "100%" :height 300}
     (into
       [:> BarChart {:data data :on-click on-click}
        [:> Legend {:wrapperStyle font-styles}]
        [:> Tooltip tooltip-styles]
        [:> YAxis {:tick font-styles}]
        [:> XAxis {:dataKey :year :tick font-styles}]]
       (for [k data-keys]
         (when (some #(get % k) data)
           [:> Bar {:dataKey k :label false :fill (get colors (get lookup k))}])))]))

(defn energy-totals-gauge
  [{:keys [data energy-type]}]
  [:> ResponsiveContainer {:width "100%" :height 150}
   [:> PieChart {:data data}
    [:> Pie
     {:startAngle  180
      :endAngle    0
      :data        data
      :cy          110
      :outerRadius 100
      :dataKey     :value}
     [:> Cell {:fill (colors energy-type)}]
     [:> Cell] {:fill mui/gray1}]
    [:> Legend
     {:wrapperStyle font-styles}]]])

(def legend-icons
  {"rect" "label"
   "line" "show_chart"})

(defn legend
  ([labels props]
   (legend labels :label props))
  ([labels sort-fn props]
   (let [payload (aget props "payload")]
     (r/as-element
       (->> payload
            (map
              (fn [obj]
                {:label (or (labels (aget obj "value"))
                            (labels (keyword (aget obj "value"))))
                 :color (aget obj "color")
                 :type  (aget obj "type")}))
            (sort-by sort-fn)
            (map
              (fn [{:keys [label color type]}]
                [:> Grid {:item true}
                 [misc/icon-text2
                  {:icon (legend-icons type) :icon-color color :text label}]]))
            (into
              [:> Grid {:container true :justify-content "center"}]))))))

(defn tooltip
  "`payload-fn` should return a map with
  keys :label :value (:icon :color)."
  ([payload-fn labels ^js props]
   (tooltip payload-fn labels :label false props))
  ([payload-fn labels sort-fn ^js props]
   (tooltip payload-fn labels sort-fn false props))
  ([payload-fn _labels sort-fn hide-header? ^js props]
   (let [label   (aget props "label")
         payload (aget props "payload")]
     ;; recharts 3.x renders custom Tooltip content with an empty payload
     ;; while the tooltip is inactive (initial mount included). Render
     ;; nothing then, or every payload-fn doing (-> payload first (aget ...))
     ;; crashes the whole view.
     (when (seq payload)
       (r/as-element
         [:> Paper {:style {:padding "1em"}}

        ;; Tooltip header
          (when-not hide-header?
            [:> Typography
             {:variant "body2" :align "center" :style {:font-weight 600 :margin-bottom "0.25em"}}
             label])

        ;; Content table
          [:> Table {:style {:width "350"} :padding "normal" :size "small"}
           (->> payload
                payload-fn
                (sort-by sort-fn)
                (map
                  (fn [{:keys [label value icon color]}]
                    [:> TableRow #_{:style {:height "24px"}}
                     (when icon
                       [:> TableCell {:padding "none"}
                        [:> Icon {:style {:color color}}
                         icon]])
                     [:> TableCell
                      [:> Typography {:variant "caption"}
                       label]]
                     [:> TableCell
                      [:> Typography {:variant "caption"}
                       value]]]))
                (into [:> TableBody]))]])))))

(defn- get-population [payload]
  (when (> (count payload) 0)
    (aget payload 0 "payload" "population")))

(defn finance-tooltip [labels props]
  (let [payload-fn (fn [payload]
                     (let [population (get-population payload)]
                       (conj
                         (->> payload
                              (map
                                (fn [^js obj]
                                  {:color (aget obj "color")
                                   :value (utils/round-safe (aget obj "value"))
                                   :icon  (if (aget obj "stroke")
                                            (legend-icons "line")
                                            (legend-icons "rect"))
                                   :label (labels (keyword (aget obj "name")))})))
                         {:color "white"
                          :icon  "__dummy__"
                          :value population
                          :label (:population labels)})))]
    (tooltip payload-fn labels props)))

(defn city-finance-chart
  [{:keys [data metrics labels on-click]}]
  [:> ResponsiveContainer {:width "100%" :height 500}
   (-> [:> ComposedChart {:data data :on-click on-click}
        [:> Legend {:content (fn [^js props] (legend labels props))}]
        [:> Tooltip {:content (fn [^js props] (finance-tooltip labels props))}]
        [:> YAxis {:tick font-styles}]
        [:> XAxis {:dataKey :year :tick font-styles}]]
       (into
         (for [m    metrics
               :let [k (keyword m)]]
           [:> Bar {:dataKey k :label false :fill (get colors k)}]))
       (into
         (for [m    metrics
               :let [k1 (keyword m)
                     k2 (keyword (str m "-avg"))]]
           [:> Line
            {:type    "monotone"
             :dataKey k2
             :stroke  (get colors k1)}])))])

(defn age-structure-tooltip [labels props]
  (let [payload-fn (fn [payload]
                     (->> payload
                          (map
                            (fn [obj]
                              {:label (labels (aget obj "name"))
                               :color (aget obj "fill")
                               :icon  "label"
                               :value (aget obj "value")}))))]
    (tooltip payload-fn labels props)))

(defn age-structure-chart
  [{:keys [data labels]}]
  [:> ResponsiveContainer {:width "100%" :height 300}
   (into
     [:> BarChart {:data data}
      [:> Legend {:content (fn [^js props] (legend labels props))}]
      [:> Tooltip {:content (fn [^js props] (age-structure-tooltip labels props))}]
      [:> YAxis
       {:tick font-styles
        :label
        {:value    (:y-axis labels)
         :angle    -90
         :offset   10
         :position "insideBottomLeft"}}]
      [:> XAxis {:dataKey :construction-year :tick font-styles}]]
     (for [k (->> data (mapcat keys) set (remove #(= :construction-year %)) sort)]
       [:> Bar
        {:stackId "a"
         :dataKey k
         :label   false
         :fill    (get colors k)}]))])

(def ugly-keys
  #{:length-km-pc :length-km-avg :sites-count-p1000c :area-m2-pc :area-m2-avg})

(defn- tooltip-flip-props
  "Recharts pins a tooltip that is taller than the chart to the chart top,
  letting it spill below the chart and grow the document on every hover.
  The appearing/disappearing scrollbar re-layouts the page and makes the
  tooltip flicker on browsers with classic scrollbars. When the chart may
  be too short to contain the tooltip (~600px for the tallest tooltips),
  open the tooltip upwards instead."
  [chart-height]
  (when (< chart-height 600)
    {:allowEscapeViewBox {:x false :y true}
     :reverseDirection   {:x false :y true}}))

(defn sports-stats-tooltip [labels props]
  (let [->formatter (fn [k] (if (ugly-keys k) utils/round-safe identity))
        payload-fn  (fn [payload]
                      (let [entry (-> payload
                                      first
                                      (aget "payload")
                                      (js->clj :keywordize-keys true))]
                        (->> entry
                             (reduce
                               (fn [res [k v]]
                                 (if-let [label (labels k)]
                                   (conj res {:label label
                                              :value ((->formatter k) v)})
                                   res))
                               []))))]
    (tooltip payload-fn labels props)))

(defn- on-item-click
  "Chart onClick that calls `on-click` with the clicked item of `data`.
  Recharts 3 click events carry only the active index, not the clicked
  data (`activePayload` is gone since v3)."
  [on-click data]
  (when on-click
    (fn [^js state]
      (when-let [idx (some-> state .-activeIndex)]
        (when-let [item (nth data (js/parseInt idx) nil)]
          (on-click item))))))

(defn sports-stats-chart
  [{:keys [data labels metric grouping on-click]}]
  (let [margin     {:top 5 :right 100 :bottom 5 :left 10}
        y-axis-key (case grouping
                     "location.city.city-code"          :city-name
                     "search-meta.location.province.id" :province-name
                     "search-meta.location.avi-area.id" :avi-name
                     "type.type-code"                   :type-name)
        precision (if (= metric "length-km-pc") 8 2)
        formatter (when (ugly-keys (keyword metric)) #(utils/round-safe % precision))
        height    (+ 60 (* 30 (count data)))
        tooltip-props (merge {:content (fn [^js props] (sports-stats-tooltip labels props))}
                             (tooltip-flip-props height))]
    [:> ResponsiveContainer
     {:width "100%"
      :height height}
     [:> BarChart
      {:data     data
       :layout   "vertical"
       :margin   margin
       :on-click (on-item-click on-click data)}
      [:> Legend {:content (fn [^js props] (legend labels props))}]
      [:> Tooltip tooltip-props]
      [:> XAxis {:tick font-styles :type "number"}]
      ;; interval 0: with only a few bars (e.g. two provinces) recharts
      ;; would otherwise hide some of the category labels. Long names
      ;; ("Länsi- ja Sisä-Suomen AVI") need the width to not overlap.
      [:> YAxis {:dataKey y-axis-key :type "category" :tick font-styles
                 :interval 0 :width 150}]
      [:> Bar {:dataKey (keyword metric) :fill "orange"}
       [:> LabelList {:position "right" :formatter formatter}]]]]))

(defn angled-tick [props]
  (let [x       (aget props "x")
        y       (aget props "y")
        payload (aget props "payload")]
    (r/as-element
      [:g {:transform (gstring/format "translate(%d,%d)" x y)}
       [:text
        {:x 0 :y 0 :dy 16 :textAnchor "end" :transform "rotate(-45)"
         :font-family "Lato"}
        (aget payload "value")]])))

(defn finance-chart
  [{:keys [data metrics labels on-click]}]
  (let [x-interval (if (> (count data) 50) 5 0)]
    [:> ResponsiveContainer {:width "100%" :height 500}
     (->
       [:> ComposedChart {:data data :on-click (on-item-click on-click data) :margin {:bottom 135}}
        [:> Legend {:content (fn [^js props] (legend labels props)) :verticalAlign "top"}]
        [:> Tooltip {:content (fn [^js props] (finance-tooltip labels props))}]
        [:> YAxis {:tick font-styles}]
        [:> XAxis {:dataKey :region :tick angled-tick :interval x-interval}]]
       (into
         (for [metric metrics]
           [:> Bar
            {:dataKey metric :label false :fill (get colors (keyword metric))}])))]))

(defn finance-ranking-chart
  [{:keys [data labels metric]}]
  (let [margin     {:top 5 :right 100 :bottom 5 :left 100}
        y-axis-key :region
        height     (+ 60 (* 48 (count data)))]
    [:> ResponsiveContainer {:width "100%" :height height}
     [:> BarChart {:data data :layout "vertical" :margin margin}
      [:> Legend {:content (fn [^js props] (legend labels props))}]
      [:> Tooltip (merge {:content (fn [^js props] (finance-tooltip labels props))}
                         (tooltip-flip-props height))]
      [:> XAxis {:tick font-styles :type "number"}]
      [:> YAxis {:dataKey y-axis-key :type "category" :tick font-styles}]
      [:> Bar {:dataKey (keyword metric) :fill (get colors (keyword metric))}
       [:> LabelList {:position "right"}]]]]))

(defn labeled-tooltip
  ([labels ^js props]
   (labeled-tooltip labels :label false identity props))
  ([labels sort-fn ^js props]
   (labeled-tooltip labels sort-fn false identity props))
  ([labels sort-fn hide-header? value-fn ^js props]
   (let [payload-fn (fn [^js payload]
                      (let [entry (-> payload
                                      first
                                      (aget "payload")
                                      (js->clj :keywordize-keys true))]
                        (->> entry
                             (reduce
                               (fn [res [k v]]
                                 (if-let [label (labels k)]
                                   (conj res {:label label :value (if (nil? v)
                                                                    "<10"
                                                                    (value-fn v))})
                                   res))
                               []))))]
     (tooltip payload-fn labels sort-fn hide-header? props))))

(def subsidies-tooltip labeled-tooltip)

(defn subsidies-chart
  [{:keys [data labels on-click]}]
  [:> ResponsiveContainer {:width "100%" :height 500}
   [:> BarChart {:data data :on-click (on-item-click on-click data)}
    [:> Legend {:content (fn [^js props] (legend labels props))}]
    [:> Tooltip {:content (fn [^js props] (labeled-tooltip labels props))}]
    [:> YAxis {:tick font-styles :data-key :amount}]
    [:> XAxis {:dataKey :group :tick font-styles}]
    [:> Bar {:dataKey :amount :label false :fill "#0a9bff"}]]])

(defn subsidies-ranking-chart
  [{:keys [data labels on-click]}]
  (let [margin     {:top 5 :right 100 :bottom 5 :left 100}
        y-axis-key :group
        height     (+ 60 (* 48 (count data)))]
    [:> ResponsiveContainer {:width "100%" :height height}
     [:> BarChart {:data data :layout "vertical" :margin margin :on-click (on-item-click on-click data)}
      [:> Legend {:content (fn [^js props] (legend labels props))}]
      [:> Tooltip (merge {:content (fn [^js props] (labeled-tooltip labels props))}
                         (tooltip-flip-props height))]
      [:> XAxis {:tick font-styles :type "number"}]
      [:> YAxis {:dataKey y-axis-key :type "category" :tick font-styles}]
      [:> Bar {:dataKey :amount :fill "#0a9bff"}
       [:> LabelList {:position "right"}]]]]))

(def zone-colors
  {:zone1 "#008000"
   :zone2 "#2db92d"
   :zone3 "#73e600"
   :zone4 "#aaaaaa"})

(def age-groups
  {:age-0-14  "#006190"
   :age-15-64 "#5b8caa"
   :age-65-   "#9cb7c5"
   :anonymized mui/gray1})

(def school-types
  {:vaka        "#006190"
   :peruskoulut "#457da1"
   :lukiot      "#9cb7c5"
   :perus+lukio "#709ab3"
   :erityis     "#c8d4d9"})

#_(defn population-bar-chart
    [{:keys [data labels on-click]}]
    [:> ResponsiveContainer {:width "100%" :height 300}
     (into
       [:> BarChart {:data data :layout "horizontal" :on-click on-click}
        [:> Legend {:content (fn [^js props] (legend labels props))}]
        [:> Tooltip {:content (fn [^js props] (subsidies-tooltip labels props))}]
        [:> XAxis {:dataKey "group" :tick font-styles :type "category"}]
        [:> YAxis {:tick font-styles}]]
       (for [zone [:zone1 :zone2 :zone3 :zone4]]
         [:> Bar {:dataKey zone :stackId "a" :fill (zone-colors zone)}]))])

#_(defn fixed-tick [props]
    (let [x       (aget props "x")
          y       (aget props "y")
          payload (aget props "payload")
          v       (aget payload "value")]
      (r/as-element
        [:g {:transform (gstring/format "translate(%d,%d)" x y)}
         [:text
          {:x 0 :y 0 :dy 20 :textAnchor "middle" :font-family "Lato"
           :style {::font-weight "normal" :fill "rgb(102, 102, 102)"}}
          (subs v 2)]])))

(defn population-area-chart
  [{:keys [data labels on-click]}]
  [:> ResponsiveContainer {:width "100%" :height 300}
   (into
     [:> AreaChart {:data data :layout "horizontal" :on-click on-click}
      [:> Legend {:content (fn [^js props] (legend labels props))}]
      [:> Tooltip {:content (fn [^js props] (subsidies-tooltip labels props))}]
      [:> XAxis {:dataKey "zone" :tick true :type "category"}]
      [:> YAxis {:tick font-styles}]]
     (for [k [:age-0-14 :age-15-64 :age-65- :anonymized]]
       [:> Area
        {:dataKey k :stackId "a" :fill (age-groups k) :stroke (age-groups k)}]))])

(defn sports-sites-bar-chart
  [{:keys [data labels on-click zones zone-colors]}]
  [:> ResponsiveContainer {:width "100%" :height 300}
   (into
     [:> BarChart {:data data :layout "horizontal" :on-click on-click}
      [:> Legend {:content (fn [^js props] (legend labels (comp parse-number :label) props))}]
      [:> Tooltip {:content (fn [^js props] (subsidies-tooltip labels parse-number props))}]
      [:> XAxis {:dataKey "type" :tick font-styles :type "category"}]
      [:> YAxis {:tick font-styles}]]
     (for [zone (->> zones (map :id) sort)]
       [:> Bar {:dataKey zone :stackId "a" :fill (zone-colors zone)}]))])

#_(defn sports-sites-area-chart
    [{:keys [data labels on-click]}]
    [:> ResponsiveContainer {:width "100%" :height 300}
     (into
       [:> AreaChart {:data data :layout "horizontal" :on-click on-click}
        [:> Legend {:content (fn [^js props] (legend labels props))}]
        [:> Tooltip {:content (fn [^js props] (partial subsidies-tooltip labels props))}]
        [:> XAxis {:dataKey "zone" :tick true :type "category"}]
        [:> YAxis {:dataKey "count" :tick font-styles}]]
       (for [type (->> data (map :type))]
         [:> Bar {:dataKey type :stackId "a"}]))])

#_(defn schools-bar-chart
    [{:keys [data labels on-click]}]
    [:> ResponsiveContainer {:width "100%" :height 300}
     (into
       [:> BarChart {:data data :layout "horizontal" :on-click on-click}
        [:> Legend {:content (fn [^js props] (legend labels props))}]
        [:> Tooltip {:content (fn [^js props] (subsidies-tooltip labels props))}]
        [:> XAxis {:dataKey "type" :tick font-styles :type "category"}]
        [:> YAxis {:tick font-styles}]]
       (for [zone [:zone1 :zone2 :zone3 :zone4]]
         [:> Bar {:dataKey zone :stackId "a" :fill (zone-colors zone)}]))])

(defn schools-area-chart
  [{:keys [data labels on-click]}]
  [:> ResponsiveContainer {:width "100%" :height 300}
   (into
     [:> AreaChart {:data data :layout "horizontal" :on-click on-click}
      [:> Legend {:content (fn [^js props] (legend labels props))}]
      [:> Tooltip {:content (fn [^js props] (subsidies-tooltip labels props))}]
      [:> XAxis {:dataKey "zone" :tick true :type "category"}]
      [:> YAxis {:tick font-styles}]]
     (for [k [:vaka :lukiot :perus+lukio :peruskoulut :erityis]]
       [:> Area
        {:dataKey k :stackId "a" :fill (school-types k) :stroke (school-types k)}]))])

(defn elevation-area-chart
  "Presentational route elevation profile. The data plumbing (subs,
   segment selection) lives in lipas.ui.sports-sites.views/elevation-profile
   in the :map module; this component sits in the lazy :charts module and
   is rendered through lipas.ui.lazy so the map bundle doesn't carry
   recharts.

   `elevation-range` is the [min max] of the vertical axis. Give it to
   draw several segments to the same scale."
  [{:keys [data labels elevation-range on-hover on-leave]}]
  [:> ResponsiveContainer {:width "100%" :height 300}
   [:> AreaChart
    {:data data
     :layout "horizontal"
     :baseValue "dataMin"
     :onMouseMove (fn [^js state]
                    (when (and state (.-isTooltipActive state))
                      (when-let [active-index (parse-long (.-activeIndex state))]
                        (when-let [segment-data (nth data active-index nil)]
                          (on-hover segment-data)))))
     :onMouseLeave (fn [_] (on-leave))}
    [:defs
     [:linearGradient {:id "color-elevation" :x1 "0" :y1 "0" :x2 "0" :y2 "1"}
      [:stop {:stopColor (:elevation-m colors) :offset "5%" :stopOpacity "0.8"}]
      [:stop {:stopColor (:elevation-m colors) :offset "95%" :stopOpacity "0"}]]]
    [:> Legend {:content (fn [^js props] (legend labels props))}]
    [:> Tooltip
     {:content (fn [^js props]
                 (labeled-tooltip
                   labels
                   :label
                   :hide-header
                   #(utils/round-safe % 2)
                   props))}]
    [:> XAxis
     {:dataKey "distance-km" :tick true :unit "km"
      :domain #js ["dataMin" "dataMax"]
      :type "number"
      :tickFormatter (fn [x] (utils/round-safe x 1))}]
    [:> YAxis
     {:tick font-styles
      :dataKey :elevation-m
      :unit "m"
      :domain (into-array (or elevation-range ["dataMin" "dataMax"]))
      :tickFormatter (fn [x] (utils/round-safe x 0))}]
    [:> Area
     {:dataKey :elevation-m
      :fill "url(#color-elevation)"
      :stroke (:elevation-m colors)}]]])
