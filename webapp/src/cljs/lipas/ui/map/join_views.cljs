(ns lipas.ui.map.join-views
  "The panel of the tool that joins two parts of a route (see
  lipas.route-join and editing/set-joining-mode!). Beside the map and not a
  dialog over it, so that the preview on the map stays in view."
  (:require ["@mui/material/Alert$default" :as Alert]
            ;; clj-kondo takes `Box` for cljs.core/Box
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/Box$default" :as Box]
            ["@mui/material/Button$default" :as Button]
            ["@mui/material/FormControlLabel$default" :as FormControlLabel]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Radio$default" :as Radio]
            ["@mui/material/RadioGroup$default" :as RadioGroup]
            ["@mui/material/Stack$default" :as Stack]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.data.activities :as activities-data]
            [lipas.distance :as distance]
            [lipas.route-join :as route-join]
            [lipas.ui.map.editing :as editing]
            [lipas.ui.map.events :as events]
            [lipas.ui.map.styles :as styles]
            [lipas.ui.map.subs :as subs]
            [lipas.ui.utils :refer [<== ==>]]
            [reagent.core :as r]))

(def ^:private part-number {:first 1 :second 2})

(def ^:private long-gap-m
  "A longer straight line between the parts is worth a warning."
  100)

(defn- part-badge
  "The part's number as it is on the map."
  [part]
  [:> Box {:component "span"
           :sx #js {:display "inline-flex"
                    :alignItems "center"
                    :justifyContent "center"
                    :flexShrink 0
                    :width 22
                    :height 22
                    :borderRadius "50%"
                    :fontSize 13
                    :fontWeight "bold"
                    :color "white"
                    :bgcolor (styles/join-colors part)}}
   (part-number part)])

(defn- detail-label [tr k]
  (case k
    :travel-direction (tr :map.join/travel-direction)
    :itrs-technical (tr :map/itrs-technical)
    :route-part-difficulty (get activities-data/cycling-route-part-difficulty-label (tr))))

(defn- value-label
  "`v` of the detail `k`. Travel directions are told by the parts' numbers:
  people can't know which way a part was drawn."
  [tr first-to-second? k v]
  (case (if v k :not-set)
    :not-set (tr :map.join/not-set)
    :travel-direction (case v
                        "start-to-end" (if first-to-second?
                                         (tr :map.join/from-part-to-part 1 2)
                                         (tr :map.join/from-part-to-part 2 1))
                        "end-to-start" (if first-to-second?
                                         (tr :map.join/from-part-to-part 2 1)
                                         (tr :map.join/from-part-to-part 1 2))
                        v)
    :itrs-technical (get-in activities-data/itrs-technical-options [v :label (tr)] v)
    :route-part-difficulty (get-in activities-data/cycling-route-part-difficulty [v :label (tr)] v)))

