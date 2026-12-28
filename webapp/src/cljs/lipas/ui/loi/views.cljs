(ns lipas.ui.loi.views
  (:require ["@mui/material/Button$default" :as Button]
            ["@mui/material/FormLabel$default" :as FormLabel]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Popper$default" :as Popper]
            ["@mui/material/Tab$default" :as Tab]
            ["@mui/material/Tabs$default" :as Tabs]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.ui.components.autocompletes :as autocompletes]
            [lipas.ui.components.buttons :as buttons]
            [lipas.ui.components.checkboxes :as checkboxes]
            [lipas.ui.components.dialogs :as dialogs]
            [lipas.ui.components.form-table :as form-table]
            [lipas.ui.components.layouts :as layouts]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.loi.events :as events]
            [lipas.ui.loi.subs :as subs]
            [lipas.ui.map.events :as map-events]
            [lipas.ui.map.import :as import]
            [lipas.ui.sports-sites.activities.views :as activities-views]
            [lipas.ui.utils :refer [<== ==>] :as utils]
            [reagent.core :as r]))

(defn lang-selector
  [{:keys [locale]}]
  [:> Tabs
   {:value          (name locale)
    :indicator-color "primary"
    :text-color "inherit"
    :on-change      #(==> [:lipas.ui.events/set-translator (keyword %2)])}
   [:> Tab {:value "fi" :label "Suomi"}]
   [:> Tab {:value "se" :label "Svenska"}]
   [:> Tab {:value "en" :label "English"}]])

(defn form-label
  [{:keys [label]}]
  [:> FormLabel {:style {:color "gray"}}
   label])

(defn image-dialog
  [{:keys [tr locale dialog-state on-save lipas-id helper-text image-props]}]
  [dialogs/dialog
   {:title         (if (-> @dialog-state :data :url)
                     (tr :utp/photo)
                     (tr :utp/photo))
    :open?         (:open? @dialog-state)
    :on-save       on-save
    :on-close      #(swap! dialog-state assoc :open? false)
    :save-enabled? (and (some-> @dialog-state :data :url str/lower-case (str/starts-with? "http"))
                        (-> @dialog-state :data :description seq))
    :save-label    "Ok"
    :cancel-label  (tr :actions/cancel)}
   [:> Grid {:container true :spacing 2}

    [:> Grid {:item true :xs 12}
     [lang-selector {:locale locale}]]

    [:> Grid {:item true :xs 12}
     [:> Typography {:variant "caption"} helper-text]]

    [:> Grid {:item true :xs 12}

     [:input
      {:type      "file"
       :accept    (str/join "," ["image/png" "image/jpeg" "image/jpg" "image/webp"])
       :on-change #(==> [:lipas.ui.sports-sites.activities.events/upload-utp-image
                         (-> % .-target .-files)
                         lipas-id
                         (fn [{:keys [public-urls] :as cms-meta}]
                           (let [url (:original public-urls)]
                             (swap! dialog-state (fn [state]
                                                   (-> state
                                                       (assoc-in [:data :url] url)
                                                       (assoc-in [:data :cms] cms-meta))))))])}]

     [:> Grid {:item true :xs 12}
      (when-let [url (-> @dialog-state :data :url)]
        [:img
         {:style {:max-width "100%"}
          :src   url}])]

     ;; For debug
     #_[text-fields/text-field
        {:value     (-> @dialog-state :data :url)
         :fullWidth true
         :on-change (fn [s] (swap! dialog-state assoc-in [:data :url] s))
         :label     "Url"}]]

    ;; Description
    [:> Grid {:item true :xs 12}
     [text-fields/text-field
      {:fullWidth   true
       :required    true
       :value       (-> @dialog-state :data :description locale)
       :on-change   #(swap! dialog-state assoc-in [:data :description locale] %)
       :label       (get-in image-props [:description :field :label locale])
       :helper-text (get-in image-props [:description :field :description locale])
       :multiline   true
       :rows        5
       :variant     "outlined"}]]

    ;; Alt text
    [:> Grid {:item true :xs 12}
     [text-fields/text-field
      {:fullWidth   true
       :required    true
       :value       (-> @dialog-state :data :alt-text locale)
       :on-change   #(swap! dialog-state assoc-in [:data :alt-text locale] %)
       :label       (get-in image-props [:alt-text :field :label locale])
       :helper-text (get-in image-props [:alt-text :field :description locale])
       :multiline   true
       :rows        5
       :variant     "outlined"}]]

    ;; Copyright
    [:> Grid {:item true :xs 12}
     [text-fields/text-field
      {:fullWidth   true
       :required    true
       :value       (-> @dialog-state :data :copyright locale)
       :on-change   #(swap! dialog-state assoc-in [:data :copyright locale] %)
       :label       (get-in image-props [:copyright :field :label locale])
       :helper-text (get-in image-props [:copyright :field :description locale])
       :multiline   true
       :rows        5
       :variant     "outlined"}]]]])

