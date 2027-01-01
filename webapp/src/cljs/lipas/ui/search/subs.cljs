(ns lipas.ui.search.subs
  (:require [lipas.data.status :as status]
            [lipas.roles :as roles]
            [lipas.schema.sports-sites :as sports-sites-schema]
            [lipas.schema.sports-sites.location :as location-schema]
            [lipas.ui.components.selects :as selects]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.search.db :as db]
            [lipas.ui.utils :as utils]
            [lipas.utils :as cutils]
            [re-frame.core :as rf]))

(rf/reg-sub ::filters
  (fn [db _]
    (-> db :search :filters)))

(defn filter-enabled? [x]
  (cond
    (seqable? x) (not-empty x)
    (false? x) nil
    :else x))

(rf/reg-sub ::filters-active?
  :<- [::filters]
  :<- [::search-string]
  :<- [:lipas.ui.login.subs/logged-in?]
  (fn [[filters search-str logged-in?] _]
    (let [default-db (if logged-in? db/default-db-logged-in db/default-db)]
      (or (not-empty search-str)
          (some (comp some? filter-enabled? second) (dissoc filters :statuses))
          (not= (-> default-db :filters :statuses) (:statuses filters))))))

(rf/reg-sub ::statuses
  ;; "incorrect-data" is offered as a search filter only to users who may
  ;; edit sites in any status (admins), so they can find, inspect and
  ;; resurrect such sites. For everyone else the status stays hidden.
  :<- [:lipas.ui.sports-sites.subs/statuses]
  :<- [:lipas.ui.user.subs/check-privilege
       {:city-code ::roles/any
        :type-code ::roles/any
        :activity ::roles/any
        :lipas-id ::roles/any
        :org-id ::roles/any}
       :site/edit-any-status]
  (fn [[statuses can-edit-any-status?] _]
    (if can-edit-any-status?
      statuses
      (dissoc statuses "incorrect-data"))))

(rf/reg-sub ::statuses-filter
  (fn [db _]
    (-> db :search :filters :statuses set)))

(rf/reg-sub ::types-filter
  (fn [db _]
    (-> db :search :filters :type-codes set)))

(rf/reg-sub ::geometry-types-filter
  (fn [db _]
    (-> db :search :filters :geometry-types set)))

(rf/reg-sub ::cities-filter
  (fn [db _]
    (-> db :search :filters :city-codes set)))

(rf/reg-sub ::admins-filter
  (fn [db _]
    (-> db :search :filters :admins set)))

(rf/reg-sub ::owners-filter
  (fn [db _]
    (-> db :search :filters :owners set)))

(rf/reg-sub ::construction-year-min-filter
  (fn [db _]
    (-> db :search :filters :construction-year-min)))

(rf/reg-sub ::construction-year-max-filter
  (fn [db _]
    (-> db :search :filters :construction-year-max)))

(rf/reg-sub ::edit-permission-filter
  (fn [db _]
    (-> db :search :filters :edit-permission?)))

(rf/reg-sub ::bounding-box-filter
  (fn [db _]
    (-> db :search :filters :bounding-box?)))

(rf/reg-sub ::properties-filters
  (fn [db _]
    (-> db :search :filters :properties-filters)))

(rf/reg-sub ::property-filter
  (fn [db [_ prop-key]]
    (-> db :search :filters :properties-filters prop-key)))

(rf/reg-sub ::search-string
  (fn [db _]
    (-> db :search :string)))

(rf/reg-sub ::search-results
  (fn [db _]
    (-> db :search :results)))

(rf/reg-sub ::search-results-fast
  (fn [db _]
    (-> db :search :results-fast)))

(rf/reg-sub ::search-results-total-count
  :<- [::search-results-fast]
  (fn [^js results _]
    (if results
      (some-> results .-hits .-total .-value)
      0)))