(defn- detail-choice
  "One detail of the parts side by side, to choose between."
  [{:keys [tr detail choices first-to-second?]}]
  (let [k (:key detail)
        chosen (get choices k)
        label (detail-label tr k)]
    [:> Box {:role "group" :aria-label label}
     [:> Typography {:variant "subtitle2" :component "div"} label]
     [:> RadioGroup
      {:value (if chosen (name chosen) "")
       :on-change #(==> [::events/choose-join-details [k] (keyword %2)])}
      (into [:> Box {:sx #js {:display "grid"
                              :gridTemplateColumns "1fr 1fr"
                              :gap 1}}]
            (for [part [:first :second]
                  :let [chosen? (= part chosen)]]
              [:> Box {:sx #js {:border "2px solid"
                                :borderColor (if chosen? (styles/join-colors part) "#d5d5d5")
                                :borderRadius 1
                                :px 1
                                :py 0.5}}
               [:> FormControlLabel
                {:value (name part)
                 :sx #js {:m 0 :width "100%" :alignItems "flex-start"}
                 :control (r/as-element [:> Radio {:size "small" :sx #js {:p 0.5 :mr 0.5}}])
                 :label (r/as-element
                          [:> Box {:sx #js {:pt 0.5}}
                           [:> Typography {:variant "caption" :component "div"
                                           :sx #js {:display "flex" :alignItems "center" :gap 0.5}}
                            [part-badge part]
                            (tr :map.join/part (part-number part))]
                           [:> Typography {:variant "body2" :sx #js {:mt 0.5}}
                            (value-label tr first-to-second? k (get detail part))]])}]]))]]))

(defn- preview-info
  "What joining the parts does to the route."
  [{:keys [tr preview partial-routes]}]
  (let [{:keys [gap-m coordinates]} preview
        locale (tr)
        gap (distance/length-label gap-m locale)]
    [:<>
     (if (< long-gap-m gap-m)
       [:> Alert {:severity "warning"} (tr :map.join/long-gap gap)]
       [:> Typography {:variant "body2"}
        (if (pos? gap-m)
          (tr :map.join/gap gap)
          (tr :map.join/same-spot))])
     [:> Typography {:variant "body2"}
      (tr :map.join/joined-length (distance/length-label (distance/length-m coordinates) locale))]
     (into [:<>]
           (for [{:keys [route-name part]} partial-routes]
             [:> Alert {:severity "info"}
              (tr :map.join/partial-route
                  (or (some not-empty [(get route-name locale) (:fi route-name)])
                      (tr :map.join/unnamed))
                  (part-number part))]))]))

(defn- details-form
  [{:keys [tr preview choices]}]
  (let [{:keys [details first-to-second?]} preview]
    [:<>
     [:> Typography {:variant "body2"} (tr :map.join/details-differ)]
     (when (next details)
       (into [:> Stack {:direction "row" :spacing 1}]
             (for [part [:first :second]]
               [:> Button
                {:size "small"
                 :variant "outlined"
                 :on-click #(==> [::events/choose-join-details (map :key details) part])}
                (tr :map.join/all-from-part (part-number part))])))
     (into [:<>]
           (for [detail details]
             [detail-choice {:tr tr
                             :detail detail
                             :choices choices
                             :first-to-second? first-to-second?}]))]))

(def ^:private panel-width 420)

(defn- container
  "Beside the drawer when there is room for the map too, otherwise over the
  upper part of the screen, drawer included, with the map below."
  [{:keys [tr drawer-width full-width-drawer?]} content]
  (let [drawer-px (if (and drawer-width (not full-width-drawer?))
                    (js/parseInt drawer-width)
                    0)
        fits-beside (str "@media (min-width: "
                         (+ drawer-px panel-width 16 editing/min-map-width-beside-join-panel)
                         "px)")]
    [:> Paper
     {:id editing/join-panel-id
      :className "no-print"
      :elevation 5
      :role "region"
      :aria-label (tr :map.join/title)
      :sx (clj->js {:position "fixed"
                    :top "4.5em"
                    :left (str "max(0.5em, min(" drawer-px "px + 1em, 100vw - " panel-width "px - 0.5em))")
                    ;; over the drawer, under dialogs
                    :zIndex 1250
                    :boxSizing "border-box"
                    :width panel-width
                    :maxWidth "calc(100vw - 1em)"
                    :maxHeight "55vh"
                    :overflowY "auto"
                    :p 2
                    fits-beside {:maxHeight "calc(100vh - 11em)"}})}
     content]))

(defn panel
  "`drawer-width` is that of the side panel, or nil when it is closed."
  [{:keys [drawer-width]}]
  (when-let [{:keys [preview choices] first-id :first :as join} (<== [::subs/join-tool])]
    (let [tr (<== [:lipas.ui.subs/translator])
          undecided (route-join/undecided (:details preview) choices)
          full-width-drawer? (= "100%" drawer-width)]
      [container {:tr tr
                  :drawer-width drawer-width
                  :full-width-drawer? full-width-drawer?}
       [:> Stack {:spacing 1.5}
        [:> Typography {:variant "h6" :component "h2"} (tr :map.join/title)]

        (when full-width-drawer?
          [:> Box
           [:> Button {:variant "contained" :size "small"
                       :on-click #(==> [::events/toggle-drawer])}
            (tr :map.join/show-map)]])

        (if preview
          [:<>
           [preview-info (assoc join :tr tr)]
           (when (seq (:details preview))
             [details-form (assoc join :tr tr)])
           ;; In view also when the rest has to be scrolled
           [:> Stack {:spacing 1
                      :sx #js {:position "sticky"
                               :bottom 0
                               :py 1
                               :bgcolor "background.paper"}}
            (when (seq undecided)
              [:> Typography {:variant "caption" :component "div" :role "status"}
               (tr :map.join/choose-first
                   (str/join ", " (map #(detail-label tr (:key %)) undecided)))])
            [:> Stack {:direction "row" :spacing 1}
             [:> Button {:variant "contained"
                         :color "secondary"
                         :disabled (boolean (seq undecided))
                         :on-click #(==> [::events/join-parts])}
              (tr :map.join/join)]
             [:> Button {:variant "outlined"
                         :on-click #(==> [::events/cancel-join])}
              (tr :actions/cancel)]]]]

          [:<>
           [:> Typography {:variant "body2" :role "status"}
            (if first-id
              (tr :map.join/select-second)
              (tr :map.join/select-first))]
           [:> Box
            [:> Button {:variant "outlined" :size "small"
                        :on-click #(==> [::events/close-join-tool])}
             (tr :map.join/close)]]])]])))
