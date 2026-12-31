(ns lipas.ui.sports-sites.views
  (:require ["@mui/material/Alert$default" :as Alert]
            ["@mui/material/Button$default" :as Button]
            ["@mui/material/FormGroup$default" :as FormGroup]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Table$default" :as Table]
            ["@mui/material/TableBody$default" :as TableBody]
            ["@mui/material/TableCell$default" :as TableCell]
            ["@mui/material/TableRow$default" :as TableRow]
            ["@mui/material/Toolbar$default" :as Toolbar]
            ["@mui/material/Tooltip$default" :as Tooltip]
            ["@mui/material/Typography$default" :as Typography]
            ["mdi-material-ui/Calculator$default" :as Calculator]
            [clojure.string :as str]
            [lipas.data.floorball :as floorball-data]
            [lipas.data.materials :as materials]
            [lipas.data.owners :as owners-data]
            [lipas.data.prop-types :as prop-types]
            [lipas.data.ptv :as ptv-data]
            [lipas.schema.ice-stadiums :as ice-schema]
            [lipas.schema.sports-sites :as sites-schema]
            [lipas.schema.sports-sites.location :as location-schema]
            [lipas.schema.swimming-pools :as pools-schema]
            [lipas.ui.components.autocompletes :as autocompletes]
            [lipas.ui.components.buttons :as buttons]
            [lipas.ui.components.checkboxes :as checkboxes]
            [lipas.ui.components.dialogs :as dialogs]
            [lipas.ui.components.forms :as forms]
            [lipas.ui.components.layouts :as layouts]
            [lipas.ui.components.misc :as misc]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.components.tables :as tables]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.geom :as geom]
            [lipas.ui.lazy :as lazy]
            [lipas.ui.mui :as mui]
            [lipas.ui.sports-sites.events :as events]
            [lipas.ui.sports-sites.hall-equipment :as hall]
            [lipas.ui.sports-sites.pools :as pools]
            [lipas.ui.sports-sites.renovations :as renovations]
            [lipas.ui.sports-sites.slides :as slides]
            [lipas.ui.sports-sites.subs :as subs]
            [lipas.ui.utils :refer [<== ==>] :as utils]
            [reagent.core :as r]))

;; TODO maybe put this into config / app-db instead?
(def extra-locales [:se :en])

(defn- allow-editing-status?
  ;; FIXME: Doesn't work like the docstring, this allows editing always
  "Status field is displayed only if latest saved status is
  'out-of-service-temporarily'. Applies to both display and edit
  views."
  [tr display-data]
  (or
    true
    (= (:status display-data) (tr (keyword :status "out-of-service-temporarily")))))

;; FIXME: Strange check. Would be simpler if display-data was still a
;; status value, not localized string?
(defn- show-status? [tr display-data]
  (or
    (= (:status display-data) (tr (keyword :status "incorrect-data")))
    (= (:status display-data) (tr (keyword :status "out-of-service-permanently")))
    (= (:status display-data) (tr (keyword :status "planned")))
    (= (:status display-data) (tr (keyword :status "planned")))))

