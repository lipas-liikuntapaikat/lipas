(ns lipas.ui.sports-sites.events
  (:require [ajax.core :as ajax]
            [clojure.string :as str]
            [lipas.data.owners :as owners-data]
            [lipas.roles :as roles]
            [lipas.ui.interceptors :as interceptors]
            [lipas.ui.sports-sites.save :as save]
            [lipas.ui.utils :as utils]
            [lipas.utils :as cutils]
            [re-frame.core :as rf]
            [reitit.frontend.easy :as rfe]))

(rf/reg-event-fx ::edit-site
  (fn [{:keys [db]} [_ lipas-id]]
    (let [site (get-in db [:sports-sites lipas-id])
          rev  (-> (utils/make-revision site (utils/timestamp))
                   (utils/make-editable))]
      {:db (-> db
               (assoc-in [:sports-sites lipas-id :editing] rev)
               (assoc-in [:sports-sites :name-check] {}))
       :fx [[:dispatch [:lipas.ui.sports-sites.activities.events/clear]]]})))

(defmulti calc-derived-fields-for-type (comp :type-code :type))

(defmethod calc-derived-fields-for-type :default
  [sports-site]
  sports-site)

(defn calc-derived-fields [db sports-site]
  (-> sports-site
      (calc-derived-fields-for-type)
      ;; IF has :ptv key, initialize the default parameters to that map.
      ;; :languages is intentionally NOT stamped here — the backend derives it
      ;; from the live org config at sync time. Historical note: a stale
      ;; hardcoded lookup here caused multi-language orgs to export Finnish-only.
      ;; NOTE: Does add extra slowness to any ::edit-field calls...
      (cond->
        (:ptv sports-site)
        ;; ...except :sync-enabled: sync is switched on only explicitly (PTV
        ;; tab switch / wizard). Defaulting it here turned any `:ptv` map
        ;; lacking the key into sync-on on the next edit.
        (update :ptv #(merge (dissoc (:default-settings (:ptv db)) :sync-enabled) %))

        (and (:sync-enabled (:ptv sports-site))
             (:delete-existing (:ptv sports-site)))
        (update :ptv dissoc :delete-existing))))

(rf/reg-event-db ::calc-derived-fields
  (fn [db [_ lipas-id sports-site]]
    (assoc-in db [:sports-sites lipas-id :editing] (calc-derived-fields db sports-site))))

(rf/reg-event-fx ::edit-field
  (fn [{:keys [db]} [_ lipas-id path value]]
    (let [new-db (utils/set-field db (into [:sports-sites lipas-id :editing] path) value)]
      {:db       new-db
       :dispatch [::calc-derived-fields lipas-id (get-in new-db [:sports-sites lipas-id :editing])]})))

(rf/reg-event-fx ::edit-fields
  (fn [{:keys [db]} [_ lipas-id path->value]]
    (let [new-db (-> path->value
                     (update-keys (fn [path] (into [:sports-sites lipas-id :editing] path)))
                     (->> (reduce-kv utils/set-field db)))]
      {:db       new-db
       :dispatch [::calc-derived-fields lipas-id (get-in new-db [:sports-sites lipas-id :editing])]})))

(rf/reg-event-fx ::discard-edits
  (fn [{:keys [db]} [_ lipas-id]]
    {:db (assoc-in db [:sports-sites lipas-id :editing] nil)
     :fx [[:dispatch [:lipas.ui.sports-sites.activities.events/clear]]]}))

(defn site-changed?
  "Whether the save that failed with `error` was refused because the site has
  a newer version than the one the edit was made from."
  [error]
  (= "sports-site-changed" (-> error :response :type)))

;; Save revision (data). Triggers REST-api call
(rf/reg-event-fx ::commit-rev
  [interceptors/check-token]
  (fn [{:keys [db]} [_ rev draft? on-success on-failure]]
    (let [token  (-> db :user :login :token)
          params (when draft? "?draft=true")]
      {:db (assoc-in db [:sports-sites :save-in-progress?] true)
       :http-xhrio
       {:method          :post
        :headers         {:Authorization (str "Token " token)}
        :uri             (str (:backend-url db) "/sports-sites" params)
        :params          rev
        :format          (ajax/json-request-format)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success      [::save-success on-success]
        :on-failure      [::save-failure on-failure]}})))

;; Save by lipas-id. Sets :event-date to current-timestamp.
(rf/reg-event-fx ::save-edits
  (fn [{:keys [db]} [_ lipas-id on-success on-failure]]
    (let [rev    (save/edit->revision (get-in db [:sports-sites :types])
                                      (get-in db [:sports-sites lipas-id :editing])
                                      (utils/timestamp))
          draft? false]
      {:dispatch [::commit-rev rev draft? on-success on-failure]})))

(rf/reg-event-fx ::save-success
  (fn [{:keys [db]} [_ on-success result]]
   ;; `on-success` is a function that returns vector of events to be
   ;; dispatched.
    (let [tr              (-> db :translator)
          lipas-id        (-> result :lipas-id)
          dispatch-extras (when on-success (on-success result))
          ;; This save's sync was refused over a change made in PTV that
          ;; nobody has reviewed (a quick edit, a status change): the site
          ;; is saved but PTV isn't. The error is on the revision this save
          ;; wrote (:at), not one an earlier save left.
          error           (-> result :ptv :error)
          not-reviewed?   (and (= "ptv-not-reviewed" (some-> (:type error) name))
                               (some? (:at error))
                               (= (:at error) (:event-date result)))]
      {:db             (-> db
                           (utils/add-to-db result)
                           (assoc-in [:sports-sites lipas-id :editing] nil)
                           (assoc-in [:sports-sites :save-in-progress?] false))
       :dispatch-n     (cond-> (into
                                 [[:lipas.ui.events/set-active-notification
                                   {:message  (tr :notifications/save-success)
                                    :success? true}]]
                                 dispatch-extras)
                         ;; not when some other site is saved meanwhile
                         (get-in db [:sports-sites lipas-id :editing])
                         (conj [:lipas.ui.sports-sites.activities.events/clear])
                         ;; the handler lives in the lazy :ptv module
                         not-reviewed? (conj [:lipas.ui.lazy/load-then :ptv
                                              [:lipas.ui.ptv.events/notify-if-sync-failed result]]))
       :tracker/event! ["sports-site" "save" "lipas-id" lipas-id]})))

(rf/reg-event-fx ::site-changed
  ;; The backend refused the save of a form or a table row, because the site
  ;; has a newer version than the one the edit was made from. What the user
  ;; typed stays where it is, and `message` says how to go on from there.
  (fn [{:keys [db]} [_ lipas-id message]]
    (let [tr   (:translator db)
          href (rfe/href :lipas.ui.routes.map/details-view {:lipas-id lipas-id})]
      {:dispatch-n
       ;; in place of ::save-failure's own
       [[:lipas.ui.events/set-active-notification nil]
        [:lipas.ui.events/confirm-with
         {:title            (tr :confirm/site-changed-title)
          :message          message
          :cancel-label     (tr :confirm/keep-editing)
          :confirm-label    (tr :confirm/open-newest-version)
          :confirm-primary? true
          :dismissible?     true
          ;; Not through an event: browsers let only a click open a tab.
          :on-confirm       #(js/window.open href "_blank")}]]})))

(rf/reg-event-fx ::save-failure
  (fn [{:keys [db]} [_ on-failure error]]
    (let [tr     (:translator db)
          body   (:response error)
          ;; PTV gate rejections (lipas.backend.core/check-ptv-save!) say what
          ;; to fix; everything else keeps the generic message.
          notification
          (case (:type body)
            "ptv-sync-blocked"
            {:title    (tr :ptv/sync-blocked-title)
             ;; Inlined (not lipas.ui.ptv.events/blocker-messages): this ns
             ;; is in the base bundle, the PTV UI is a lazy module.
             ;; "ptv/no-org" -> :ptv/blocker-no-org
             :message  (str/join " " (conj (mapv #(tr (keyword "ptv" (str "blocker-" (name (keyword %)))))
                                                 (sort (:blockers body)))
                                           (tr :ptv/sync-blocked-hint)))
             :severity :error
             :sticky?  true}

            "ptv-org-mismatch"
            {:message (tr :ptv/org-mismatch) :success? false}

            ;; For a save with nothing typed, such as closing the site: its
            ;; `on-failure` loads the newest version. The forms' own
            ;; dispatches ::site-changed.
            "sports-site-changed"
            {:title    (tr :confirm/site-changed-title)
             :message  (tr :confirm/site-changed-nothing-saved)
             :severity :warning
             :sticky?  true}

            {:message  (tr :notifications/save-failed)
             :success? false})]
      {:db           (-> db
                         (assoc-in [:sports-sites :errors (utils/timestamp)] error)
                         (assoc-in [:sports-sites :save-in-progress?] false))
       :dispatch-n   (into
                       [[:lipas.ui.events/set-active-notification notification]]
                       (when on-failure (on-failure error)))
       :tracker/event! ["error" "save-sports-site-failure"]})))

(rf/reg-event-fx ::get-success
  (fn [{:keys [db]} [_ sites]]
    {:db (reduce utils/add-to-db db sites)}))

(rf/reg-event-fx ::get-failure
  (fn [{:keys [db]} [_ error]]
    (let [tr (:translator db)]
      {:db       (assoc-in db [:errors :sports-sites (utils/timestamp)] error)
       :dispatch [:lipas.ui.events/set-active-notification
                  {:message  (tr :notifications/get-failed)
                   :success? false}]})))

(rf/reg-event-fx ::get-by-type-code
  (fn [{:keys [db]} [_ type-code]]
    {:http-xhrio
     {:method          :get
      :uri             (str (:backend-url db) "/sports-sites/type/" type-code)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success      [::get-success]
      :on-failure      [::get-failure]}}))

(rf/reg-event-fx ::get-success-single
  (fn [{:keys [db]} [_ on-success site]]
    {:db         (utils/add-to-db db site)
     :dispatch-n (or on-success [])}))

(rf/reg-event-fx ::get
  (fn [{:keys [db]} [_ lipas-id on-success]]
    {:http-xhrio
     {:method          :get
      :uri             (str (:backend-url db) "/sports-sites/" lipas-id)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success      [::get-success-single on-success]
      :on-failure      [::get-failure]}}))

(rf/reg-event-fx ::get-history
  (fn [{:keys [db]} [_ lipas-id]]
    {:http-xhrio
     {:method          :get
      :uri             (str (:backend-url db) "/sports-sites/history/" lipas-id)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success      [::get-success]
      :on-failure      [::get-failure]}}))

(rf/reg-event-fx ::download-contacts-report
  (fn [{:keys [db]} [_ data headers]]
    (let [tr     (:translator db)
          config {:filename (tr :reports/contacts)
                  :sheet
                  {:data (utils/->excel-data headers data)}}]
      {:lipas.ui.effects/download-excel! config})))

(rf/reg-event-fx ::start-adding-new-site
  (fn [{:keys [db]} [_ template opts]]
    {:db       (-> db
                   (assoc-in [:new-sports-site :adding?] true)
                   (assoc-in [:new-sports-site :template] template)
                   (update :new-sports-site merge opts))
     :dispatch-n [[:lipas.ui.search.events/clear-filters]
                  [:lipas.ui.search.events/set-results-view :list]
                  [::clear-name-check]]}))

(rf/reg-event-db ::discard-new-site
  (fn [db [_]]
    (-> db
        (update :new-sports-site dissoc :adding-planning-site?)
        (assoc-in [:new-sports-site :adding?] false)
        (assoc-in [:new-sports-site :type] nil)
        (assoc-in [:new-sports-site :data] nil)
        (assoc-in [:new-sports-site :template] nil))))

(rf/reg-event-db ::select-new-site-type
  (fn [db [_ type-code]]
    (assoc-in db [:new-sports-site :type] type-code)))

(rf/reg-event-fx ::init-new-site
  (fn [{:keys [db]} [_ type-code geoms]]
   ;; If city-code is not set yet, We guess it based on user
   ;; permissions.  TODO maybe use geolocation for better guesses
    (let [template  (or (-> db :new-sports-site :template) {})
          city-code (or
                      (-> db :new-sports-site :data :location :city :city-code)
                      (->> db
                           :user
                           :login
                           :permissions
                           :roles
                           (some (fn [role]
                                   ;; Take first city-code from a role that is limited based on city-code.
                                   ;; FIXME: Not sure if this makes much sense now, this doesn't work
                                   ;; if user only has roles with type-code etc.
                                   (when (contains? (:privileges (get roles/roles (:role role))) :site/create-edit)
                                     (first (:city-code role)))))))

          data      (cutils/deep-merge
                      {:status     "active"
                       :event-date (utils/timestamp)
                       :type       {:type-code type-code}
                       :location   {:geometries geoms
                                    :city       {:city-code city-code}}}
                      template)

          ;; Pre-fill org ownership: if the creator can own sites for exactly
          ;; one org, default the new site to that org (and lock :owner to the
          ;; org-type enum). The form lets them clear it for the legacy path.
          ;; Skipped when the template fixes :owner (e.g. analysis/planning).
          user      (-> db :user :login)
          ownable   (when-not (:owner template)
                      (->> (-> db :user :orgs)
                           (filter (fn [{:keys [id]}]
                                     (roles/check-privilege
                                       user {:org-id #{(str id)}} :site/create-edit)))))
          owner-org  (when (= 1 (count ownable)) (first ownable))
          ;; nil when the org's type has no :owner enum mapping — leave :owner
          ;; unset so the form's legacy owner select stays visible.
          owner-enum (when owner-org (owners-data/org-type->owner (:type owner-org)))
          data       (cond-> data
                       owner-org  (assoc :owner-org-id (str (:id owner-org)))
                       owner-enum (assoc :owner owner-enum))]
      {:db (-> db
               (update-in [:new-sports-site :data] cutils/deep-merge data)
               (update :new-sports-site dissoc :template))})))

(rf/reg-event-db ::calc-new-site-derived-fields
  (fn [db [_  sports-site]]
    (assoc-in db [:new-sports-site :data] (calc-derived-fields db sports-site))))

(rf/reg-event-fx ::edit-new-site-field
  (fn [{:keys [db]} [_ path value]]
    (let [new-db (utils/set-field db (into [:new-sports-site :data] path) value)]
      {:db new-db
       :dispatch [::calc-new-site-derived-fields (get-in new-db [:new-sports-site :data])]})))

(rf/reg-event-fx ::edit-new-site-fields
  (fn [{:keys [db]} [_ path->value]]
    (let [new-db (-> path->value
                     (update-keys (fn [path] (into [:new-sports-site :data] path)))
                     (->> (reduce-kv utils/set-field db)))]
      {:db       new-db
       :dispatch [::calc-new-site-derived-fields (get-in new-db [:new-sports-site :data])]})))

(rf/reg-event-db ::toggle-delete-dialog
  (fn [db _]
    (update-in db [:sports-sites :delete-dialog :open?] not)))

(rf/reg-event-db ::select-delete-status
  (fn [db [_ status]]
    (assoc-in db [:sports-sites :delete-dialog :selected-status] status)))

(rf/reg-event-db ::select-delete-year
  (fn [db [_ year]]
    (assoc-in db [:sports-sites :delete-dialog :selected-year] year)))

(rf/reg-event-fx ::delete
  ;; `reminder`: the message of a reminder to offer once the site is saved
  (fn [_db [_ data status year draft? reminder]]
    (let [closure?   (= "out-of-service-permanently" status)
          ;; Only a permanent closure takes the dialog's year: it's dated to
          ;; the end of that year and carries it as :decommission-year (the
          ;; backend carries a backdated closure over later revisions). The
          ;; year picker is hidden for other reasons, but its value lingers
          ;; when the user switches reason, so ignore it there.
          event-date (if (and closure? (not (utils/this-year? year)))
                       (utils/->end-of-year year)
                       (utils/timestamp))
          data       (-> data
                         (assoc :based-on (save/based-on data)
                                :event-date event-date
                                :status status)
                         (cond->
                           closure? (assoc :decommission-year (js/parseInt year 10))
                           (not closure?) (dissoc :decommission-year))
                         (utils/clean))
          on-success (fn [] (cond-> [[:lipas.ui.map.events/show-sports-site nil]
                                     [:lipas.ui.search.events/submit-search]
                                     [::select-delete-status nil]
                                     [::select-delete-year utils/this-year]]
                              reminder (conj [:lipas.ui.reminders.events/add reminder])))
          on-failure (fn [error]
                       (when (site-changed? error)
                         [[::get (:lipas-id data)]]))]
      {:dispatch [::commit-rev data draft? on-success on-failure]})))

(rf/reg-event-fx ::duplicate
  (fn [{:keys [db]} [_ rev]]
    (let [data (-> rev
                   (dissoc :lipas-id)
                   (assoc :event-date (utils/timestamp)
                          :status "active")
                   (update :activities cutils/regenerate-route-ids))]
      {:db (assoc-in db [:new-sports-site :data] data)})))

(rf/reg-event-fx ::resurrect
  (fn [{:keys [db]} [_ lipas-id on-success on-failure]]
    (let [site  (get-in db [:sports-sites lipas-id])
          rev   (-> (utils/make-revision site (utils/timestamp))
                    (utils/make-editable)
                    (assoc :status "active")
                    ;; an active site has no closure year
                    (dissoc :decommission-year)
                    (utils/make-saveable))
          draft false]
      {:dispatch [::commit-rev rev draft on-success on-failure]})))

(rf/reg-event-fx ::check-sports-site-name
  [interceptors/check-token]
  (fn [{:keys [db]} [_ lipas-id name]]
    (let [params {:lipas-id lipas-id :name name}]
      {:http-xhrio
       {:method          :post
        :uri             (str (:backend-url db) "/actions/check-sports-site-name")
        :params          params
        :format          (ajax/transit-request-format)
        :response-format (ajax/transit-response-format)
        :on-success      [::check-sports-site-name-success]
        :on-failure      [::check-sports-site-name-failure]}})))

(rf/reg-event-db ::check-sports-site-name-success
  (fn [db [_ resp]]
    (assoc-in db [:sports-sites :name-check :response] resp)))

(rf/reg-event-db ::check-sports-site-name-failure
  (fn [db [_ resp]]
    (assoc-in db [:sports-sites :name-check :error] resp)))

(rf/reg-event-db ::clear-name-check
  (fn [db _]
    (assoc-in db [:sports-sites :name-check] {})))
