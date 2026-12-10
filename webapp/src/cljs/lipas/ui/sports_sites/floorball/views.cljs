(ns lipas.ui.sports-sites.floorball.views
  (:require ["@mui/material/Alert$default" :as Alert]
            ["@mui/material/FormGroup$default" :as FormGroup]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/InputAdornment$default" :as InputAdornment]
            ["@mui/material/Tooltip$default" :as Tooltip]
            ["@mui/material/Typography$default" :as Typography]
            ["mdi-material-ui/Calculator$default" :as Calculator]
            [lipas.roles :as roles]
            [lipas.schema.common :as common-schema]
            [lipas.schema.sports-sites.circumstances :as circumstances-schema]
            [lipas.schema.sports-sites.fields :as fields-schema]
            [lipas.ui.components.checkboxes :as checkboxes]
            [lipas.ui.components.dialogs :as dialogs]
            [lipas.ui.components.form-table :as form-table]
            [lipas.ui.components.forms :as forms]
            [lipas.ui.components.misc :as misc]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.components.tables :as tables]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.sports-sites.floorball.events :as events]
            [lipas.ui.sports-sites.floorball.subs :as subs]
            [lipas.ui.user.subs :as user-subs]
            [lipas.ui.utils :as utils :refer [<== ==>]]
            [re-frame.core :as rf]
            [reagent.core :as r]))

