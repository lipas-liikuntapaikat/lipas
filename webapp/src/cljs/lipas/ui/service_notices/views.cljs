(ns lipas.ui.service-notices.views
  "Notices about service problems and planned maintenance, shown as bars at
  the top of the app.

  To add one, give it an entry in `texts`, keys in
  `i18n/*/service-notices.edn` and a condition for who sees it in
  `subs/::visible`. Full-screen dialogs, such as PTV's, cover the bars, so
  render the notice inside them too. Commit b23a735ba is an example: an MML
  notice on the map and a PTV notice for PTV users, also in the PTV dialog.
  Once the notice is no longer needed, delete it the same way."
  (:require ["@mui/icons-material/ExpandLess$default" :as ExpandLessIcon]
            ["@mui/icons-material/ExpandMore$default" :as ExpandMoreIcon]
            ["@mui/material/Alert$default" :as Alert]
            ["@mui/material/AlertTitle$default" :as AlertTitle]
            ;; clj-kondo never ties `[:> Box ...]` to this alias.
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/Box$default" :as Box]
            ["@mui/material/Button$default" :as Button]
            ["@mui/material/Collapse$default" :as Collapse]
            ["@mui/material/Stack$default" :as Stack]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.ui.service-notices.events :as events]
            [lipas.ui.service-notices.subs :as subs]
            [lipas.ui.utils :refer [<== ==>]]
            [reagent.core :as r]))

;; notice id -> {:severity <MUI Alert severity>
;;               :title    <tr key>
;;               :body     <tr key>, always shown
;;               :more     <tr key>, optional, behind a "Show more" button
;;               :contacts [{:org <tr key> :person <tr key>} ...], optional,
;;                         also behind the button}
;; A blank line in a text starts a new paragraph. In a :person text the first
;; line is the name and each further line is one line of the card.
(def texts
  {:lvv-transfer {:severity "info"
                  :title    :service-notices/lvv-transfer-title
                  :body     :service-notices/lvv-transfer
                  :more     :service-notices/lvv-transfer-more
                  :contacts [{:org    :service-notices/lvv-transfer-contact-jyu-org
                              :person :service-notices/lvv-transfer-contact-jyu}
                             {:org    :service-notices/lvv-transfer-contact-lvv-org
                              :person :service-notices/lvv-transfer-contact-lvv}]}})

(defn- contact-card [{:keys [org person]}]
  (let [[person-name & lines] (str/split-lines person)]
    [:> Box
     [:> Typography {:variant "caption" :component "div"
                     :sx #js {:fontWeight 600 :textTransform "uppercase"
                              :letterSpacing "0.04em" :color "text.secondary"}}
      org]
     [:> Typography {:variant "body2" :sx #js {:fontWeight 600}}
      person-name]
     (for [[i line] (map-indexed vector lines)]
       ^{:key i}
       [:> Typography {:variant "body2"} line])]))

(defn- more-section [{:keys [tr more contacts]}]
  [:<>
   (when more
     [:div {:style {:white-space "pre-line" :margin-top "1em" :max-width "80ch"}}
      (tr more)])
   (when (seq contacts)
     [:> Box {:sx #js {:mt 2}}
      [:> Typography {:variant "subtitle2" :component "div" :sx #js {:mb 1 :fontWeight 700}}
       (tr :service-notices/contacts)]
      [:> Stack {:direction #js {:xs "column" :sm "row"}
                 :spacing   #js {:xs 2 :sm 4}}
       (for [{:keys [org person]} contacts]
         ^{:key org}
         [contact-card {:org (tr org) :person (tr person)}])]])])

(defn notice [{:keys [tr id sx]}]
  ;; Folded again on every page load, like a dismissed notice comes back.
  (r/with-let [open? (r/atom false)]
    (let [{:keys [severity title body more contacts]} (texts id)
          expandable?                                (or more (seq contacts))]
      [:> Alert
       {:severity  severity
        :closeText (tr :actions/close)
        :onClose   #(==> [::events/dismiss id])
        :sx        sx}
       [:> AlertTitle {:sx #js {:fontWeight 700}} (tr title)]
       ;; Long lines are hard to read on a wide screen.
       [:div {:style {:white-space "pre-line" :max-width "80ch"}}
        (tr body)]
       (when expandable?
         [:<>
          [:> Collapse {:in @open? :timeout 200 :unmountOnExit true}
           ;; Keep the notice from taking the whole screen, e.g. above the map
           ;; on a phone: the unfolded part scrolls on its own.
           [:> Box {:sx #js {:maxHeight "50vh" :overflowY "auto"}}
            [more-section {:tr tr :more more :contacts contacts}]]]
          [:> Button
           {:size    "small"
            :variant "text"
            :color   "inherit"
            :sx      #js {:mt 0.5 :p 0 :minWidth 0 :textTransform "none" :fontWeight 600}
            :endIcon (r/as-element (if @open?
                                     [:> ExpandLessIcon]
                                     [:> ExpandMoreIcon]))
            :aria-expanded @open?
            :onClick #(swap! open? not)}
           (tr (if @open? :service-notices/show-less :service-notices/show-more))]])])))

(defn banners
  "Full-width bars for the top of the app, one per visible notice."
  [{:keys [tr]}]
  (when-let [ids (seq (<== [::subs/visible]))]
    [:> Stack {:sx #js {:flex "0 0 auto"}}
     (for [id ids]
       ^{:key id}
       [notice {:tr tr :id id :sx #js {:borderRadius 0}}])]))