(defn ->table-entry
  [{:keys [locale types cities admins owners user]} hit]
  (let [site (:_source hit)
        type-code (-> site :type :type-code)
        city-code (-> site :location :city :city-code)]
    {:lipas-id (-> site :lipas-id)
     :score (-> hit :_score)
     :name (-> site :name)
     :name-localized.se (-> site :name-localized :se)
     :name-localized.en (-> site :name-localized :en)
     :marketing-name (-> site :marketing-name)
     :event-date (-> site :event-date utils/->short-date)
     :admin (-> site :admin)
     :owner (-> site :owner)
     :www (-> site :www)
     :email (-> site :email)
     :construction-year (-> site :construction-year)
     :renovation-years (-> site :renovation-years)
     :renovations (-> site :renovations)
     :phone-number (-> site :phone-number)
     :admin.name (-> site :admin admins locale)
     :owner.name (-> site :owner owners locale)
     :type.type-code type-code
     :type.name (get-in types [type-code :name locale])
     :type.main-category (-> site :search-meta :type :main-category :name locale)
     :type.sub-category (-> site :search-meta :type :sub-category :name locale)
     :location.address (-> site :location :address)
     :location.postal-code (-> site :location :postal-code)
     :location.postal-office (-> site :location :postal-office)
     :location.city.city-code city-code
     :location.city.name (get-in cities [city-code :name locale])
     :permission? (roles/check-privilege user (roles/site-roles-context site) :site/create-edit)}))

(defn ->table-entry2 [m hit]
  (->table-entry m (js->clj hit :keywordize-keys true)))

(rf/reg-sub ::search-results-table-data
  :<- [::search-results-fast]
  :<- [:lipas.ui.subs/translator]
  :<- [:lipas.ui.sports-sites.subs/active-types]
  :<- [:lipas.ui.sports-sites.subs/cities-by-city-code]
  :<- [:lipas.ui.sports-sites.subs/admins]
  :<- [:lipas.ui.sports-sites.subs/owners]
  :<- [:lipas.ui.user.subs/user-data]
  (fn [[^js results tr types cities admins owners user] _]
    (let [locale (tr)
          data {:types types
                :cities cities
                :locale locale
                :admins admins
                :owners owners
                :user user}
          hits (some-> results .-hits)]
      (when hits
        (->> (.-hits hits)
             (map (partial ->table-entry2 data))
             (sort-by :score utils/reverse-cmp))))))

(defn ->list-entry
  [{:keys [locale types cities]} hit]
  (let [site (:_source hit)
        type-code (-> site :type :type-code)
        city-code (-> site :location :city :city-code)]
    {:lipas-id (-> site :lipas-id)
     :score (-> hit :_score)
     :name (cutils/display-name site locale)
     :closed (status/out-of-service-label (:status site) locale)
     :type.type-code type-code
     :type.name (get-in types [type-code :name locale])
     :location.city.city-code city-code
     :location.city.name (get-in cities [city-code :name locale])}))

(rf/reg-sub ::search-results-list-data
  :<- [::search-results-fast]
  :<- [:lipas.ui.subs/translator]
  :<- [:lipas.ui.sports-sites.subs/active-types]
  :<- [:lipas.ui.sports-sites.subs/cities-by-city-code]
  (fn [[^js results tr types cities] _]
    (let [locale (tr)
          data {:types types :cities cities :locale locale}]
      (->> (-> (some-> results .-hits .-hits) (js->clj :keywordize-keys true))
           (map (partial ->list-entry data))
           (sort-by :score utils/reverse-cmp)
           vec))))

(rf/reg-sub ::tab
  (fn [db _]
    (-> db :search :tab)))

(def sports-site-filter-keys
  "The filters only the Liikuntapaikat tab has. The search string, map area,
  region and status apply to both tabs."
  [:type-codes :geometry-types :admins :owners :construction-year-min :construction-year-max
   :edit-permission? :properties-filters])

(rf/reg-sub ::sports-site-filters-active?
  :<- [::filters]
  (fn [filters _]
    (boolean (some (comp filter-enabled? filters) sports-site-filter-keys))))

(rf/reg-sub ::loi-filters-active?
  :<- [::filters]
  (fn [filters _]
    (boolean (filter-enabled? (:loi-types filters)))))

(rf/reg-sub ::loi-types-filter
  (fn [db _]
    (-> db :search :filters :loi-types set)))

(rf/reg-sub ::loi-search
  (fn [db _]
    (-> db :search :lois)))

(rf/reg-sub ::loi-results
  :<- [::loi-search]
  (fn [loi-search _]
    (:results loi-search)))

(rf/reg-sub ::loi-results-total-count
  :<- [::loi-search]
  (fn [loi-search _]
    (or (:total loi-search) 0)))

(rf/reg-sub ::loi-in-progress?
  :<- [::loi-search]
  (fn [loi-search _]
    (:in-progress? loi-search)))

(rf/reg-sub ::loi-pagination
  :<- [::loi-search]
  (fn [loi-search _]
    (:pagination loi-search)))

