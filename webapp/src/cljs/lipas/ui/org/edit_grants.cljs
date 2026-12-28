(ns lipas.ui.org.edit-grants
  "Dialogs for edit access an org has without owning the site: a LIPAS admin
  grants it (`grant-dialog`), the org gives it up (`waive-dialog`). Both are
  mounted in lipas.ui.org.views/org-view and opened through events."
  (:require ["@mui/material/Alert$default" :as Alert]
            ;; clj-kondo false positive, see lipas.ui.org.views
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/Box$default" :as Box]
            ["@mui/material/Button$default" :as Button]
            ["@mui/material/Checkbox$default" :as Checkbox]
            ["@mui/material/CircularProgress$default" :as CircularProgress]
            ["@mui/material/Dialog$default" :as Dialog]
            ["@mui/material/DialogActions$default" :as DialogActions]
            ["@mui/material/DialogContent$default" :as DialogContent]
            ["@mui/material/DialogTitle$default" :as DialogTitle]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Table$default" :as Table]
            ["@mui/material/TableBody$default" :as TableBody]
            ["@mui/material/TableCell$default" :as TableCell]
            ["@mui/material/TableHead$default" :as TableHead]
            ["@mui/material/TableRow$default" :as TableRow]
            ["@mui/material/TextField$default" :as TextField]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.data.owners :as owners]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.org.events :as events]
            [lipas.ui.org.subs :as subs]
            [lipas.ui.roles.editor :as role-editor]
            [re-frame.core :as rf]
            [reagent.core :as r]))

(def ^:private page-size 10)

(defn- page-of
  "Clamp `page` to `items` and return the slice to show with its bounds."
  [items page]
  (let [total (count items)
        pages (max 1 (js/Math.ceil (/ total page-size)))
        page  (min page (dec pages))
        from  (* page page-size)
        to    (min (+ from page-size) total)]
    {:rows (subvec (vec items) from to)
     :page page :pages pages :from from :to to :total total}))