(defn surface-area-field
  [{:keys [on-change value] :as props}]
  (let [tr                         (<== [:lipas.ui.subs/translator])
        {:keys [width-m length-m]} (<== [::subs/dialog-data :field])]
    [:> FormGroup
     [text-fields/text-field
      (merge props
             {:InputLabelProps {:shrink (number? value)}
              :InputProps
              {:endAdornment
               (r/as-element
                 [:> InputAdornment
                  {:position "end"}
                  [:> Tooltip {:title (tr :lipas.floorball/calculate-area)}
                   [:> IconButton
                    {:disabled (not (and (number? width-m) (number? length-m)))
                     :on-click #(on-change (* width-m length-m))}
                    [:> Calculator]]]
                  [:> Typography {:variant "body1" :color "textSecondary"}
                   "m²"]])}})]]))

(defn field-form
  [{:keys [tr read-only? view-all-fields? on-change edit-data display-data]}]
  (let [locale                (tr)
        field-types           (<== [:lipas.ui.sports-sites.subs/field-types])
        surface-materials     (<== [::subs/field-surface-materials])
        floor-elasticity      (<== [::subs/floor-elasticity])
        audience-stand-access (<== [::subs/audience-stand-access])]
    [forms/form
     {:read-only? read-only?}

     ;; Kentän tyyppi
     {:label (tr :lipas.floorball/field-type)
      :value (-> display-data :type)
      :form-field
      [selects/select
       {:items     field-types
        :label-fn  (comp locale second)
        :value-fn  first
        :value     (-> edit-data :type)
        :on-change #(on-change :type %)}]}

     ;; Kentän nimi
     {:label (tr :lipas.floorball/field-name)
      :value (-> display-data :name)
      :form-field
      [text-fields/text-field
       {:type      "text"
        :spec      fields-schema/field-name
        :value     (-> edit-data :name)
        :on-change #(on-change :name %)}]}

     ;; Kentän pituus (m)
     {:label (tr :lipas.floorball/field-length-m)
      :value (-> display-data :length-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :length-m)
        :on-change #(on-change :length-m %)}]}

     ;; Kentän leveys (m)
     {:label (tr :lipas.floorball/field-width-m)
      :value (-> display-data :width-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :width-m)
        :on-change #(on-change :width-m %)}]}

     ;; Kentän pinta-ala (m2)
     {:label (tr :lipas.floorball/field-surface-area-m2)
      :value (-> display-data :surface-area-m2)
      :form-field
      [surface-area-field
       {:type          "number"
        :spec          common-schema/number
        #_#_:adornment "m²"
        :value         (-> edit-data :surface-area-m2)
        :width         (-> edit-data :width-m)
        :length        (-> edit-data :length-m)
        :on-change     #(on-change :surface-area-m2 %)}]}

     ;; Kentän minimikorkeus(m)
     {:label (tr :lipas.floorball/field-minimum-height-m)
      :value (-> display-data :minimum-height-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :minimum-height-m)
        :on-change #(on-change :minimum-height-m %)}]}

     ;; Kiinteä lattiamateriaali
     {:label (tr :lipas.floorball/surface-material)
      :value (-> display-data :surface-material)
      :form-field
      [selects/select
       {:items     surface-materials
        :value-fn  first
        :label-fn  (comp locale second)
        :value     (-> edit-data :surface-material)
        :on-change #(on-change :surface-material %)}]}

     ;; Lattian jousto-ominaisuudet
     {:label (tr :lipas.floorball/floor-elasticity)
      :value (-> display-data :floor-elasticity)
      :form-field
      [selects/select
       {:type      "number"
        :items     floor-elasticity
        :value-fn  first
        :label-fn  (comp locale second)
        :value     (-> edit-data :floor-elasticity)
        :on-change #(on-change :floor-elasticity %)}]}

     ;; Merkki, jos tiedossa(Taraflex, Pulastic, tms.)
     {:label (tr :lipas.floorball/surface-material-product)
      :value (-> display-data :surface-material-product)
      :form-field
      [text-fields/text-field
       {:type      "text"
        :spec      fields-schema/field-name
        :value     (-> edit-data :surface-material-product)
        :on-change #(on-change :surface-material-product %)}]}

     ;; Lattian väri
     {:label (tr :lipas.floorball/surface-material-color)
      :value (-> display-data :surface-material-color)
      :form-field
      [text-fields/text-field
       {:type      "text"
        :spec      fields-schema/field-name
        :value     (-> edit-data :surface-material-color)
        :on-change #(on-change :surface-material-color %)}]}

     ;; Valaistus, kulma 1/1
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-corner-1-1-lux)
        :value (-> display-data :lighting-corner-1-1-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :value     (-> edit-data :lighting-corner-1-1-lux)
          :on-change #(on-change :lighting-corner-1-1-lux %)}]})

     ;; Valaistus, kulma 1/2
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-corner-1-2-lux)
        :value (-> display-data :lighting-corner-1-2-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :adornment "lux"
          :value     (-> edit-data :lighting-corner-1-2-lux)
          :on-change #(on-change :lighting-corner-1-2-lux %)}]})

     ;; Valaistus, maali 1
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-goal-1-lux)
        :value (-> display-data :lighting-goal-1-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :adornment "lux"
          :value     (-> edit-data :lighting-goal-1-lux)
          :on-change #(on-change :lighting-goal-1-lux %)}]})

     ;; Valaistus, keskipiste
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-center-point-lux)
        :value (-> display-data :lighting-center-point-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :adornment "lux"
          :value     (-> edit-data :lighting-center-point-lux)
          :on-change #(on-change :lighting-center-point-lux %)}]})

     ;; Valaistus, kulma 2/1
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-corner-2-1-lux)
        :value (-> display-data :lighting-corner-2-1-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :adornment "lux"
          :value     (-> edit-data :lighting-corner-2-1-lux)
          :on-change #(on-change :lighting-corner-2-1-lux %)}]})

     ;; Valaistus, kulma 2/2
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-corner-2-2-lux)
        :value (-> display-data :lighting-corner-2-2-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :adornment "lux"
          :value     (-> edit-data :lighting-corner-2-2-lux)
          :on-change #(on-change :lighting-corner-2-2-lux %)}]})

     ;; Valaistus, maali 2
     (when view-all-fields?
       {:label (tr :lipas.floorball/lighting-goal-2-lux)
        :value (-> display-data :lighting-goal-2-lux)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      fields-schema/lighting-lux
          :adornment "lux"
          :value     (-> edit-data :lighting-goal-2-lux)
          :on-change #(on-change :lighting-goal-2-lux %)}]})

     ;; Valaistus keskiarvo
     {:label (tr :lipas.floorball/lighting-average-lux)
      :value (-> display-data :lighting-average-lux)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      fields-schema/lighting-lux
        :adornment "lux"
        :value     (-> edit-data :lighting-average-lux)
        :on-change #(on-change :lighting-average-lux %)}]}

     ;; Turva-alue pääty 1
     {:label (tr :lipas.floorball/safety-area-end-1-m)
      :value (-> display-data :safety-area-end-1-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :safety-area-end-1-m)
        :on-change #(on-change :safety-area-end-1-m %)}]}

     ;; Turva-alue pääty 2
     {:label (tr :lipas.floorball/safety-area-end-2-m)
      :value (-> display-data :safety-area-end-2-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :safety-area-end-2-m)
        :on-change #(on-change :safety-area-end-2-m %)}]}

     ;; Turva-alue sivu 1
     {:label (tr :lipas.floorball/safety-area-side-1-m)
      :value (-> display-data :safety-area-side-1-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :safety-area-side-1-m)
        :on-change #(on-change :safety-area-side-1-m %)}]}

     ;; Turva-alue sivu 2
     {:label (tr :lipas.floorball/safety-area-side-2-m)
      :value (-> display-data :safety-area-side-2-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :safety-area-side-2-m)
        :on-change #(on-change :safety-area-side-2-m %)}]}

     ;; Kaukalon merkki
     {:label (tr :lipas.floorball/rink-product)
      :value (-> display-data :rink-product)
      :form-field
      [text-fields/text-field
       {:type      "text"
        :spec      fields-schema/field-name
        :value     (-> edit-data :rink-product)
        :on-change #(on-change :rink-product %)}]}

     ;; Kaukalon väri
     {:label (tr :lipas.floorball/rink-color)
      :value (-> display-data :rink-color)
      :form-field
      [text-fields/text-field
       {:type          "text"
        :spec          fields-schema/field-name
        #_#_:adornment (tr :units/hours-per-day)
        :value         (-> edit-data :rink-color)
        :on-change     #(on-change :rink-color %)}]}

     ;; Katsomokapasiteetti yhteensä
     {:label (tr :lipas.floorball/stands-total-capacity-person)
      :value (-> display-data :stands-total-capacity-person)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      fields-schema/capacity-person
        :value     (-> edit-data :stands-total-capacity-person)
        :on-change #(on-change :stands-total-capacity-person %)}]}

     ;; Istumapaikat
     {:label (tr :lipas.floorball/seating-area-capacity-person)
      :value (-> display-data :seating-area-capacity-person)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      fields-schema/capacity-person
        :value     (-> edit-data :seating-area-capacity-person)
        :on-change #(on-change :seating-area-capacity-person %)}]}

     ;; Seisomapaikat
     {:label (tr :lipas.floorball/standing-area-capacity-person)
      :value (-> display-data :standing-area-capacity-person)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      fields-schema/capacity-person
        :value     (-> edit-data :standing-area-capacity-person)
        :on-change #(on-change :standing-area-capacity-person %)}]}

     ;; Invapaikat
     {:label (tr :lipas.floorball/accessible-seating-capacity-person)
      :value (-> display-data :accessible-seating-capacity-person)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      fields-schema/capacity-person
        :value     (-> edit-data :accessible-seating-capacity-person)
        :on-change #(on-change :accessible-seating-capacity-person %)}]}

     ;; Tulostaulu näkyy vaihtopenkeille
     (when view-all-fields?
       {:label (tr :lipas.floorball/scoreboard-visible-to-benches)
        :value (-> display-data :scoreboard-visible-to-benches?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :scoreboard-visible-to-benches?)
          :on-change #(on-change :scoreboard-visible-to-benches? %)}]})

     ;; Tulostaulu näkyy toimitsijapöydälle (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/scoreboard-visible-to-officials)
        :value (-> display-data :scoreboard-visible-to-officials?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :scoreboard-visible-to-officials?)
          :on-change #(on-change :scoreboard-visible-to-officials? %)}]})

     ;; Katsomokartta
     ;; => out of scope

     ;; Pääseekö kenttätasolle ilman rappusia (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/field-accessible-without-stairs)
        :value (-> display-data :field-accessible-without-strairs?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :field-accessible-without-strairs?)
          :on-change #(on-change :field-accessible-without-strairs? %)}]})

     ;; Yleisön kulku katsomoon (Kenttätasolta / Yläkautta)
     (when view-all-fields?
       {:label (tr :lipas.floorball/audience-stand-access)
        :value (-> display-data :audience-stand-access)
        :form-field
        [selects/select
         {:items     audience-stand-access
          :value-fn  first
          :label-fn  (comp locale second)
          :value     (-> edit-data :audience-stand-access)
          :on-change #(on-change :audience-stand-access %)}]})]))

(defn field-dialog
  [{:keys [tr lipas-id view-all-fields? read-only?]}]
  (let [open?  (<== [::subs/dialog-open? :field])
        data   (<== [::subs/dialog-data :field])
        reset  #(==> [::events/reset-dialog :field])
        close  #(==> [::events/toggle-dialog :field])
        valid? (constantly true)]
    [dialogs/dialog
     {:open?         open?
      :title         (if read-only?
                       (tr :lipas.floorball/field-details)
                       (if (:id data)
                         (tr :lipas.floorball/edit-field)
                         (tr :lipas.floorball/add-field)))
      :save-label    "OK"
      :cancel-label  (if read-only?
                       (tr :actions/close)
                       (tr :actions/cancel))
      :on-close      #(==> [::events/toggle-dialog :field])
      :save-enabled? valid?
      :on-save       (when-not read-only?
                       (comp reset
                             close
                             #(==> [::events/save-dialog :fields lipas-id data])))}
     [field-form
      {:tr           tr
       :edit-data    data
       :display-data data
       :view-all-fields? view-all-fields?
       :read-only?   read-only?
       :on-change    (fn [field value]
                       (==> [::events/set-dialog-field :field field value]))}]]))

(def fields-table-headers
  [[:name :general/name]
   [:length-m :lipas.floorball/length-m]
   [:width-m :lipas.floorball/width-m]])

(defn fields-table
  [{:keys [tr display-data edit-data read-only? lipas-id]}]
  (let [headers (map (juxt first (comp tr second)) fields-table-headers)]
    (if read-only?
      (if (empty? display-data)
        [:> Typography (tr :lipas.floorball/no-fields)]
        [tables/table
         {:headers          headers
          :on-select        #(==> [::events/toggle-dialog :field %])
          :hide-action-btn? true
          :items            display-data}])
      [form-table/form-table
       {;; FIXME: Doesn't update if values are UPDATED, but
        ;; at least updated the table if new items are added.
        :key             (str (count (vals edit-data)))
        :read-only?      read-only?
        :headers         headers
        :items           (vals edit-data)
        :key-fn          :id
        :add-tooltip     (tr :actions/add)
        :add-btn-size    "small"
        :edit-tooltip    (tr :actions/edit)
        :delete-tooltip  (tr :actions/delete)
        :confirm-tooltip (tr :confirm/delete-confirm)
        :on-add          #(==> [::events/toggle-dialog :field {:type     "floorball-field"
                                                               :field-id (str (random-uuid))}])
        :on-edit         #(==> [::events/toggle-dialog :field (get edit-data (:id %))])
        :on-delete       #(==> [::events/remove-field lipas-id %])}])))

(defn locker-rooms-form
  [{:keys [tr read-only? on-change display-data edit-data]}]
  [forms/form {:read-only? read-only?}
   ;; Erotuomareille oma lukittava suihkullinen pukuhuone
   {:label (tr :lipas.floorball/separate-referee-locker-room)
    :value (-> display-data :separate-referee-locker-room?)
    :form-field
    [checkboxes/checkbox
     {:value     (-> edit-data :separate-referee-locker-room?)
      :on-change #(on-change :separate-referee-locker-room? %)}]}

   ;; Dopingtestaustilat, sis WC, odotustila (KYLLÄ/EI)
   {:label (tr :lipas.floorball/doping-test-facilities)
    :value (-> display-data :doping-test-facilities?)
    :form-field
    [checkboxes/checkbox
     {:value     (-> edit-data :doping-test-facilities?)
      :on-change #(on-change :doping-test-facilities? %)}]}

   ;; Erityiset huomiot pukuhuoneiden laadusta
   {:label (tr :lipas.floorball/locker-room-quality-comment)
    :value (-> display-data :locker-room-quality-comment)
    :form-field
    [text-fields/text-field
     {:type      "text"
      :spec      circumstances-schema/locker-room-quality-comment
      :value     (-> edit-data :locker-room-quality-comment)
      :on-change #(on-change :locker-room-quality-comment %)}]}

   {:label (tr :lipas.floorball/locker-rooms-count)
    :value (-> display-data :locker-rooms-count)
    :form-field
    [text-fields/text-field
     {:type      "number"
      :spec      circumstances-schema/locker-rooms-count
      :value     (-> edit-data :locker-rooms-count)
      :on-change #(on-change :locker-rooms-count %)}]}])

(defn locker-room-form
  [{:keys [tr read-only? on-change display-data edit-data]}]
  [forms/form {:read-only? read-only?}

   ;; Pukuhuoneiden pinta-ala m2
   {:label (tr :lipas.floorball/surface-area-m2)
    :value (-> display-data :surface-area-m2)
    :form-field
    [text-fields/text-field
     {:type      "number"
      :spec      common-schema/number
      :adornment "m²"
      :value     (-> edit-data :surface-area-m2)
      :on-change #(on-change :surface-area-m2 %)}]}

   ;; Suihkujen määrä
   {:label (tr :lipas.floorball/showers-count)
    :value (-> display-data :showers-count)
    :form-field
    [text-fields/text-field
     {:type          "number"
      :spec          circumstances-schema/showers-count
      :value         (-> edit-data :showers-count)
      :on-change     #(on-change :showers-count %)}]}

   ;; WC:iden määrä
   {:label (tr :lipas.floorball/toilets-count)
    :value (-> display-data :toilets-count)
    :form-field
    [text-fields/text-field
     {:type          "number"
      :spec          circumstances-schema/toilets-count
      :value         (-> edit-data :toilets-count)
      :on-change     #(on-change :toilets-count %)}]}])

(defn locker-room-dialog
  [{:keys [tr lipas-id]}]
  (let [open?  (<== [::subs/dialog-open? :locker-room])
        data   (<== [::subs/dialog-data :locker-room])
        reset  #(==> [::events/reset-dialog :locker-room])
        close  #(==> [::events/toggle-dialog :locker-room])
        valid? (constantly true)]
    [dialogs/dialog
     {:open?         open?
      :title         (if (:id data)
                       (tr :actions/edit)
                       (tr :actions/add))
      :save-label    (tr :actions/save)
      :cancel-label  (tr :actions/cancel)
      :on-close      #(==> [::events/toggle-dialog :locker-room])
      :save-enabled? valid?
      :on-save       (comp reset
                           close
                           #(==> [::events/save-dialog :locker-rooms lipas-id data]))}
     [locker-room-form
      {:tr           tr
       :edit-data    data
       :display-data data
       :on-change    (fn [field value]
                       (==> [::events/set-dialog-field :locker-room field value]))}]]))

(def locker-rooms-table-headers
  [[:surface-area-m2 :lipas.floorball/surface-area-m2]
   [:showers-count :lipas.floorball/showers-count]
   [:toilets-count :lipas.floorball/toilets-count]])

(defn locker-rooms-table
  [{:keys [tr display-data edit-data read-only? lipas-id]}]
  (let [headers (map (juxt first (comp tr second)) locker-rooms-table-headers)]
    (if read-only?
      (if (seq display-data)
        [tables/table
         {:headers headers
          :items   display-data}]
        [:> Typography {:style {:margin-bottom "1em"}} (tr :lipas.floorball/no-locker-rooms)])
      [form-table/form-table
       {:key             (str (count (vals edit-data)))
        :read-only?      read-only?
        :headers         headers
        :items           (vals edit-data)
        :key-fn          :id
        :add-tooltip     (tr :actions/add)
        :add-btn-size    "small"
        :edit-tooltip    (tr :actions/edit)
        :delete-tooltip  (tr :actions/delete)
        :confirm-tooltip (tr :confirm/delete-confirm)
        :on-add          #(==> [::events/toggle-dialog :locker-room {}])
        :on-edit         #(==> [::events/toggle-dialog :locker-room (get edit-data (:id %))])
        :on-delete       #(==> [::events/remove-locker-room lipas-id %])}])))

(def audits-table-headers
  [[:audit-date :lipas.floorball/date]
   [:audit-performed-by :lipas.floorball/performed-by]])

(defn audits-table
  [{:keys [tr display-data edit-data read-only? lipas-id]}]
  (let [headers (map (juxt first (comp tr second)) audits-table-headers)]
    (if read-only?
      (if (seq display-data)
        [tables/table
         {:headers headers
          :items   display-data}]
        [:> Typography {:style {:margin-bottom "1em"}} (tr :lipas.floorball/no-audits)])
      [form-table/form-table
       {:key             (str (count (vals edit-data)))
        :read-only?      read-only?
        :headers         headers
        :items           (vals edit-data)
        :key-fn          :id
        :add-tooltip     (tr :actions/add)
        :add-btn-size    "small"
        :edit-tooltip    (tr :actions/edit)
        :delete-tooltip  (tr :actions/delete)
        :confirm-tooltip (tr :confirm/delete-confirm)
        :on-add          #(==> [::events/toggle-dialog :audits])
        :on-edit         #(==> [::events/toggle-dialog :audits (get edit-data (:id %))])
        :on-delete       #(==> [::events/remove-audit lipas-id %])}])))

(defn audit-form
  [{:keys [tr read-only? on-change display-data edit-data]}]
  [forms/form {:read-only? read-only?}
   {:label (tr :lipas.floorball/audit-date)
    :value (-> display-data :audit-date)
    :form-field
    [selects/date-picker
     {:value     (-> edit-data :audit-date)
      :on-change #(on-change :audit-date %)}]}
   {:label (tr :lipas.floorball/audit-performed-by)
    :value (-> display-data :audit-performed-by)
    :form-field
    [text-fields/text-field
     {:type          "text"
      :value         (-> edit-data :audit-performed-by)
      :on-change     #(on-change :audit-performed-by %)}]}])

(defn audits-dialog
  [{:keys [tr lipas-id]}]
  (let [open?  (<== [::subs/dialog-open? :audits])
        data   (<== [::subs/dialog-data :audits])
        reset  #(==> [::events/reset-dialog :audits])
        close  #(==> [::events/toggle-dialog :audits])
        valid? (constantly true)]
    [dialogs/dialog
     {:open?         open?
      :title         (if (:id data)
                       (tr :actions/edit)
                       (tr :actions/add))
      :save-label    (tr :actions/save)
      :cancel-label  (tr :actions/cancel)
      :on-close      #(==> [::events/toggle-dialog :audits])
      :save-enabled? valid?
      :on-save       (comp reset
                           close
                           #(==> [::events/save-dialog :audits lipas-id data]))}
     [audit-form
      {:tr           tr
       :edit-data    data
       :display-data data
       :on-change    (fn [field value]
                       (==> [::events/set-dialog-field :audits field value]))}]]))

(defn circumstances-form
  [{:keys [tr read-only? view-all-fields? on-change display-data edit-data]}]
  (let [locale                        (tr)
        car-parking-economics-model   (<== [::subs/car-parking-economics-model])
        roof-trussess-operation-model (<== [::subs/roof-trussess-operation-model])
        player-entrance               (<== [::subs/player-entrance])]
    [forms/form
     {:read-only? read-only?}

     ;; Pääsarjajoukkueet jotka käyttävät hallia
     (when view-all-fields?
       {:label (tr :lipas.floorball/teams-using)
        :value (-> display-data :teams-using)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/teams-using
          :value     (-> edit-data :teams-using)
          :on-change #(on-change :teams-using %)}]})

     ;; Vapaamuotoinen kuvailu/tarkennus
     (when view-all-fields?
       {:label (tr :lipas.floorball/general-information)
        :value (-> display-data :general-information)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/general-information
          :value     (-> edit-data :general-information)
          :on-change #(on-change :general-information %)
          :multiline true
          :rows  5}]})

     ;; Varastotila ja kapasiteetti
     (when view-all-fields?
       {:label (tr :lipas.floorball/storage-capacity)
        :value (-> display-data :storage-capacity)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/storage-capacity-comment
          :value     (-> edit-data :storage-capacity)
          :on-change #(on-change :storage-capacity %)}]})

     ;; Vapaan lattiatilan pituus (m) katsomot auki
     {:label (tr :lipas.floorball/open-floor-space-length-m)
      :value (-> display-data :open-floor-space-length-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :open-floor-space-length-m)
        :on-change #(on-change :open-floor-space-length-m %)}]}

     ;; Vapaan lattiatilan leveys (m) katsomot auki
     {:label (tr :lipas.floorball/open-floor-space-width-m)
      :value (-> display-data :open-floor-space-width-m)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m"
        :value     (-> edit-data :open-floor-space-width-m)
        :on-change #(on-change :open-floor-space-width-m %)}]}

     ;; Vapaan lattiatilan pinta-ala (m2) katsomot auki
     {:label (tr :lipas.floorball/open-floor-space-area-m2)
      :value (-> display-data :open-floor-space-area-m2)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      common-schema/number
        :adornment "m²"
        :value     (-> edit-data :open-floor-space-area-m2)
        :on-change #(on-change :open-floor-space-area-m2 %)}]}

     ;; Salibandymaalien lukumäärä hallilla
     (when view-all-fields?
       {:label (tr :lipas.floorball/available-goals-count)
        :value (-> display-data :available-goals-count)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/available-goals-count
          :value     (-> edit-data :available-goals-count)
          :on-change #(on-change :available-goals-count %)}]})

     ;; IFF:n hyväksyntätarrat maaleissa
     (when view-all-fields?
       {:label (tr :lipas.floorball/iff-certification-stickers-in-goals)
        :value (-> display-data :iff-certification-stickers-in-goals?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :iff-certification-stickers-in-goals?)
          :on-change #(on-change :iff-certification-stickers-in-goals? %)}]})

     ;; Maalinpienennyselementit
     (when view-all-fields?
       {:label (tr :lipas.floorball/goal-shrinking-elements-count)
        :value (-> display-data :goal-shrinking-elements-count)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/goal-shrinking-elements-count
          :value     (-> edit-data :goal-shrinking-elements-count)
          :on-change #(on-change :goal-shrinking-elements-count %)}]})

     ;; IFF:n hyväksyntä kaukalossa
     (when view-all-fields?
       {:label (tr :lipas.floorball/iff-certified-rink)
        :value (-> display-data :iff-certified-rink?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :iff-certified-rink?)
          :on-change #(on-change :iff-certified-rink? %)}]})

     ;; Kulmapalojen määrä
     (when view-all-fields?
       {:label (tr :lipas.floorball/corner-pieces-count)
        :value (-> display-data :corner-pieces-count)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/corner-pieces-count
          :value     (-> edit-data :corner-pieces-count)
          :on-change #(on-change :corner-pieces-count %)}]})

     ;; This is shown here if user doesn't have privilege to
     ;; view all the fields. If user has the privilege, this is shown in
     ;; locker-rooms-form.
     (when-not view-all-fields?
       {:label (tr :lipas.floorball/locker-rooms-count)
        :value (-> display-data :locker-rooms-count)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/locker-rooms-count
          :value     (-> edit-data :locker-rooms-count)
          :on-change #(on-change :locker-rooms-count %)}]})

     ;; Saunat
     (when view-all-fields?
       {:label (tr :lipas.floorball/saunas-count)
        :value (-> display-data :saunas-count)
        :form-field
        [text-fields/text-field
         {:type          "number"
          :spec          circumstances-schema/saunas-count
          #_#_:adornment "m"
          :value         (-> edit-data :saunas-count)
          :on-change     #(on-change :saunas-count %)}]})

     ;; Defibrillaattori
     {:label (tr :lipas.floorball/defibrillator)
      :value (-> display-data :defibrillator?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :defibrillator?)
        :on-change #(on-change :defibrillator? %)}]}

     ;; Paarit
     (when view-all-fields?
       {:label (tr :lipas.floorball/stretcher)
        :value (-> display-data :stretcher?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :stretcher?)
          :on-change #(on-change :stretcher? %)}]})

     ;; Muita huomioita ensiapuvalmiudesta
     (when view-all-fields?
       {:label (tr :lipas.floorball/first-aid-comment)
        :value (-> display-data :first-aid-comment)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/first-aid-comment
          :value     (-> edit-data :first-aid-comment)
          :on-change #(on-change :first-aid-comment %)}]})

     ;; Tulostaulujen määrä hallissa
     {:label (tr :lipas.floorball/scoreboard-count)
      :value (-> display-data :scoreboard-count)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      circumstances-schema/scoreboard-count
        :value     (-> edit-data :scoreboard-count)
        :on-change #(on-change :scoreboard-count %)}]}

     ;; Pelaajien kulku halliin (Oma sisäänkäynti / Katsojien kanssa samasta)
     (when view-all-fields?
       {:label (tr :lipas.floorball/player-entrance)
        :value (-> display-data :player-entrance)
        :form-field
        [selects/select
         {:items     player-entrance
          :value-fn  first
          :label-fn  (comp locale second)
          :value     (-> edit-data :player-entrance)
          :on-change #(on-change :player-entrance %)}]})

     ;; Oheisharjoittelu/sisälämmittelytila
     {:label (tr :lipas.floorball/side-training-space)
      :value (-> display-data :side-training-space?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :side-training-space?)
        :on-change #(on-change :side-training-space? %)}]}

     ;; Kuntosali (KYLLÄ/EI)
     {:label (tr :lipas.floorball/gym)
      :value (-> display-data :gym?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :gym?)
        :on-change #(on-change :gym? %)}]}

     ;; Yleisön WC-tilojen määrä
     {:label (tr :lipas.floorball/audience-toilets-count)
      :value (-> display-data :audience-toilets-count)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      circumstances-schema/audience-toilets-count
        :value     (-> edit-data :audience-toilets-count)
        :on-change #(on-change :audience-toilets-count %)}]}

     ;; VIP-tilat (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/vip-area)
        :value (-> display-data :vip-area?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :vip-area?)
          :on-change #(on-change :vip-area? %)}]})

     ;; Lisätietoja VIP-tiloista
     (when view-all-fields?
       {:label (tr :lipas.floorball/vip-area-comment)
        :value (-> display-data :vip-area-comment)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/vip-area-comment
          :value     (-> edit-data :vip-area-comment)
          :on-change #(on-change :vip-area-comment %)}]})

     ;; Onko lastausovia kenttätasolla (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/field-level-loading-doors)
        :value (-> display-data :field-level-loading-doors?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :field-level-loading-doors?)
          :on-change #(on-change :field-level-loading-doors? %)}]})

     ;; Onko pumppukärryjä/tms. (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/loading-equipment-available)
        :value (-> display-data :loading-equipment-available?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :loading-equipment-available?)
          :on-change #(on-change :loading-equipment-available? %)}]})

     ;; Irtotuolien määrä (noin arvio)
     (when view-all-fields?
       {:label (tr :lipas.floorball/detached-chair-quantity)
        :value (-> display-data :detached-chair-quantity)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/detached-chair-quantity
          :value     (-> edit-data :detached-chair-quantity)
          :on-change #(on-change :detached-chair-quantity %)}]})

     ;; Irtopöytien määrä (noin arvio)
     (when view-all-fields?
       {:label (tr :lipas.floorball/detached-tables-quantity)
        :value (-> display-data :detached-tables-quantity)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/detached-tables-quantity
          :value     (-> edit-data :detached-tables-quantity)
          :on-change #(on-change :detached-tables-quantity %)}]})

     ;; Kahvio-/ravintolatilojen asiakaspaikat
     (when view-all-fields?
       {:label (tr :lipas.floorball/cafeteria-and-restaurant-capacity-person)
        :value (-> display-data :cafeteria-and-restaurant-capacity-person)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/cafeteria-and-restaurant-capacity-person
          :value     (-> edit-data :cafeteria-and-restaurant-capacity-person)
          :on-change #(on-change :cafeteria-and-restaurant-capacity-person %)}]})

     ;; Ravintoloitsijan yhteystiedot
     (when view-all-fields?
       {:label (tr :lipas.floorball/restaurateur-contact-info)
        :value (-> display-data :restaurateur-contact-info)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/restaurateur-contact-info
          :value     (-> edit-data :restaurateur-contact-info)
          :on-change #(on-change :restaurateur-contact-info %)}]})

     ;; Onko kahviossa/ravintolassa yksinoikeudet eri tuotteille (KYLLÄ/EI/EOS)
     (when view-all-fields?
       {:label (tr :lipas.floorball/cafe-or-restaurant-has-exclusive-rights-for-products)
        :value (-> display-data :cafe-or-restaurant-has-exclusive-rights-for-products?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :cafe-or-restaurant-has-exclusive-rights-for-products?)
          :on-change #(on-change :cafe-or-restaurant-has-exclusive-rights-for-products? %)}]})

     ;; Kokoustilojen määrä
     (when view-all-fields?
       {:label (tr :lipas.floorball/conference-space-quantity)
        :value (-> display-data :conference-space-quantity)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/conference-space-quantity
          :value     (-> edit-data :conference-space-quantity)
          :on-change #(on-change :conference-space-quantity %)}]})

     ;; Kokoustilojen yhteenlaskettu henkilökapasiteetti
     (when view-all-fields?
       {:label (tr :lipas.floorball/conference-space-total-capacity-person)
        :value (-> display-data :conference-space-total-capacity-person)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/conference-space-total-capacity-person
          :value     (-> edit-data :conference-space-total-capacity-person)
          :on-change #(on-change :conference-space-total-capacity-person %)}]})

     ;; Tila lehdistötilaisuudelle (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/press-conference-space)
        :value (-> display-data :press-conference-space?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :press-conference-space?)
          :on-change #(on-change :press-conference-space? %)}]})

     ;; Lipunmyyntioperaattori(yksinoikeus)
     (when view-all-fields?
       {:label (tr :lipas.floorball/ticket-sales-operator)
        :value (-> display-data :ticket-sales-operator)
        :form-field
        [text-fields/text-field
         {:type      "text"
          :spec      circumstances-schema/ticket-sales-operator
          :value     (-> edit-data :ticket-sales-operator)
          :on-change #(on-change :ticket-sales-operator %)}]})

     ;; Pysäköintipaikkojen määrä hallin pihassa
     {:label (tr :lipas.floorball/car-parking-capacity)
      :value (-> display-data :car-parking-capacity)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      circumstances-schema/car-parking-capacity
        :value     (-> edit-data :car-parking-capacity)
        :on-change #(on-change :car-parking-capacity %)}]}

     ;; Bussille varattujen pysäköintipaikkojen määrä
     {:label (tr :lipas.floorball/bus-park-capacity)
      :value (-> display-data :bus-park-capacity)
      :form-field
      [text-fields/text-field
       {:type      "number"
        :spec      circumstances-schema/bus-park-capacity
        :value     (-> edit-data :bus-park-capacity)
        :on-change #(on-change :bus-park-capacity %)}]}

     ;; Pysäköinti on (Maksullinen/Maksuton)
     {:label (tr :lipas.floorball/car-parking-economics-model)
      :value (-> display-data :car-parking-economics-model)
      :form-field
      [selects/select
       {:items     car-parking-economics-model
        :value-fn  first
        :label-fn  (comp locale second)
        :value     (-> edit-data :car-parking-economics-model)
        :on-change #(on-change :car-parking-economics-model %)}]}

     ;; Kattotrussit (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/roof-trusses)
        :value (-> display-data :roof-trusses?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :roof-trusses?)
          :on-change #(on-change :roof-trusses? %)}]})

     ;; Kattotrussien kantavuus (kg)
     (when view-all-fields?
       {:label (tr :lipas.floorball/roof-trusses-capacity-kg)
        :value (-> display-data :roof-trusses-capacity-kg)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/roof-trusses-capacity-kg
          :adornment "kg"
          :value     (-> edit-data :roof-trusses-capacity-kg)
          :on-change #(on-change :roof-trusses-capacity-kg %)}]})

     ;; Kattotrussit (Saa laskettua alas / tarvitsee nostimen)
     (when view-all-fields?
       {:label (tr :lipas.floorball/roof-trusses-operation-model)
        :value (-> display-data :roof-trusses-operation-model)
        :form-field
        [selects/select
         {:items     roof-trussess-operation-model
          :value-fn  first
          :label-fn  (comp locale second)
          :value     (-> edit-data :roof-trusses-operation-model)
          :on-change #(on-change :roof-trusses-operation-model %)}]})

     ;; Onko kiinteät kaiuttimet katsomoa kohti (KYLLÄ/EI)
     {:label (tr :lipas.floorball/speakers-aligned-towards-stands)
      :value (-> display-data :speakers-aligned-towards-stands?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :speakers-aligned-towards-stands?)
        :on-change #(on-change :speakers-aligned-towards-stands? %)}]}

     ;; Onko mikseri, jolla saa äänentoiston yhdistettyä (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/audio-mixer-available)
        :value (-> display-data :audio-mixer-available?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :audio-mixer-available?)
          :on-change #(on-change :audio-mixer-available? %)}]})

     ;; Langattominen mikrofonien määrä
     (when view-all-fields?
       {:label (tr :lipas.floorball/wireless-microphone-quantity)
        :value (-> display-data :wireless-microfone-quantity)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/microfone-quantity
          :value     (-> edit-data :wireless-microfone-quantity)
          :on-change #(on-change :wireless-microfone-quantity %)}]})

     ;; Langallisten mikrofonien määrä
     (when view-all-fields?
       {:label (tr :lipas.floorball/wired-microphone-quantity)
        :value (-> display-data :wired-microfone-quantity)
        :form-field
        [text-fields/text-field
         {:type      "number"
          :spec      circumstances-schema/microfone-quantity
          :value     (-> edit-data :wired-microfone-quantity)
          :on-change #(on-change :wired-microfone-quantity %)}]})

     ;; Onko kameratasanteita (KYLLÄ/EI)
     {:label (tr :lipas.floorball/camera-stands)
      :value (-> display-data :camera-stands?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :camera-stands?)
        :on-change #(on-change :camera-stands? %)}]}

     ;; Onko hallilla kiinteät kamerat (KYLLÄ/EI)
     {:label (tr :lipas.floorball/fixed-cameras)
      :value (-> display-data :fixed-cameras?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :fixed-cameras?)
        :on-change #(on-change :fixed-cameras? %)}]}

     ;; Onko lähetysautolle paikka hallin vieressä (KYLLÄ/EI)
     {:label (tr :lipas.floorball/broadcast-car-park)
      :value (-> display-data :broadcast-car-park?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :broadcast-car-park?)
        :on-change #(on-change :broadcast-car-park? %)}]}

     ;; Onko hallilla käytettävissä salasanalla suojattuja/yleisiä langattomia verkkoja (KYLLÄ/EI)
     {:label (tr :lipas.floorball/wifi-available)
      :value (-> display-data :wifi-available?)
      :form-field
      [checkboxes/checkbox
       {:value     (-> edit-data :wifi-available?)
        :on-change #(on-change :wifi-available? %)}]}

     ;; Riittääkö langattoman verkon kaista esim. striimaukseen (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/wifi-capacity-sufficient-for-streaming)
        :value (-> display-data :wifi-capacity-sufficient-for-streaming?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :wifi-capacity-sufficient-for-streaming?)
          :on-change #(on-change :wifi-capacity-sufficient-for-streaming? %)}]})

     ;; Onko sähköjen sijainnista saatavilla tieto etukäteen, esim. karttapohja (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/electrical-plan-available)
        :value (-> display-data :electrical-plan-available?)
        :form-field
        [checkboxes/checkbox
         {#_#_:adornment "m"
          :value         (-> edit-data :electrical-plan-available?)
          :on-change     #(on-change :electrical-plan-available? %)}]})

     ;; Onko voimavirtamahdollisuus (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/three-phase-electric-power)
        :value (-> display-data :three-phase-electric-power?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :three-phase-electric-power?)
          :on-change #(on-change :three-phase-electric-power? %)}]})

     ;; Onko LED-näyttöä/screeniä tai LED-pintoja mainoksille (KYLLÄ/EI)
     (when view-all-fields?
       {:label (tr :lipas.floorball/led-screens-or-surfaces-for-ads)
        :value (-> display-data :led-screens-or-surfaces-for-ads?)
        :form-field
        [checkboxes/checkbox
         {:value     (-> edit-data :led-screens-or-surfaces-for-ads?)
          :on-change #(on-change :led-screens-or-surfaces-for-ads? %)}]})]))

(defn form
  [{:keys [tr read-only? on-change display-data edit-data type-code lipas-id]}]
  (let [can-edit?  @(rf/subscribe [::user-subs/check-privilege (roles/site-roles-context display-data) :floorball/edit])
        view-all-fields? @(rf/subscribe [::user-subs/check-privilege (roles/site-roles-context display-data) :floorball/view-extended])]
    [:<>
     [:> Alert
      {:severity "info"
       :sx #js {:mt 1}}
      [:> Typography {:paragraph true} (tr :lipas.floorball/disclaimer-1)]
      [:> Typography {:paragraph true} (tr :lipas.floorball/disclaimer-2)]
      [:> Typography {:sx #js {:mb 0}} (tr :lipas.floorball/disclaimer-3)]]

     (when (and (<== [:lipas.ui.sports-sites.subs/editing? lipas-id])
                (not can-edit?))
       [:> Alert
        {:severity "info"
         :sx #js {:mt 1}}
        (tr :lipas.sports-site/no-permission-tab)])

     [misc/sub-heading {:label (tr :lipas.floorball/fields)}]

     [field-dialog
      {:tr         tr
       :lipas-id   lipas-id
       :view-all-fields? view-all-fields?
       :read-only? read-only?}]

     [fields-table
      {:tr           tr
       :lipas-id     lipas-id
       :read-only?   read-only?
       :display-data (:fields display-data)
       :edit-data    (:fields edit-data)}]

     (when view-all-fields?
       [:<>
        [misc/sub-heading {:label (tr :lipas.floorball/locker-rooms)}]

        [locker-room-dialog
         {:tr tr
          :lipas-id lipas-id}]

        [locker-rooms-table
         {:tr           tr
          :lipas-id     lipas-id
          :read-only?   read-only?
          :display-data (:locker-rooms display-data)
          :edit-data    (:locker-rooms edit-data)}]

        [locker-rooms-form
         {:tr           tr
          :lipas-id     lipas-id
          :read-only?   read-only?
          :on-change    (partial on-change :circumstances)
          :display-data (:circumstances display-data)
          :edit-data    (:circumstances edit-data)}]])

     [misc/sub-heading {:label (tr :lipas.floorball/general)}]

     [circumstances-form
      {:tr           tr
       :lipas-id     lipas-id
       :type-code    type-code
       :view-all-fields? view-all-fields?
       :read-only?   read-only?
       :on-change    (partial on-change :circumstances)
       :display-data (:circumstances display-data)
       :edit-data    (:circumstances edit-data)
       :key          type-code}]

     (when view-all-fields?
       [:<>
        [misc/sub-heading {:label (tr :lipas.floorball/audits)}]

        [audits-dialog
         {:tr tr
          :lipas-id lipas-id}]

        [audits-table
         {:tr           tr
          :lipas-id     lipas-id
          :read-only?   read-only?
          :display-data (:audits display-data)
          :edit-data    (:audits edit-data)}]])

     ;; "Landing bay" for floating controls
     [:div {:style {:height "2em"}}]]))