(defn ->loi-list-entry
  [{:keys [locale categories cities]} {:keys [id loi-category loi-type search-meta] :as loi}]
  (let [type-name (get-in categories [loi-category :types (keyword loi-type) :label locale])
        city-code (-> search-meta :location :city-codes first)]
    {:id id
     ;; Many LOIs, nature reserves especially, have no name: the type
     ;; names them then.
     :name (or (cutils/localized locale (:name loi)) type-name)
     :type-name type-name
     :city-name (get-in cities [city-code :name locale])}))

(rf/reg-sub ::loi-results-list-data
  :<- [::loi-results]
  :<- [:lipas.ui.subs/translator]
  :<- [:lipas.ui.loi.subs/loi-categories]
  :<- [:lipas.ui.sports-sites.subs/cities-by-city-code]
  (fn [[results tr categories cities] _]
    (let [data {:locale (tr) :categories categories :cities cities}]
      (mapv (partial ->loi-list-entry data) results))))

(rf/reg-sub ::search-results-view
  (fn [db _]
    (-> db :search :results-view)))

(rf/reg-sub ::active-tab
  ;; The tab the drawer shows: users without :loi/view have only
  ;; Liikuntapaikat.
  :<- [:lipas.ui.user.subs/can-view-lois?]
  :<- [::tab]
  (fn [[can-view-lois? tab] _]
    (if can-view-lois? tab :sports-site)))

(rf/reg-sub ::shown-results-view
  ;; Only Liikuntapaikat has a table. The Muut kohteet tab lists its LOIs
  ;; beside the map whichever view Liikuntapaikat was left in.
  :<- [::active-tab]
  :<- [::search-results-view]
  (fn [[tab results-view] _]
    (if (= :loi tab) :list results-view)))

(rf/reg-sub ::table-scroll-top
  (fn [db _]
    (-> db :search :table-scroll-top)))

(rf/reg-sub ::results-table-columns
  :<- [:lipas.ui.subs/translator]
  (fn [tr _]
    [[:name {:label (tr :lipas.sports-site/name)}]
     [:name-localized.se {:label (tr :lipas.sports-site/name-localized-se)}]
     [:name-localized.en {:label (tr :lipas.sports-site/name-localized-en)}]
     [:marketing-name {:label (tr :lipas.sports-site/marketing-name)}]
     [:type.name {:label (tr :type/name)}]
     [:type.main-category {:label (tr :type/main-category)}]
     [:type.sub-category {:label (tr :type/sub-category)}]
     [:admin.name {:label (tr :lipas.sports-site/admin)}]
     [:owner.name {:label (tr :lipas.sports-site/owner)}]
     [:construction-year {:label (tr :lipas.sports-site/construction-year)}]
     [:renovation-years {:label (tr :lipas.sports-site/renovation-years)}]
     [:location.city.name {:label (tr :lipas.location/city)}]
     [:location.address {:label (tr :lipas.location/address)}]
     [:location.postal-code {:label (tr :lipas.location/postal-code)}]
     [:location.postal-office {:label (tr :lipas.location/postal-office)}]
     [:www {:label (tr :lipas.sports-site/www)}]
     [:email {:label (tr :lipas.sports-site/email-public)}]
     [:phone-number {:label (tr :lipas.sports-site/phone-number)}]
     [:event-date {:label (tr :lipas.sports-site/event-date)}]
     [:lipas-id {:label "Lipas-id"}]]))

(rf/reg-sub ::selected-results-table-columns
  (fn [db _]
   ;; (conj :score) for debugging search results
    (-> db :search :selected-results-table-columns set)))

(rf/reg-sub ::results-table-specs
  (fn [_]
    {:email {:spec sports-sites-schema/email}
     :phone-number {:spec sports-sites-schema/phone-number}
     :www {:spec sports-sites-schema/www}
     :construction-year {:spec sports-sites-schema/construction-year}
     :renovation-years {:spec sports-sites-schema/renovation-years}
     :name {:spec sports-sites-schema/name :required? true}
     ;; Same constraints as the site form uses for localized names
     :name-localized.se {:spec sports-sites-schema/name}
     :name-localized.en {:spec sports-sites-schema/name}
     :location.postal-office {:spec location-schema/postal-office}
     :location.postal-code {:spec location-schema/postal-code :required? true}
     :marketing-name {:spec sports-sites-schema/marketing-name}
     :location.address {:spec location-schema/address :required? true}}))