(defn- pager
  [{:keys [page pages from to total]} on-change]
  (when (> pages 1)
    [:> Box {:sx {:display "flex" :align-items "center"
                  :justify-content "flex-end" :gap 1 :mt 1}}
     [:> Typography {:variant "caption" :color "text.secondary"}
      (str (inc from) "–" to " / " total)]
     [:> IconButton {:size "small" :disabled (zero? page)
                     :on-click #(on-change (dec page))}
      [:> Icon "chevron_left"]]
     [:> IconButton {:size "small" :disabled (= page (dec pages))
                     :on-click #(on-change (inc page))}
      [:> Icon "chevron_right"]]]))

(defn- confirm-button
  [{:keys [label disabled? in-progress? on-click]}]
  [:> Button {:variant "contained" :color "secondary"
              :disabled (or disabled? in-progress?)
              :startIcon (when in-progress?
                           (r/as-element [:> CircularProgress {:size 16 :color "inherit"}]))
              :on-click on-click}
   label])

;; ---------------------------------------------------------------------------
;; Waive (org admin, LIPAS admin)
;; ---------------------------------------------------------------------------

(defn waive-dialog [_tr]
  (let [page* (r/atom 0)]
    (fn [tr]
      (let [{:keys [open? sites in-progress?]} @(rf/subscribe [::subs/waive-dialog])
            paged  (page-of sites @page*)
            close! (fn [] (when-not in-progress?
                            (reset! page* 0)
                            (rf/dispatch [::events/close-waive-dialog])))]
        [:> Dialog {:open (boolean open?) :maxWidth "sm" :fullWidth true :onClose close!}
         [:> DialogTitle (tr :lipas.org/waive-title)]
         [:> DialogContent
          [:> Alert {:severity "warning" :sx {:mb 2}} (tr :lipas.org/waive-help)]
          [:> Typography {:variant "subtitle2"}
           (str (tr :lipas.org/waive-affects) ": " (count sites))]
          [:> Table {:size "small"}
           [:> TableBody
            (for [{:keys [lipas-id name]} (:rows paged)]
              [:> TableRow {:key lipas-id}
               [:> TableCell name]])]]
          [pager paged #(reset! page* %)]]
         [:> DialogActions
          [:> Button {:on-click close! :disabled in-progress?} (tr :lipas.org/cancel)]
          [confirm-button {:label (tr :lipas.org/waive-edit-access)
                           :disabled? (empty? sites)
                           :in-progress? in-progress?
                           :on-click #(rf/dispatch [::events/confirm-waive])}]]]))))

;; ---------------------------------------------------------------------------
;; Grant (LIPAS admin)
;; ---------------------------------------------------------------------------

(defn- grant-filters
  [tr {:keys [site-filter searching? in-progress?]}]
  (let [set-filter! (fn [k] #(rf/dispatch [::events/set-grant-filter k %]))
        ;; the backend needs one of these; statuses alone would match everything
        searchable? (some #(seq (get site-filter %)) [:city-codes :owners :type-codes :activities])]
    [:> Box
     [:> Box {:sx {:display "grid" :gap 2
                   :grid-template-columns {:xs "1fr" :sm "1fr 1fr"}}}
      [selects/city-selector {:value (:city-codes site-filter [])
                              :on-change (set-filter! :city-codes)}]
      [selects/owner-selector {:label (tr :lipas.sports-site/owner)
                               :value (:owners site-filter [])
                               :on-change (set-filter! :owners)}]
      [role-editor/type-code-select {:tr tr
                                     :value (:type-codes site-filter [])
                                     :on-change (set-filter! :type-codes)}]
      [role-editor/activity-select {:tr tr
                                    :value (:activities site-filter [])
                                    :on-change (set-filter! :activities)}]
      [selects/status-selector {:value (:statuses site-filter [])
                                :on-change (set-filter! :statuses)}]]
     [:> Box {:sx {:display "flex" :align-items "center" :gap 2 :mt 2}}
      [:> Button {:variant "contained" :size "small"
                  :disabled (boolean (or (not searchable?) searching? in-progress?))
                  :on-click #(rf/dispatch [::events/search-grantable-sites])}
       (tr :lipas.org/grant-search)]
      (when searching?
        [:> CircularProgress {:size 20}])
      (when-not searchable?
        [:> Typography {:variant "caption" :color "text.secondary"}
         (tr :lipas.org/grant-search-hint)])]]))

(defn- grant-results
  "Search results with checkboxes. Nothing is preselected: a filter is a rough
  net, and granting everything it catches should be a deliberate click."
  [_tr _dialog]
  (let [page*      (r/atom 0)
        name-flt*  (r/atom "")]
    (fn [tr {:keys [preview selection in-progress?]}]
      (let [locale  (tr)
            types   @(rf/subscribe [:lipas.ui.sports-sites.subs/active-types])
            cities  @(rf/subscribe [:lipas.ui.sports-sites.subs/cities-by-city-code])
            {:keys [sites owned-count granted-count]} preview
            needle  (str/lower-case (str/trim @name-flt*))
            visible (cond->> sites
                      (seq needle)
                      (filter #(str/includes? (str/lower-case (str (:name %))) needle)))
            ids     (map :lipas-id visible)
            paged   (page-of visible @page*)
            all?    (and (seq ids) (every? selection ids))]
        [:> Box {:sx {:mt 3}}
         [:> Typography {:variant "subtitle2"}
          (tr :lipas.org/grant-n-found (count sites))]
         (when (pos? owned-count)
           [:> Typography {:variant "body2" :color "text.secondary"}
            (tr :lipas.org/grant-owned-excluded owned-count)])
         (when (pos? granted-count)
           [:> Typography {:variant "body2" :color "text.secondary"}
            (tr :lipas.org/grant-already-granted granted-count)])
         (when (seq sites)
           [:<>
            [:> TextField {:size "small" :fullWidth true :sx {:my 1}
                           :placeholder (tr :lipas.org/claim-filter-by-name)
                           :value @name-flt*
                           :on-change (fn [e]
                                        (reset! name-flt* (.. e -target -value))
                                        (reset! page* 0))}]
            [:> Table {:size "small"}
             [:> TableHead
              [:> TableRow
               [:> TableCell {:padding "checkbox"}
                [:> Checkbox {:size "small"
                              :checked (boolean all?)
                              :indeterminate (boolean (and (not all?) (some selection ids)))
                              :disabled (boolean (or in-progress? (empty? ids)))
                              :on-change #(rf/dispatch [::events/select-grant-sites ids (not all?)])}]]
               [:> TableCell (tr :lipas.org/name)]
               [:> TableCell (tr :lipas.org/type-col)]
               [:> TableCell (tr :lipas.org/city)]
               [:> TableCell (tr :lipas.sports-site/owner)]]]
             [:> TableBody
              (doall
                (for [{:keys [lipas-id name type-code city-code owner]} (:rows paged)
                      :let [checked? (contains? selection lipas-id)]]
                  [:> TableRow {:key lipas-id :selected checked?}
                   [:> TableCell {:padding "checkbox"}
                    [:> Checkbox {:size "small"
                                  :checked checked?
                                  :disabled (boolean in-progress?)
                                  :on-change #(rf/dispatch [::events/select-grant-sites [lipas-id] (not checked?)])}]]
                   [:> TableCell name]
                   [:> TableCell (get-in types [type-code :name locale])]
                   [:> TableCell (get-in cities [city-code :name locale])]
                   [:> TableCell (get-in owners/all [owner locale] owner)]]))]]
            [pager paged #(reset! page* %)]])]))))

(defn grant-dialog [tr]
  (let [{:keys [open? preview selection in-progress?] :as dialog} @(rf/subscribe [::subs/grant-dialog])
        org    @(rf/subscribe [::subs/editing-org])
        close! (fn [] (when-not in-progress?
                        (rf/dispatch [::events/close-grant-dialog])))]
    [:> Dialog {:open (boolean open?) :maxWidth "md" :fullWidth true :onClose close!}
     [:> DialogTitle (str (tr :lipas.org/grant-title) ": " (:name org))]
     [:> DialogContent
      [:> Alert {:severity "info" :sx {:mb 3}} (tr :lipas.org/grant-help)]
      [grant-filters tr dialog]
      ;; keyed by the search, so a new one starts from page 1 without a name filter
      (when preview
        ^{:key (hash (:site-filter dialog))}
        [grant-results tr dialog])]
     [:> DialogActions
      [:> Button {:on-click close! :disabled (boolean in-progress?)} (tr :lipas.org/cancel)]
      [confirm-button {:label (str (tr :lipas.org/grant-edit) " (" (count selection) ")")
                       :disabled? (empty? selection)
                       :in-progress? in-progress?
                       :on-click #(rf/dispatch [::events/confirm-grant])}]]]))

(defn grant-instead-hint
  "Shown to LIPAS admins where ownership is claimed: an org that only maintains
  sites should get edit access, since claiming rewrites who owns them."
  [{:keys [tr org-id site-filter on-open]}]
  (when @(rf/subscribe [::subs/can? :org/grant-edit-access org-id])
    [:> Alert {:severity "info" :sx {:my 1}
               :action (r/as-element
                         [:> Button {:color "inherit" :size "small"
                                     :on-click (fn []
                                                 (when on-open (on-open))
                                                 (rf/dispatch [::events/open-grant-dialog org-id site-filter]))}
                          (tr :lipas.org/grant-edit)])}
     (tr :lipas.org/grant-instead-help)]))