(defn- ownership-fields
  "Owner inputs for the Omistajuus section. Cases:
   - Editable owner-org autocomplete (pre-filled when exactly one ownable org;
     selecting an org hides the legacy Omistaja and locks :owner to the org-type
     enum; clearing brings Omistaja back). Shown on NEW sites for anyone who can
     own a site, and on ANY site for a lipas-admin — who may freely assign,
     change or clear ownership (same authority as take-over).
   - Org-owned site, non-admin (existing, or any read-only view): the owning org
     shown read-only; legacy :owner enum hidden but preserved (locked on save).
     A non-admin can't change it here — claiming goes through the take-over flow,
     enforced by the backend too.
   - Otherwise: the normal legacy Omistaja select."
  [{:keys [tr locale owners edit-data display-data on-change read-only? new?]}]
  (let [editing?       (not read-only?)
        lipas-admin?   (<== [:lipas.ui.org.subs/is-lipas-admin])
        ;; Editable owner-org picker: new sites for any owner-capable user, plus
        ;; any site for a lipas-admin.
        editable-owner-org? (and editing? (or new? lipas-admin?))
        ownable-orgs   (when editable-owner-org? (<== [:lipas.ui.org.subs/ownable-orgs]))
        owner-org-id   (if editing? (:owner-org-id edit-data) (:owner-org-id display-data))
        owning-org     (when owner-org-id (<== [:lipas.ui.org.subs/user-org-by-id owner-org-id]))
        ;; name resolution chain: user's own org → denormalized name from the
        ;; ES doc's search-meta (works for non-members/anonymous, F15) → raw
        ;; UUID only when neither is available (e.g. un-reindexed doc)
        owner-org-name (or (:name owning-org)
                           (:owner-org-name display-data)
                           owner-org-id)
        select-owner-org
        (fn [org-id]
          ;; autocomplete yields "" (not nil) on clear; treat blank as legacy.
          (if (not (str/blank? org-id))
            (let [org (some #(when (= (str (:id %)) (str org-id)) %) ownable-orgs)]
              (on-change :owner-org-id org-id)
              (on-change :owner (owners-data/org-type->owner (:type org))))
            (do (on-change :owner-org-id nil)
                (on-change :owner nil))))
        legacy-owner-field
        {:label (tr :lipas.sports-site/owner)
         :value (-> display-data :owner)
         :form-field [selects/select
                      {:value (-> edit-data :owner)
                       :required true
                       :helper-text (tr :lipas.sports-site/owner-helper-text)
                       :spec sites-schema/owner
                       :items owners
                       :value-fn first
                       :label-fn (comp locale second)
                       :on-change #(on-change :owner %)}]}]
    (cond
      ;; Editable org autocomplete (legacy field shows when no org set, or when
      ;; the org's type maps to no :owner enum — e.g. "other"/nil-typed orgs —
      ;; so the required :owner can still be picked manually).
      (and editable-owner-org? (seq ownable-orgs))
      (into [:<>
             {:label (tr :lipas.org/owner-org)
              :value owner-org-name
              :form-field [autocompletes/autocomplete
                           {:value owner-org-id
                            :items ownable-orgs
                            :value-fn :id
                            :label-fn :name
                            :deselect? true
                            :helper-text (tr :lipas.org/owner-org-helper-text)
                            :on-change select-owner-org}]}]
            (when (or (not owner-org-id) (nil? (:owner edit-data)))
              [legacy-owner-field]))

      ;; Org-owned (existing site or read-only view): owner org, read-only.
      ;; If the required :owner is missing (org type has no enum mapping),
      ;; still show the legacy select so the form isn't unsaveable.
      owner-org-id
      (into [:<>
             {:label (tr :lipas.org/owner-org)
              :value owner-org-name
              :form-field [text-fields/text-field
                           {:value owner-org-name
                            :disabled true
                            :on-change #()}]}]
            (when (and editing? (nil? (:owner edit-data)))
              [legacy-owner-field]))

      ;; Legacy.
      :else
      legacy-owner-field)))

(defn form
  [{:keys [tr display-data edit-data types admins
           owners on-change read-only? sub-headings? lipas-id status-read-only? new?]}]

  (let [locale (tr)
        name-conflict? (<== [::subs/sports-site-name-conflict?])]

    [forms/form {:read-only? read-only?}

     (when (show-status? tr display-data)
       [:> Typography {:variant "h6" :color "error"}
        (:status display-data)])

     (when sub-headings?
       [misc/sub-heading {:label (tr :lipas.sports-site/headline)}])

     ;; Last modified
     (when-let [event-date (:event-date display-data)]
       {:label (tr :general/last-modified)
        :value event-date
        :form-field [text-fields/text-field
                     {:value event-date
                      :on-change #()
                      :disabled true}]})

     ;; Year of permanent closure: set by the removal dialog, read-only here
     (when-let [year (:decommission-year display-data)]
       {:label (tr :lipas.sports-site/decommission-year)
        :value year
        :form-field [text-fields/text-field
                     {:value year
                      :on-change #()
                      :disabled true}]})

     ;; Status
     (when (allow-editing-status? tr display-data)
       {:label (tr :lipas.sports-site/status)
        :value (-> display-data :status)
        :form-field [selects/status-selector-single
                     {:value (-> edit-data :status)
                      :on-change #(on-change :status %)
                      :read-only? status-read-only?}]})

     ;; Type
     {:label (tr :type/name)
      :value (-> display-data :type :name)
      :form-field [autocompletes/autocomplete
                   {:value (-> edit-data :type :type-code)
                    :required true
                    :multi? false
                    :items types
                    :label-fn (comp locale :name)
                    :value-fn :type-code
                    :on-change #(on-change :type :type-code %)}]}

     ;; Disabled 2022-02-06
     ;;
     ;; Ice-stadiums get special treatment
     ;; (when (or (= 2520 (-> edit-data :type :type-code))
     ;;           (and read-only?
     ;;                (= 2520 (-> display-data :type :type-code))))
     ;;   {:label      (tr :ice/size-category)
     ;;    :value      (-> display-data :type :size-category)
     ;;    :form-field [selects/select
     ;;                 {:value     (-> edit-data :type :size-category)
     ;;                  :items     size-categories
     ;;                  :value-fn  first
     ;;                  :label-fn  (comp locale second)
     ;;                  :on-change #(on-change :type :size-category %)}]})

     ;; Name
     {:label (tr :lipas.sports-site/name)
      :value (-> display-data :name)
      :form-field [text-fields/text-field
                   {:spec sites-schema/name
                    :required true
                    :value (-> edit-data :name)
                    :on-change #(on-change :name %)
                    :adornment (when name-conflict?
                                 (r/as-element [:> Icon {:color "secondary"} "warning"]))
                    :helper-text (when name-conflict?
                                   "Nimi on jo käytössä toisella
                                   liikuntapaikalla. Keksi
                                   yksilöivämpi nimi.") ; TODO translations
                    :on-blur #(==> [::events/check-sports-site-name lipas-id %])}]}

     ;; Localized name(s)
     (into
       [:<>]
       (for [l extra-locales]
         {:label (tr (keyword
                       "lipas.sports-site"
                       (str "name-localized-" (name l))))
          :value (-> display-data :name-localized l)
          :form-field [text-fields/text-field
                       {:spec sites-schema/name
                        :value (-> edit-data :name-localized l)
                        :on-change #(on-change :name-localized l %)}]}))

     ;; Marketing name
     {:label (tr :lipas.sports-site/marketing-name)
      :value (-> display-data :marketing-name)
      :form-field [text-fields/text-field
                   {:spec sites-schema/marketing-name
                    :value (-> edit-data :marketing-name)
                    :on-change #(on-change :marketing-name %)}]}

     ;; Construction year (renamed to "Perustamisvuosi")
     {:label (tr :lipas.sports-site/construction-year)
      :value (-> display-data :construction-year)
      ;; NOTE: This causes some MUI warnings if the value
      ;; is nil, because that doesn't exists as an option.
      :form-field [autocompletes/year-selector
                   {:value (-> edit-data :construction-year)
                    :on-change #(on-change :construction-year %)
                    :helper-text (tr :lipas.sports-site/construction-year-helper-text)
                    :deselect? true}]}

     ;; Renovations
     [renovations/renovations-field
      {:tr tr
       :read-only? read-only?
       :value (-> (if read-only? display-data edit-data) :renovations)
       :on-change #(on-change :renovations %)}]

     ;; Comment
     {:label (tr :lipas.sports-site/comment)
      :value (-> display-data :comment)
      :form-field
      [text-fields/text-field
       {:spec sites-schema/comment
        :rows 5
        :value (-> edit-data :comment)
        :multiline true
        :on-change #(on-change :comment %)}]}

     (when sub-headings?
       [:<>
        [misc/sub-heading {:label (tr :lipas.sports-site/contact)}]
        (when-not read-only?
          [:> Typography {:variant "caption"} (tr :lipas.sports-site/contact-helper-text)])])

     ;; Email
     {:label (tr :lipas.sports-site/email-public)
      :value (-> display-data :email)
      :form-field [text-fields/text-field
                   {:value (-> edit-data :email)
                    :spec sites-schema/email
                    :on-change #(on-change :email %)}]}

     ;; Phone number
     {:label (tr :lipas.sports-site/phone-number)
      :value (-> display-data :phone-number)
      :form-field [text-fields/text-field
                   {:value (-> edit-data :phone-number)
                    :spec sites-schema/phone-number
                    :on-change #(on-change :phone-number %)}]}

     ;; WWW
     {:label (tr :lipas.sports-site/www)
      :value (-> display-data :www)
      :type :link
      :form-field [text-fields/text-field
                   {:value (-> edit-data :www)
                    :spec sites-schema/www
                    :on-change #(on-change :www %)}]}

     ;; Reservations-link
     {:label (tr :lipas.sports-site/reservations-link)
      :value (-> display-data :reservations-link)
      :type :link
      :form-field [text-fields/text-field
                   {:value (-> edit-data :reservations-link)
                    :spec sites-schema/reservations-link
                    :on-change #(on-change :reservations-link %)}]}

     (when sub-headings?
       [misc/sub-heading {:label (tr :lipas.sports-site/ownership)}])

     ;; Owner — org-owned (show org) or legacy (Omistaja select). See helper.
     (ownership-fields
       {:tr tr
        :locale locale
        :owners owners
        :edit-data edit-data
        :display-data display-data
        :on-change on-change
        :read-only? read-only?
        :new? new?})

     ;; Admin
     {:label (tr :lipas.sports-site/admin)
      :value (-> display-data :admin)
      :form-field [selects/select
                   {:value (-> edit-data :admin)
                    :required true
                    :helper-text (tr :lipas.sports-site/admin-helper-text)
                    :spec sites-schema/admin
                    :items admins
                    :value-fn first
                    :label-fn (comp locale second)
                    :on-change #(on-change :admin %)}]}]))

(defn location-form
  [{:keys [tr edit-data display-data cities on-change read-only?
           sub-headings? address-required? address-locator-component]
    :or {address-required? true}}]
  (r/with-let [no-address? (r/atom (and (not address-required?)
                                        (= "-" (:address display-data))))]
    (let [locale (tr)
          editing? (not read-only?)]

      [forms/form
       {:read-only? read-only?}
       (when sub-headings?
         [:> Grid
          {:item true
           :container true
           :align-items "center"
           :justify-content "space-between"}
          [misc/sub-heading {:label (tr :lipas.location/headline)}]

          ;; Address locator
          (when (and editing? address-locator-component)
            address-locator-component)])

       ;; No address switch
       (when (and editing? (not address-required?))
         {:label (tr :lipas.location/no-address)
          :value @no-address?
          :form-field [checkboxes/switch
                       {:value @no-address?
                        :on-change (fn [checked?]
                                     (reset! no-address? checked?)
                                     (if checked?
                                       (on-change :address "-")
                                       (on-change :address nil)))}]})

       ;; Address
       {:label (tr :lipas.location/address)
        :value (-> display-data :address)
        :form-field [text-fields/text-field
                     {:value (-> edit-data :address)
                      :spec location-schema/address
                      :disabled @no-address?
                      :required (not @no-address?)
                      :on-change #(on-change :address %)}]}

       ;; Postal code
       {:label (tr :lipas.location/postal-code)
        :value (-> display-data :postal-code)
        :form-field [text-fields/text-field
                     {:value (-> edit-data :postal-code)
                      :required true
                      :spec location-schema/postal-code
                      :on-change #(on-change :postal-code %)}]}

       ;; Postal office
       {:label (tr :lipas.location/postal-office)
        :value (-> display-data :postal-office)
        :form-field [text-fields/text-field
                     {:value (-> edit-data :postal-office)
                      :spec location-schema/postal-office
                      :on-change #(on-change :postal-office %)}]}

       ;; City
       {:label (tr :lipas.location/city)
        :value (-> display-data :city :name)
        :form-field [autocompletes/autocomplete
                     {:value (-> edit-data :city :city-code)
                      :required true
                      :spec location-schema/city-code
                      :items cities
                      :label-fn (comp locale :name)
                      :value-fn :city-code
                      :on-change #(on-change :city :city-code %)}]}

       ;; Neighborhood
       {:label (tr :lipas.location/neighborhood)
        :value (-> display-data :city :neighborhood)
        :form-field [text-fields/text-field
                     {:value (-> edit-data :city :neighborhood)
                      :spec location-schema/neighborhood
                      :on-change #(on-change :city :neighborhood %)}]}])))

(defn surface-material-selector
  [{:keys [tr value on-change label multi? spec tooltip disabled]}]
  (let [locale (tr)
        items (<== [::subs/surface-materials])
        ;; Stored values outside the offerable list (carpet/resin/
        ;; natural-surface from old pickers and derivations) must still
        ;; render a label and stay removable — not appear as blank chips.
        legacy (not-empty
                 (select-keys materials/all
                              (remove #(contains? items %)
                                      (if multi? value (some-> value vector)))))
        items (if legacy (merge legacy items) items)]
    [autocompletes/autocomplete
     {:value value
      :multi? multi?
      :deselect? true
      :disabled disabled
      :helper-text tooltip
      :label label
      :spec spec
      :items items
      :label-fn (comp locale second)
      :value-fn first
      :on-change on-change}]))

(defn material-field? [k]
  (contains? #{:surface-material
               :training-spot-surface-material
               :running-track-surface-material} k))

(defn retkikartta? [k]
  (= k :may-be-shown-in-excursion-map-fi?))

(defn retkikartta-field
  [{:keys [tr on-change problems?] :as props}]
  (let [message (tr :retkikartta/disclaimer)
        on-change* (fn [v]
                     (if (true? v)
                       (==> [:lipas.ui.events/confirm message (partial on-change v)])
                       (on-change v)))]
    [:<>
     [checkboxes/checkbox (assoc props :on-change on-change*)]
     (when problems?
       [:> Typography {:color "error"}
        (tr :map/retkikartta-problems-warning)])]))

(defn route-length-km-field
  [{:keys [tr geoms on-change] :as props}]
  [:> Grid {:container true :wrap "nowrap"}
   [:> Grid {:item true :style {:flex-grow 1}}
    [:> FormGroup
     [text-fields/text-field (dissoc props :geoms :tr)]]]
   [:> Grid {:item true}
    [:> IconButton
     {:title (tr :map/calculate-route-length)
      :on-click #(-> geoms geom/calculate-length-km on-change)}
     [:> Calculator]]]])

(defn area-km2-field
  [{:keys [tr geoms on-change] :as props}]
  [:> Grid {:container true :wrap "nowrap"}
   [:> Grid {:item true :style {:flex-grow 1}}
    [:> FormGroup
     [text-fields/text-field (dissoc props :geoms)]]]
   [:> Grid {:item true}
    [:> IconButton
     {:title (tr :map/calculate-area)
      :on-click #(-> geoms geom/calculate-area-km2 on-change)}
     [:> Calculator]]]])

;; TODO: This can replace the previous two cases also
(defn calculate-field
  [{:keys [on-change calculate-fn calculate-label]}
   children]
  [:> Grid
   {:container true
    :wrap "nowrap"}
   [:> FormGroup
    {:sx {:flexGrow 1
          :justify-content "center"}}
    children]
   [:> Grid {:item true}
    [:> IconButton
     {:title calculate-label
      :on-click (fn [_e]
                  (on-change (calculate-fn)))}
     [:> Calculator]]]])

(defn show-calc? [k geom-type]
  (and (= :route-length-km k) (#{"LineString"} geom-type)))

(defn show-area-calc? [k geom-type]
  (and (= :area-km2 k) (#{"Polygon"} geom-type)))

(defn show-area-m2-calc? [k geom-type]
  (and (= :area-m2 k) (#{"Polygon"} geom-type)))

(defn area-m2-field
  [{:keys [tr geoms on-change] :as props}]
  [:> Grid {:container true :wrap "nowrap"}
   [:> Grid {:item true :style {:flex-grow 1}}
    [:> FormGroup
     [text-fields/text-field (dissoc props :geoms :tr)]]]
   [:> Grid {:item true}
    [:> IconButton
     {:title (tr :map/calculate-area)
      :on-click #(-> geoms geom/calculate-area-m2 on-change)}
     [:> Calculator]]]])

(defn pools-field
  [{:keys [tr read-only? width]}]
  (let [dialogs (<== [::hall/dialogs])
        add-data (<== [:lipas.ui.sports-sites.subs/new-site-data])
        data (if add-data
               {:edit-data add-data}
               (<== [:lipas.ui.map.subs/selected-sports-site]))
        max-width (<== [:lipas.ui.map.subs/drawer-width width])
        lipas-id (-> data :edit-data :lipas-id)]
    [:<>
     (when (-> dialogs :pool :open?)
       [pools/dialog {:tr tr :lipas-id lipas-id}])

     (if read-only?
       [:<>
        [pools/read-only-table
         {:tr tr
          :items (-> data :display-data :pools)}]
        [:span {:style {:margin-top "1em"}}]]
       [pools/table
        {:tr tr
         :add-btn-size "small"
         :items (-> data :edit-data :pools)
         :max-width max-width
         :lipas-id (-> data :edit-data :lipas-id)}])]))

(defn slides-field
  [{:keys [tr read-only? width]}]
  (let [dialogs (<== [::hall/dialogs])
        add-data (<== [:lipas.ui.sports-sites.subs/new-site-data])
        data (if add-data
               {:edit-data add-data}
               (<== [:lipas.ui.map.subs/selected-sports-site]))
        max-width (<== [:lipas.ui.map.subs/drawer-width width])
        lipas-id (-> data :edit-data :lipas-id)]
    [:<>
     (when (-> dialogs :slide :open?)
       [slides/dialog {:tr tr :lipas-id lipas-id}])

     (if read-only?
       [:<>
        [slides/read-only-table
         {:tr tr
          :items (-> data :display-data :slides)}]
        [:span {:style {:margin-top "1em"}}]]
       [slides/table
        {:tr tr
         :add-btn-size "small"
         :items (-> data :edit-data :slides)
         :max-width max-width
         :lipas-id (-> data :edit-data :lipas-id)}])]))

(defn space-divisible-field
  [{:keys [value label helper-text tooltip on-change spec disabled?]}]
  (r/with-let [checkbox-state (r/atom (some? value))]
    [:<>
     [checkboxes/checkbox
      {:label label
       :tooltip tooltip
       :value @checkbox-state
       :on-change #(reset! checkbox-state %)}]
     (when @checkbox-state
       [text-fields/text-field
        {:value value
         :label helper-text
         :disabled disabled?
         #_#_:tooltip tooltip
         :spec spec
         :type "number"
         :on-change on-change}])]))

;; Used from activities -> lipas-property now
;; Regular perustiedot uses the properties-form directly, which doesn't use this
(defn make-prop-field
  [{:keys [tr prop-k read-only? label description value set-field
           problems? geom-type geoms]}]
  (let [locale (tr)
        prop-type (<== [::subs/prop-type prop-k])
        spec (get prop-types/schemas prop-k)
        disabled? read-only?
        label (or label (get-in prop-type [:name locale]))
        helper-text (get-in prop-type [:helper-text locale])
        tooltip (or description (get-in prop-type [:description locale]))
        data-type (get prop-type :data-type)
        on-change set-field
        k prop-k]

    (cond
      (material-field? k) [surface-material-selector
                           {:tr tr
                            :multi? (= :surface-material k)
                            :disabled disabled?
                            :tooltip tooltip
                            :spec spec
                            :label label
                            :value value
                            :on-change on-change}]
      (retkikartta? k) [retkikartta-field
                        {:tr tr
                         :value value
                         :on-change on-change
                         :tooltip tooltip
                         :problems? problems?}]
      (show-calc? k geom-type) [route-length-km-field
                                {:tr tr
                                 :value value
                                 :type "number"
                                 :spec spec
                                 :label label
                                 :tooltip tooltip
                                 :geoms geoms
                                 :on-change on-change}]
      (show-area-calc? k geom-type) [area-km2-field
                                     {:tr tr
                                      :value value
                                      :type "number"
                                      :spec spec
                                      :label label
                                      :tooltip tooltip
                                      :geoms geoms
                                      :on-change on-change}]
      (show-area-m2-calc? k geom-type) [area-m2-field
                                        {:tr tr
                                         :value value
                                         :type "number"
                                         :spec spec
                                         :label label
                                         :tooltip tooltip
                                         :geoms geoms
                                         :on-change on-change}]

      (= :space-divisible k) [space-divisible-field
                              {:tr tr
                               :value value
                               :helper-text helper-text
                               :type "number"
                               :spec spec
                               :label label
                               :tooltip tooltip
                               :geoms geoms
                               :on-change on-change}]

      (= "boolean" data-type) [checkboxes/checkbox
                               {:value value
                                :label label
                                :tooltip tooltip
                                :disabled disabled?
                                :on-change on-change}]

      (= "enum" data-type k) [selects/select
                              {:items (:opts prop-type)
                               :deselect? true
                               :value value
                               :helper-text tooltip
                               :label label
                               :disabled disabled?
                               :value-fn first
                               :on-change on-change
                               :label-fn (comp locale :name second)}]

      (= "enum-coll" data-type k) [selects/multi-select
                                   {:items (:opts prop-type)
                                    :deselect? true
                                    :value value
                                    :helper-text tooltip
                                    :on-change on-change
                                    :label label
                                    :disabled disabled?
                                    :value-fn first
                                    :label-fn (comp locale :name second)}]

      :else [text-fields/text-field
             {:value value
              :label label
              :disabled disabled?
              :tooltip tooltip
              :spec spec
              :type (when (#{"numeric" "integer"} data-type)
                      "number")
              :on-change on-change}])))

;; TODO refactor to use `make-prop-field` function above
(defn properties-form
  [{:keys [tr edit-data editing? display-data type-code on-change read-only?
           key geoms geom-type problems? width pools fields]}]
  (let [locale (tr)
        types-props (<== [::subs/types-props type-code])
        ;; One-off derivation from the structured floorball fields data
        ;; (Olosuhteet tab). Only props flagged :derivable? in the type
        ;; registry participate; the props stay editable after deriving.
        derived-props (select-keys
                        (floorball-data/derive-props fields)
                        (for [[prop-k prop] types-props
                              :when (:derivable? prop)]
                          prop-k))]
    (into
      [forms/form
       {:key key
        :read-only? read-only?}

       (when (and editing? read-only?)
         [:> Alert
          {:severity "info"}
          (tr :lipas.sports-site/no-permission-tab)])

       (when (and (not read-only?) (seq derived-props))
         [:> Alert
          {:severity "info"
           :action (r/as-element
                     [:> Button
                      {:color "inherit"
                       :size "small"
                       :on-click (fn [_]
                                   (doseq [[k v] derived-props]
                                     (on-change k v)))}
                      (tr :lipas.floorball/derive-button)])}
          (tr :lipas.floorball/derive-info)])

      ;; Swimming halls
       (when (#{3110 3130} type-code)
         [:<>

         ;; Pools
          [:> Typography {:variant "body2" :sx {:font-weight 600}}
           (tr :lipas.swimming-pool.pools/headline)]
          [pools-field
           {:tr tr
            :width width
            :read-only? read-only?}]

         ;; Slides
          [:> Typography {:variant "body2" :sx {:font-weight 600}}
           (tr :lipas.swimming-pool.slides/headline)]
          [slides-field
           {:tr tr
            :width width
            :read-only? read-only?}]])]

      (sort-by
        (juxt (comp - :priority) #(or (:sort %) (:label %)))

        (into
          (for [[k v] types-props
                :let [label (-> types-props k :name locale)
                      helper-text (-> types-props k :helper-text locale)
                      data-type (:data-type v)
                      tooltip (-> v :description locale)
                      spec (get prop-types/schemas k)
                      value (-> edit-data k)
                      on-change #(on-change k %)
                      derived-v (get derived-props k)]]
            {:label label
             :value (-> display-data k)
             :priority (:priority v)
          ;; TODO Could be nicer with a multi-method
             :form-field
             (let [field
                   (cond
                     (material-field? k) [surface-material-selector
                                          {:tr tr
                                           :multi? (= :surface-material k)
                                           :tooltip tooltip
                                           :spec spec
                                           :label label
                                           :value value
                                           :on-change on-change}]
                     (retkikartta? k) [retkikartta-field
                                       {:tr tr
                                        :value value
                                        :on-change on-change
                                        :tooltip tooltip
                                        :problems? problems?}]
                     (show-calc? k geom-type) [route-length-km-field
                                               {:tr tr
                                                :value value
                                                :type "number"
                                                :spec spec
                                                :label label
                                                :tooltip tooltip
                                                :geoms geoms
                                                :on-change on-change}]
                     (show-area-calc? k geom-type) [area-km2-field
                                                    {:tr tr
                                                     :value value
                                                     :type "number"
                                                     :spec spec
                                                     :label label
                                                     :tooltip tooltip
                                                     :geoms geoms
                                                     :on-change on-change}]
                     (show-area-m2-calc? k geom-type) [area-m2-field
                                                       {:tr tr
                                                        :value value
                                                        :type "number"
                                                        :spec spec
                                                        :label label
                                                        :tooltip tooltip
                                                        :geoms geoms
                                                        :on-change on-change}]

                     (= :space-divisible k) [space-divisible-field
                                             {:tr tr
                                              :value value
                                              :type "number"
                                              :helper-text helper-text
                                              :spec spec
                                              :label label
                                              :tooltip tooltip
                                              :geoms geoms
                                              :on-change on-change}]

                     (= "boolean" data-type) [checkboxes/checkbox
                                              {:value value
                                               :tooltip tooltip
                                               :on-change on-change}]

                     (= "enum" data-type) [selects/select
                                           {:items (:opts v)
                                            :deselect? true
                                            :value value
                                            :helper-text tooltip
                                            :label label
                                            :on-change on-change
                                            :value-fn first
                                            :label-fn (comp locale :label second)}]

                     (= "enum-coll" data-type) [autocompletes/autocomplete
                                                {:multi? true
                                                 :items (:opts v)
                                                 :deselect? true
                                                 :value value
                                                 :helper-text tooltip
                                                 :on-change on-change
                                                 :label label
                                                 :value-fn first
                                                 :label-fn (comp locale :label second)}]
                     :else
                     (let [el [text-fields/text-field
                               {;; form ->field adds the :label, but that doesn't work
                                ;; for text-field wrapped inside calculate-field.
                                ;; just add it directly here.
                                :label label
                                :value value
                                :tooltip tooltip
                                :spec spec
                                :type (when (#{"numeric" "integer"} data-type)
                                        "number")
                                :on-change on-change}]]
                       ;; Add (wrap the text field) the calculator button for specified cases
                       (cond
                         (and (#{3110 3130} type-code)
                              (#{:swimming-pool-count :pool-water-area-m2} k))
                         [calculate-field
                          {:on-change on-change
                           :calculate-label (case k
                                              :swimming-pool-count (tr :map/calculate-count)
                                              :pool-water-area-m2 (tr :map/calculate-area))
                           :calculate-fn (case k
                                           :swimming-pool-count
                                           (fn []
                                             (count pools))
                                           :pool-water-area-m2
                                           (fn []
                                             (->> pools
                                                  vals
                                                  (map :area-m2)
                                                  (reduce + 0))))}
                          el]

                         :else el)))]
               ;; One-off derive from the floorball fields data; the prop
               ;; stays editable after filling.
               (if (some? derived-v)
                 [calculate-field
                  {:on-change on-change
                   :calculate-label (tr :lipas.floorball/derive-button)
                   :calculate-fn (fn [] derived-v)}
                  field]
                 field))})

          (concat
        ;; Ice stadium special props
            (when (#{2510 2520} type-code)
              (let [data (<== [:lipas.ui.map.subs/selected-sports-site])
                    lipas-id (-> data :display-data :lipas-id)
                    on-change (fn [n k v] (if lipas-id
                                           ;; Existing site
                                            (==> [::events/edit-field lipas-id [:rinks n k] v])
                                            (==> [::events/edit-new-site-field [:rinks n k] v])))
                    edit-data (or (-> data :edit-data)
                                  (<== [:lipas.ui.sports-sites.subs/new-site-data]))
                    display-data (-> data :display-data)]

                [;; Rink 1 width
                 {:label (tr :lipas.ice-stadium.rinks/rink1-width)
                  #_#_:sort "1A"
                  :priority 89
                  :value (get-in display-data [:rinks 0 :width-m])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 0 :width-m])
                    :spec ice-schema/rink-width-m
                    :on-change #(on-change 0 :width-m %)}]}

             ;; Rink 1 length
                 {:label (tr :lipas.ice-stadium.rinks/rink1-length)
                  #_#_:sort "1B"
                  :priority 89
                  :value (get-in display-data [:rinks 0 :length-m])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 0 :length-m])
                    :spec ice-schema/rink-length-m
                    :on-change #(on-change 0 :length-m %)}]}

             ;; Rink 1 area m2
                 {:label (tr :lipas.ice-stadium.rinks/rink1-area-m2)
                  #_#_:sort "1C"
                  :priority 88
                  :value (get-in display-data [:rinks 0 :area-m2])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 0 :area-m2])
                    :spec ice-schema/rink-area-m2
                    :on-change #(on-change 0 :area-m2 %)}]}

             ;; Rink 2 width
                 {:label (tr :lipas.ice-stadium.rinks/rink2-width)
                  #_#_:sort "2A"
                  :priority 87
                  :value (get-in display-data [:rinks 1 :width-m])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 1 :width-m])
                    :spec ice-schema/rink-width-m
                    :on-change #(on-change 1 :width-m %)}]}

             ;; Rink 2 length
                 {:label (tr :lipas.ice-stadium.rinks/rink2-length)
                  #_#_:sort "2B"
                  :priority 87
                  :value (get-in display-data [:rinks 1 :length-m])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 1 :length-m])
                    :spec ice-schema/rink-length-m
                    :on-change #(on-change 1 :length-m %)}]}

             ;; Rink 2 area m2
                 {:label (tr :lipas.ice-stadium.rinks/rink2-area-m2)
                  #_#_:sort "2C"
                  :priority 86
                  :value (get-in display-data [:rinks 1 :area-m2])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 1 :area-m2])
                    :spec ice-schema/rink-area-m2
                    :on-change #(on-change 1 :area-m2 %)}]}

             ;; Rink 3 width
                 {:label (tr :lipas.ice-stadium.rinks/rink3-width)
                  #_#_:sort "3A"
                  :priority 84
                  :value (get-in display-data [:rinks 2 :width-m])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 2 :width-m])
                    :spec ice-schema/rink-width-m
                    :on-change #(on-change 2 :width-m %)}]}

;; Rink 3 length
                 {:label (tr :lipas.ice-stadium.rinks/rink3-length)
                  #_#_:sort "3B"
                  :priority 84
                  :value (get-in display-data [:rinks 2 :length-m])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 2 :length-m])
                    :spec ice-schema/rink-length-m
                    :on-change #(on-change 2 :length-m %)}]}

             ;; Rink 3 area m2
                 {:label (tr :lipas.ice-stadium.rinks/rink3-area-m2)
                  #_#_:sort "3C"
                  :priority 83
                  :value (get-in display-data [:rinks 2 :area-m2])
                  :form-field
                  [text-fields/text-field
                   {:adornment "m"
                    :type "number"
                    :value (get-in edit-data [:rinks 2 :area-m2])
                    :spec ice-schema/rink-area-m2
                    :on-change #(on-change 2 :area-m2 %)}]}]))

;; Swimming pool special props
            (when (#{3110 3130} type-code)
          ;; Platforms
              (let [data (<== [:lipas.ui.map.subs/selected-sports-site])
                    lipas-id (-> data :display-data :lipas-id)
                    on-change (fn [k v] (==> [::events/edit-field lipas-id [:facilities k] v]))
                    edit-data (-> data :edit-data :facilities)
                    display-data (-> data :display-data :facilities)]
                [;; Platforms 1m count
                 {:label (tr :lipas.swimming-pool.facilities/platforms-1m-count)
                  :sort "1"
                  :value (-> display-data :platforms-1m-count)
                  :form-field
                  [text-fields/text-field
                   {:adornment (tr :units/pcs)
                    :type "number"
                    :value (-> edit-data :platforms-1m-count)
                    :spec pools-schema/platforms-count
                    :on-change #(on-change :platforms-1m-count %)}]}
             ;; Platforms 3m count
                 {:label (tr :lipas.swimming-pool.facilities/platforms-3m-count)
                  :sort "2"
                  :value (-> display-data :platforms-3m-count)
                  :form-field
                  [text-fields/text-field
                   {:adornment (tr :units/pcs)
                    :type "number"
                    :value (-> edit-data :platforms-3m-count)
                    :spec pools-schema/platforms-count
                    :on-change #(on-change :platforms-3m-count %)}]}

             ;; Platforms 5m count
                 {:label (tr :lipas.swimming-pool.facilities/platforms-5m-count)
                  :value (-> display-data :platforms-5m-count)
                  :sort "3"
                  :form-field
                  [text-fields/text-field
                   {:adornment (tr :units/pcs)
                    :type "number"
                    :value (-> edit-data :platforms-5m-count)
                    :spec pools-schema/platforms-count
                    :on-change #(on-change :platforms-5m-count %)}]}

             ;; Platforms 7.5m count
                 {:label (tr :lipas.swimming-pool.facilities/platforms-7.5m-count)
                  :value (-> display-data :platforms-7.5m-count)
                  :sort "4"
                  :form-field
                  [text-fields/text-field
                   {:adornment (tr :units/pcs)
                    :type "number"
                    :value (-> edit-data :platforms-7.5m-count)
                    :spec pools-schema/platforms-count
                    :on-change #(on-change :platforms-7.5m-count %)}]}

             ;; Platforms 10m count
                 {:label (tr :lipas.swimming-pool.facilities/platforms-10m-count)
                  :value (-> display-data :platforms-10m-count)
                  :sort "5"
                  :form-field
                  [text-fields/text-field
                   {:adornment (tr :units/pcs)
                    :type "number"
                    :value (-> edit-data :platforms-10m-count)
                    :spec pools-schema/platforms-count
                    :on-change #(on-change :platforms-10m-count %)}]}]))))))))

(defn contacts-report [{:keys [tr types]}]
  (let [locale (tr)
        sites (<== [::subs/sites-list locale types])
        headers [[:name (tr :lipas.sports-site/name)]
                 [:city (tr :lipas.location/city)]
                 [:type (tr :lipas.sports-site/type)]
                 [:address (tr :lipas.location/address)]
                 [:postal-code (tr :lipas.location/postal-code)]
                 [:postal-office (tr :lipas.location/postal-office)]
                 [:email (tr :lipas.sports-site/email-public)]
                 [:phone-number (tr :lipas.sports-site/phone-number)]
                 [:www (tr :lipas.sports-site/www)]]]
    [:> Grid {:container true}
     [:> Grid {:item true :xs 12}
      [:> Paper
       [:> Typography {:color "secondary" :style {:padding "1em"} :variant "h5"}
        (tr :reports/contacts)]
       [buttons/download-button
        {:style {:margin-left "1.5em"}
         :on-click #(==> [::events/download-contacts-report sites headers])
         :label (tr :actions/download)}]
       [:> Grid {:item true}
        [tables/table
         {:headers headers
          :sort-fn :city
          :items sites}]]]]]))

(defn delete-dialog [{:keys [tr lipas-id on-close]}]
  (r/with-let [remind? (r/atom false)]
    (let [locale (tr)
          data (<== [::subs/latest-rev lipas-id])
          statuses (<== [::subs/delete-statuses])
          status (<== [::subs/selected-delete-status])
          year (<== [::subs/selected-delete-year])
          can-publish? (<== [:lipas.ui.user.subs/permission-to-publish? lipas-id])
          draft? (not can-publish?)
          temporary? (= "out-of-service-temporarily" status)]

      [dialogs/dialog
       {:title (tr :lipas.sports-site/delete (:name data))
        :cancel-label (tr :actions/cancel)
        :on-close on-close
        :save-enabled? (some? status)
        :on-save (fn []
                   (==> [::events/delete data status year draft?
                         (when (and temporary? @remind?)
                           (tr :reminders/placeholder (:name data)
                               (-> js/window .-location .-href)))])
                   (on-close))
        :save-label (tr :actions/delete)}

       [:> FormGroup
        [selects/select
         {:label (tr :lipas.sports-site/delete-reason)
          :required true
          :value status
          :items statuses
          :on-change #(==> [::events/select-delete-status %])
          :value-fn first
          :label-fn (comp locale second)}]

        (when (= "out-of-service-permanently" status)
          [selects/year-selector
           {:label (tr :time/year)
            :value year
            :on-change #(==> [::events/select-delete-year %])}])

      ;; A temporary closure is easily forgotten: offer a reminder to check
      ;; whether the facility is open again.
        (when temporary?
          [checkboxes/checkbox
           {:label (tr :reminders/remind-after-closing)
            :value @remind?
            :on-change #(reset! remind? %)}])

      ;; If this facility is integrated to PTV, a permanently-out / incorrect-data
      ;; deletion also archives the PTV service-location: at once when the user
      ;; manages PTV for the site's municipality, otherwise once a PTV manager
      ;; does it (D2). Surface it here, where the user is consciously marking
      ;; the facility gone.
        (when (and (contains? #{"out-of-service-permanently" "incorrect-data"} status)
                   (ptv-data/is-sent-to-ptv? data))
          [:> Alert {:severity "info" :sx #js {:mt 2}}
           (tr (if (<== [:lipas.ui.user.subs/check-privilege
                         {:city-code (-> data :location :city :city-code)} :ptv/manage])
                 :ptv/delete-will-archive
                 :ptv/delete-waits-for-archive))])]])))

(defn site-view [{:keys [title on-close close-label bottom-actions lipas-id]}
                 & contents]
  (let [tr (<== [:lipas.ui.subs/translator])
        delete-dialog-open? (<== [::subs/delete-dialog-open?])]

    [:> Grid {:container true :style {:background-color mui/gray1}}
     [:> Grid {:item true :xs 12 :style {:padding "8px 8px 0px 8px"}}

      (when delete-dialog-open?
        [delete-dialog
         {:tr tr
          :lipas-id lipas-id
          :on-close #(==> [::events/toggle-delete-dialog])}])

      [:> Paper {:style {:background-color "#fff"}}

       ;; Site name
       [:> Toolbar {:disable-gutters true}
        [:> Tooltip {:title (or close-label "")}
         [:> IconButton
          {:on-click on-close :style {:margin-left "0.5em" :margin-right "0.4em"}}

          ;; "back to listing" button
          [:> Icon {:color :primary}
           "arrow_back_ios"]]]
        [:> Typography {:style {:color mui/primary} :variant "h4"}
         title]]]]

     ;; Contents
     (into
       [:> Grid {:item true :xs 12 :style {:padding 8}}]
       contents)

     ;; Floating actions
     [layouts/floating-container {:right 24 :bottom 16 :background-color "transparent"}
      (into
        [:> Grid
         {:container true :align-items "center" :spacing 1}]
        (for [c bottom-actions
              :when (some? c)]
          [:> Grid {:item true}
           c]))]

     ;; Small footer on top of which floating container may scroll
     [:> Grid
      {:item true :xs 12 :style {:height "5em" :background-color mui/gray1}}]]))

(defn elevation-profile
  [{:keys [lipas-id]}]
  (r/with-let [selected-segment (r/atom 0)]
    (let [tr (<== [:lipas.ui.subs/translator])
          elevation (<== [::subs/elevation lipas-id])
          stats (<== [::subs/elevation-stats lipas-id])
          curr-stats (nth stats @selected-segment)
          labels {:distance-m (tr :sports-site.elevation-profile/distance-from-start-m)
                  :distance-km (tr :sports-site.elevation-profile/distance-from-start-km)
                  :elevation-m (tr :sports-site.elevation-profile/height-from-sea-level-m)}
          data (nth elevation @selected-segment)
          ;; Every segment to the same scale, so that they can be compared
          elevations (->> elevation (mapcat identity) (keep :elevation-m))]
      [:> Grid {:container true :spacing 2}
       [:> Grid {:item true :xs 12}
        [:> Grid
         {:container true
          :wrap "nowrap"
          :spacing 2
          :justify-content "flex-end"
          :align-items "center"}
         [:> Grid {:item true}
          [selects/select
           {:items (range 0 (count elevation))
            :style {:min-width "120px"}
            :value @selected-segment
            :value-fn identity
            :label-fn (fn [n] (tr :sports-site.elevation-profile/segment (inc n)))
            :sort-fn identity
            :on-change (fn [i] (reset! selected-segment i))}]]
         [:> Grid {:item true}
          [:> IconButton
           {:disabled (= 0 @selected-segment)
            :on-click #(swap! selected-segment (fn [n] (max 0 (dec n))))}
           [:> Icon "navigate_before"]]
          [:> IconButton
           {:disabled (= @selected-segment (dec (count elevation)))
            :on-click #(swap! selected-segment (fn [n] (min (dec (count elevation)) (inc n))))}
           [:> Icon "navigate_next"]]]]]

       [:> Grid {:item true :xs 12}
        ;; recharts lives in the lazy :charts module
        [lazy/lazy-view {:loadable lazy/elevation-area-chart}
         {:data data
          :labels labels
          :elevation-range (when (seq elevations)
                             [(apply min elevations) (apply max elevations)])
          :on-hover (fn [segment-data]
                      (==> [:lipas.ui.map.events/show-elevation-marker
                            (clj->js segment-data)]))
          :on-leave (fn []
                      (==> [:lipas.ui.map.events/hide-elevation-marker]))}]]

       ;; Total ascend / descend
       [:> Grid {:item true :xs 12}
        [:> Table {:size "medium"}
         [:> TableBody
          [:> TableRow
           [:> TableCell (tr :sports-site.elevation-profile/total-ascend)]
           [:> TableCell (str (-> curr-stats :ascend-m utils/round-safe) "m")]]
          [:> TableRow
           [:> TableCell (tr :sports-site.elevation-profile/total-descend)]
           [:> TableCell (str (-> curr-stats :descend-m utils/round-safe) "m")]]]]]

       ;; landing bay for fabs
       [:> Grid {:item true :xs 12 :style {:height "3em"}}]])))