(rf/reg-sub ::results-table-headers
  :<- [:lipas.ui.subs/translator]
  :<- [::selected-results-table-columns]
  :<- [::results-table-specs]
  :<- [:lipas.ui.user.subs/permission-to-types]
  :<- [:lipas.ui.user.subs/permission-to-cities]
  (fn [[tr selected-cols specs types cities] _]
    (->>
      [[:score {:label "score"}]
       [:name {:label (tr :lipas.sports-site/name)
               :form {:component text-fields/text-field}}]
       [:name-localized.se {:label (tr :lipas.sports-site/name-localized-se)
                            :form {:component text-fields/text-field}}]
       [:name-localized.en {:label (tr :lipas.sports-site/name-localized-en)
                            :form {:component text-fields/text-field}}]
       [:marketing-name {:label (tr :lipas.sports-site/marketing-name)
                         :form {:component text-fields/text-field}}]
       [:type.name {:label (tr :type/name)
                    :form
                    {:component selects/type-selector-single
                     :value-key :type.type-code
                     :props {:types types}}}]
       [:type.main-category {:label (tr :type/main-category)}]
       [:type.sub-category {:label (tr :type/sub-category)}]
       [:owner.name {:label (tr :lipas.sports-site/owner)
                     :form
                     {:component selects/owner-selector-single
                      :value-key :owner}}]
       [:admin.name {:label (tr :lipas.sports-site/admin)
                     :form
                     {:component selects/admin-selector-single
                      :value-key :admin}}]
       [:construction-year {:label (tr :lipas.sports-site/construction-year)
                            :form {:component selects/year-selector}}]
       [:renovation-years {:label (tr :lipas.sports-site/renovation-years)
                           :form
                           {:component selects/year-selector
                            :props {:multi? true}}}]
       [:location.city.name {:label (tr :lipas.location/city)
                             :form
                             {:component selects/city-selector-single
                              :props {:cities cities}
                              :value-key :location.city.city-code}}]
       [:location.address {:label (tr :lipas.location/address)
                           :form {:component text-fields/text-field}}]
       [:location.postal-code {:label (tr :lipas.location/postal-code)
                               :form {:component text-fields/text-field}}]
       [:location.postal-office {:label (tr :lipas.location/postal-office)
                                 :form {:component text-fields/text-field}}]
       [:www {:label (tr :lipas.sports-site/www)
              :form {:component text-fields/text-field}}]
       [:email {:label (tr :lipas.sports-site/email-public)
                :form {:component text-fields/text-field}}]
       [:phone-number {:label (tr :lipas.sports-site/phone-number)
                       :form {:component text-fields/text-field}}]
       [:event-date {:label (tr :lipas.sports-site/event-date)}]
       [:lipas-id {:label "Lipas-id"}]]
      (reduce
        (fn [res [k v]]
          (conj res [k (-> v
                           (assoc :hidden? (not (some? (selected-cols k))))
                           (assoc-in [:form :props :spec] (-> k specs :spec))
                           (assoc-in [:form :props :required] (-> k specs :required?)))]))
        []))))

(rf/reg-sub ::sort-opts
  (fn [db _]
    (-> db :search :sort)))

(rf/reg-sub ::pagination*
  (fn [db _]
    (-> db :search :pagination)))

(rf/reg-sub ::pagination
  :<- [::pagination*]
  :<- [:lipas.ui.subs/logged-in?]
  (fn [[pagination logged-in?] _]
    (if logged-in?
      (update pagination :page-sizes conj 5000)
      pagination)))

(rf/reg-sub ::in-progress?
  (fn [db _]
    (-> db :search :in-progress?)))

(rf/reg-sub ::allow-changing-bounding-box-filter?
  :<- [::pagination]
  (fn [_]
   ;;(>= 500 page-size)
    true))

(rf/reg-sub ::open-tab-filters-active?
  ;; Anything on in the filters box of the open tab
  :<- [::filters]
  :<- [::active-tab]
  :<- [::sports-site-filters-active?]
  :<- [::loi-filters-active?]
  :<- [:lipas.ui.login.subs/logged-in?]
  (fn [[filters tab sports-site-filters? loi-filters? logged-in?] _]
    (let [default-db (if logged-in? db/default-db-logged-in db/default-db)]
      (boolean
        (or (:bounding-box? filters)
            (filter-enabled? (:city-codes filters))
            (not= (-> default-db :filters :statuses) (:statuses filters))
            (case tab
              :sports-site sports-site-filters?
              :loi loi-filters?))))))

(rf/reg-sub ::save-dialog-open?
  (fn [db _]
    (-> db :search :save-dialog-open?)))

(rf/reg-sub ::quick-edit
  (fn [db _]
    (:quick-edit db)))