(defn images
  [{:keys [value on-change locale label read-only? lipas-id helper-text image-props]}]
  (r/with-let [state (r/atom (->> value
                                  (map #(assoc % :id (gensym)))
                                  (utils/index-by :id)))
               dialog-init-state {:open? false
                                  :data  nil
                                  :mode  :edit}
               dialog-state (r/atom dialog-init-state)
               popper-state (r/atom {:open? false})]

    (let [tr (<== [:lipas.ui.subs/translator])]
      [:> Grid {:container true :spacing 2}

       ;; Dialog
       [image-dialog
        {:tr           tr
         :lipas-id     lipas-id
         :helper-text  helper-text
         :image-props  image-props
         :locale       locale
         :dialog-state dialog-state
         :on-save      (fn []
                         (let [data (:data @dialog-state)]
                           (swap! state assoc (:id data) data))
                         (on-change (->> @state
                                         vals
                                         (mapv #(dissoc % :id))))
                         (reset! dialog-state dialog-init-state))}]

       ;; Image Preview Popper
       [:> Popper
        {:open           (:open? @popper-state)
         :placement      "right"
         :anchor-el      (:anchor-el @popper-state)
         :disabblePortal false
         :modifiers      [{:name    "offset"
                           :options {:offset [0 20]}}]}
        [:img
         {:style {:max-width "400px"}
          :src   (:url @popper-state)}]]

       ;; Label
       [:> Grid {:item true :xs 12}
        [form-label {:label label}]]

       ;; Table
       [:> Grid {:item true :xs 12}
        [form-table/form-table
         {:key        (str (count (vals @state)))
          :headers    [[:_filename (tr :general/name)]
                       [:_description (tr :general/description)]]
          :read-only? read-only?
          :items      (->> @state
                           vals
                           (map #(assoc % :_description (get-in % [:description locale])))
                           (map #(assoc % :_filename (get-in % [:cms :filename]))))
          :on-add     (fn []
                        (reset! dialog-state {:open? true
                                              :mode  :add
                                              :data  {:id (gensym)}}))
          :on-edit    (fn [m]
                        (reset! dialog-state {:open? true
                                              :mode  :edit
                                              :data  (get @state (:id m))}))
          :on-delete  (fn [m]
                        (swap! state dissoc (:id m))
                        (on-change (->> @state
                                        vals
                                        (mapv #(dissoc % :id)))))

          :on-user-sort (fn [items]
                          (on-change (->> items
                                          (mapv #(dissoc % :id)))))

          :on-custom-hover-in (fn [evt item]
                                (let [img-url (get-in item [:cms :public-urls :medium]
                                                      (:url item))]
                                  (reset! popper-state {:open?     true
                                                        :anchor-el (.-currentTarget evt)
                                                        :url       img-url})))

          :on-custom-hover-out (fn [_evt _item]
                                 (swap! popper-state assoc :open? false))

          :add-tooltip     (tr :actions/add)
          :edit-tooltip    (tr :actions/edit)
          :delete-tooltip  (tr :actions/delete)
          :confirm-tooltip (tr :confirm/delete-confirm)
          :add-btn-size    "small"}]]])))

(defn form
  [{:keys [tr locale read-only? view-mode]}]
  (let [loi-cats     (<== [::subs/loi-categories])
        zoomed?      (<== [:lipas.ui.map.subs/zoomed-for-drawing?])
        geom-type    (<== [::subs/geom-type])
        geoms        (<== [::subs/geoms])
        statuses     (<== [::subs/statuses])
        display-data (<== [::subs/selected-loi])
        editing?     (not read-only?)
        edit-data    (<== [::subs/editing-loi])
        loi-cat      (:loi-category edit-data)
        loi-type     (:loi-type edit-data)
        loi-props    (<== [::subs/props loi-cat loi-type])
        field-sorter (<== [::subs/field-sorter])
        form-data    (if read-only? display-data edit-data)]

    [:> Grid {:container true :spacing 2 :style {:padding "1em"}}

     ;; Import
     [import/import-geoms-view
      {:geom-type     geom-type
       :on-import     (fn []
                        (condp = view-mode
                          :editing (==> [::map-events/import-selected-geoms])
                          :adding  (==> [::map-events/import-selected-geoms-to-new])))
       :show-replace? (= :editing view-mode)}]

     ;; Header
     [:> Grid {:item true :xs 12}
      [:> Grid
       {:container   true
        :style       {:flex-wrap "nowrap"}
        :align-items :center}

       ;; Headline
       [:> Grid {:item true :style {:margin-top "0.5em" :flex-grow 1}}
        [:> Typography {:variant "h6"}
         (condp = view-mode
           :editing (tr :loi/edit)
           :adding  (tr :loi/add-new)
           (get-in form-data [:name locale] (tr :loi/no-name)))]]

       ;; Close button
       [:> Grid {:item true}
        (when (not editing?)
          [:> IconButton
           {:style    {:margin-left "-0.25em"}
            :on-click #(==> [:lipas.ui.map.events/unselected])}
           [:> Icon "close"]])]]]

     ;; Status
     [:> Grid {:item true :xs 12}
      [selects/select
       {:items     statuses
        :disabled  read-only?
        :label     (tr :loi/status)
        :on-change #(==> [::events/edit-loi-field :status %])
        :value-fn  first
        :label-fn  (comp locale second)
        :value     (:status form-data)}]]

     ;; Loi category
     [:> Grid {:item true :xs 12}
      [selects/select
       {:items     loi-cats
        :disabled  read-only?
        :label     (tr :loi/category)
        :value-fn  first
        :label-fn  (comp locale :label second)
        :on-change #(==> [::events/edit-loi-field :loi-category %])
        :value     loi-cat}]]

     ;; Loi type
     [:> Grid {:item true :xs 12}
      [autocompletes/autocomplete
       {:items     (vals (get-in loi-cats [loi-cat :types]))
        :disabled  read-only?
        :label     (tr :loi/type)
        :value-fn  :value
        :label-fn  (comp locale :label)
        :on-change #(==> [::events/edit-loi-field :loi-type %])
        :value     loi-type}]]

     ;; Zoom helper text
     (when (and editing? (not zoomed?))
       [:> Grid {:item true :xs 12}
        [:> Typography {:variant "body2" :color :error}
         (tr :map/zoom-closer)]])

     ;; Loi type & category helper text
     (when (and editing? (or (not loi-cat) (not loi-type)))
       [:> Grid {:item true :xs 12}
        [:> Typography {:variant "body2" :color :error}
         (tr :loi/type-and-category-disclaimer)]])

     ;; Add to map button
     (when (and editing? (not geoms))
       (let [disabled? (or (not loi-cat) (not loi-type) (not zoomed?))]
         [:> Grid {:item true}
          [:> Button
           {:disabled disabled?
            :color    "secondary"
            :variant  "contained"
            :on-click #(==> [:lipas.ui.map.events/start-adding-geom geom-type])}
           [:> Icon "add_location"]
           (tr :map/add-to-map)]]))

     ;; Import button. When editing, the dialog asks whether to replace the
     ;; old geometry.
     (when (and editing?
                (or (not geoms) (= :editing view-mode))
                (#{"Polygon"} geom-type))
       [:> Grid {:item true}
        [:> Button
         {:color    "secondary"
          :variant  "contained"
          :on-click #(==> [::map-events/toggle-import-dialog])}
         (tr :map.import/tooltip)]])

     ;; Props
     (when loi-type
       (into [:<>]
             (for [[k {:keys [field] :as v}] (sort-by field-sorter utils/reverse-cmp loi-props)]
               (let [field-type (-> v :field :type)]
                 [:> Grid {:item true :xs 12}
                  (condp = field-type
                    "checkbox" [checkboxes/checkbox
                                {:disabled  read-only?
                                 :tooltip   (get-in field [:description locale])
                                 :value     (get form-data k)
                                 :label     (get-in v [:field :label locale])
                                 :on-change #(==> [::events/edit-loi-field k %])}]

                    "textarea" [text-fields/text-field
                                {:fullWidth   true
                                 :multiline   true
                                 :disabled    read-only?
                                 :helper-text (get-in field [:description locale])
                                 :rows        5
                                 :value       (get-in form-data [k locale])
                                 :on-change   #(==> [::events/edit-loi-field k locale %])
                                 :label       (get-in v [:field :label locale])}]

                    "images" [images
                              {:read-only?  read-only?
                               :lipas-id    0 ;; TODO think
                               :locale      locale
                               :image-props (:props field)
                               :label       (get-in field [:label locale])
                               :helper-text (get-in field [:description locale])
                               :on-change   #(==> [::events/edit-loi-field k %])
                               :value       (->> (get-in form-data [k]))}]

                    "select" [selects/select
                              {:disabled    read-only?
                               :deselect?   true
                               :items       (:opts field)
                               :label       (get-in field [:label locale])
                               :helper-text (get-in field [:description locale])
                               :label-fn    (comp locale second)
                               :value-fn    first
                               :on-change   #(==> [::events/edit-loi-field k %])
                               :value       (get-in form-data [k])}]

                    ;; Same structured table + dialog the activities form uses.
                    ;; Its set-field is called with the whole updated vector.
                    "contacts" [activities-views/contacts
                                {:read-only?    read-only?
                                 :locale        locale
                                 :label         (get-in field [:label locale])
                                 :description   (get-in field [:description locale])
                                 :contact-props (:props field)
                                 :set-field     #(==> [::events/edit-loi-field k %])
                                 :value         (get form-data k)}]

                    ;; Fallback
                    [text-fields/text-field
                     {:fullWidth   true
                      :disabled    read-only?
                      :value       (get-in form-data [k locale])
                      :helper-text (get-in field [:description locale])
                      :on-change   #(==> [::events/edit-loi-field k locale %])
                      :label       (get-in v [:field :label locale])}])]))))

     ;; Landing bay for floating controls
     [:> Grid {:item true :xs 12 :style {:height "4em"}}]]))

(defn delete-dialog
  [{:keys [tr loi on-close]}]
  (r/with-let [year   (r/atom utils/this-year)
               status (r/atom "out-of-service-permanently")]
    (let [locale   (tr)
          data     loi
          statuses (<== [::subs/delete-statuses])]

      [dialogs/dialog
       {:title         (tr :lipas.sports-site/delete (get-in data [:name locale]))
        :cancel-label  (tr :actions/cancel)
        :on-close      on-close
        :save-enabled? (some? status)
        :on-save       (fn []
                         (==> [::events/delete data @status @year])
                         (on-close))
        :save-label    (tr :actions/delete)}

       [:> Grid {:container true :spacing 2}
        [:> Grid {:item true :xs 12}
         [selects/select
          {:label     (tr :lipas.sports-site/delete-reason)
           :required  true
           :value     @status
           :items     statuses
           :on-change #(reset! status %)
           :value-fn  first
           :label-fn  (comp locale second)}]]

        (when (= "out-of-service-permanently" @status)
          [:> Grid {:item true :xs 12}
           [selects/year-selector
            {:label     (tr :time/year)
             :value     @year
             :on-change #(reset! year %)}]])]])))

(defn view
  []
  (r/with-let [delete-dialog-open? (r/atom false)]
    (let [logged-in?   (<== [:lipas.ui.user.subs/logged-in?])
          tr           (<== [:lipas.ui.subs/translator])
          locale       (tr)
          view-mode    (<== [::subs/view-mode])
          edits-valid? (<== [::subs/edits-valid?])
          edit-data    (<== [::subs/editing-loi])
          geoms        (<== [::subs/geoms])]
      [:<>

       [:> Tabs
        {:style          {:margin-top "0.5em"}
         :value          (name locale)
         :indicator-color "primary"
         :text-color     "inherit"
         :on-change      #(==> [:lipas.ui.events/set-translator (keyword %2)])}
        [:> Tab {:value "fi" :label "Suomi"}]
        [:> Tab {:value "se" :label "Svenska"}]
        [:> Tab {:value "en" :label "English"}]]

       [form
        {:tr         tr
         :locale     locale
         :view-mode  view-mode
         :read-only? (= :display view-mode)}]

       (when (and @delete-dialog-open? logged-in? (#{:display} view-mode))
         [delete-dialog
          {:tr       tr
           :loi      edit-data
           :on-close #(reset! delete-dialog-open? false)}])

       [layouts/floating-container
        {:bottom 0 :background-color "transparent"}
        [:> Grid {:container true :spacing 1 :align-items "center" :style {:padding "0.5em"}}

         (when (and logged-in? (= :display view-mode))
           [:> Grid {:item true}
            [buttons/edit-button
             {:color    "secondary"
              :disabled false
              :active?  (= :editing view-mode)
              :on-click #(==> [::events/start-editing])
              :tooltip  (tr :actions/edit)}]])

         (when (and  logged-in? (#{:editing :adding} view-mode))
           [:> Grid {:item true}
            [buttons/save-button
             {:color    "secondary"
              :disabled (not edits-valid?)
              :on-click #(==> [::events/save edit-data geoms])
              :tooltip  (tr :actions/save)}]])

         (when (and logged-in? (#{:editing :adding} view-mode))
           [:> Grid {:item true}
            [buttons/discard-button
             {:disabled false
              :on-click #(==> [::events/discard-edits])}]])

         (when (and logged-in? (#{:display} view-mode))
           [:> Grid {:item true}
            [buttons/delete-button
             {:disabled false
              :on-click #(reset! delete-dialog-open? true)
              :tooltip  (tr :actions/delete)}]])]]])))
