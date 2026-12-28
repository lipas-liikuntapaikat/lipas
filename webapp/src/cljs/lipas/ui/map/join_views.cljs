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
            [lipas.ui.components.layouts :as layouts]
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
  (let [{k :key :keys [must-choose?]} detail
        chosen (route-join/chosen detail choices)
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
                            (value-label tr first-to-second? k (get detail part))]])}]]))]
     (when-not must-choose?
       [:> Typography {:variant "caption" :component "div" :sx #js {:mt 0.5}}
        (tr :map.join/only-in-part (part-number (if (:first detail) :first :second)))])]))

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
     (when (some :must-choose? details)
       [:> Typography {:variant "body2"} (tr :map.join/details-differ)])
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

(defn panel
  "`drawer-width` is that of the side panel, or nil when it is closed."
  [{:keys [drawer-width]}]
  (when-let [{:keys [preview choices] first-id :first :as join} (<== [::subs/join-tool])]
    (let [tr (<== [:lipas.ui.subs/translator])
          undecided (remove #(route-join/chosen % choices) (:details preview))
          left (if drawer-width (str "calc(" drawer-width " + 1em)") "0.5em")]
      [layouts/floating-container
       {:top "4.5em" :left left :background-color "transparent"}
       [:> Paper
        {:id editing/join-panel-id
         :elevation 5
         :role "region"
         :aria-label (tr :map.join/title)
         :sx #js {:width 420
                  :maxWidth "calc(100vw - 1em)"
                  :maxHeight #js {:xs "55vh" :sm "calc(100vh - 11em)"}
                  :overflowY "auto"
                  :p 2}}
        [:> Stack {:spacing 1.5}
         [:> Typography {:variant "h6" :component "h2"} (tr :map.join/title)]

         (if preview
           [:<>
            [preview-info (assoc join :tr tr)]
            (when (seq (:details preview))
              [details-form (assoc join :tr tr)])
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
              (tr :actions/cancel)]]]

           [:<>
            [:> Typography {:variant "body2" :role "status"}
             (if first-id
               (tr :map.join/select-second)
               (tr :map.join/select-first))]
            [:> Box
             [:> Button {:variant "outlined" :size "small"
                         :on-click #(==> [::events/close-join-tool])}
              (tr :map.join/close)]]])]]])))
