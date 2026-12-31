(ns lipas.ui.org.events
  (:require [ajax.core :as ajax]
            [clojure.string :as str]
            [lipas.roles :as roles]
            [lipas.schema.org :as org-schema]
            [lipas.ui.utils :as ui-utils]
            [lipas.utils :as utils]
            [re-frame.core :as rf]))

(rf/reg-event-fx ::get-user-orgs-success
  (fn [{:keys [db]} [_ then resp]]
                   ;; `(or resp [])` so [:user :orgs] is always non-nil after a
                   ;; fetch — ::init-view re-fetches only while it's nil, so the
                   ;; `:then` continuation can't loop.
    (cond-> {:db (assoc-in db [:user :orgs] (or resp []))}
      then (assoc :dispatch then))))

(rf/reg-event-fx ::get-user-orgs
                 ;; Optional `{:then [event ...]}` is dispatched after the orgs
                 ;; land in app-db (continuation, e.g. re-running ::init-view).
  (fn [{:keys [db]} [_ {:keys [then]}]]
    (let [token (-> db :user :login :token)]
      {:http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/get-current-user-orgs")
        :headers {:Authorization (str "Token " token)}
        :params {}
        :format (ajax/json-request-format)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success [::get-user-orgs-success then]
        :on-failure [::failure]}})))

(rf/reg-event-db ::get-org-users-success
  (fn [db [_ resp]]
    (assoc-in db [:org :users] resp)))

(rf/reg-event-fx ::get-org-users
  (fn [{:keys [db]} [_ org-id]]
    (let [token (-> db :user :login :token)]
      {:http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/get-org-members")
        :headers {:Authorization (str "Token " token)}
        :params {:org-id org-id}
        :format (ajax/json-request-format)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success [::get-org-users-success]
        :on-failure [::failure]}})))

(defn- init-ptv-data
  "Ensure ptv-data has explicit defaults for fields the strict
  `ptv-config-update` schema requires. Without these defaults the
  Save button stays disabled — either because legacy rows lack
  :sync-enabled, or because selectors render a default value
  (:owners) that never gets written to app-db until the user
  actively interacts with them."
  [ptv-data]
  (merge {:sync-enabled false
          :owners ["city" "city-main-owner"]}
         ptv-data))

(defn- init-org [org]
  (when org
    (update org :ptv-data init-ptv-data)))

(def ^:private org-tabs
  #{"instructions" "our-sites" "notes" "overview" "members" "roles-templates" "ptv" "history"})

(rf/reg-event-fx ::init-view
  ;; `tab` (optional, from ?tab=) picks the landing tab; unknown → default.
  (fn [{:keys [db]} [_ org-id tab]]
    (let [user-data (get-in db [:user :login])
          is-lipas-admin? (roles/check-privilege user-data {} :users/manage)
          user-orgs (-> db :user :orgs)
          is-new? (= "new" org-id)
          current-org (if is-new?
                        {:id (random-uuid)
                         :name ""
                         :access-level org-schema/default-access-level
                         :data {:primary-contact {}}
                         :ptv-data (init-ptv-data {})}
                        (when user-orgs
                          (some (fn [o]
                                  (when (= org-id (str (:id o)))
                                    (init-org o)))
                                user-orgs)))
          fx (cond-> []
               (not is-new?) (conj [:dispatch [::get-org-users org-id]])
               ;; 403s (→ []) unless the user may manage this org's members
               (not is-new?) (conj [:dispatch [::fetch-ptv-member-suggestions org-id]])
               is-lipas-admin? (conj [:dispatch [::get-takeover-requests "requested"]])
                              ;; Land on the default "our-sites" tab and load its
                              ;; data via the normal tab path (also fetches the
                              ;; owned-site count for the setup-checklist step ③).
               (not is-new?) (conj [:dispatch [::set-current-tab (or (org-tabs tab) "our-sites")]])
                              ;; Orgs not loaded yet (e.g. direct navigation /
                              ;; page refresh) → fetch them and re-init once
                              ;; they've landed in app-db.
               (and (nil? user-orgs) (not is-new?))
               (conj [:dispatch [::get-user-orgs {:then [::init-view org-id tab]}]]))]
      {:fx fx
       :db (assoc db :org {:org-id org-id
                           :editing-org current-org})})))

(rf/reg-event-db ::edit-org
  (fn [db [_ path value]]
    (assoc-in db (into [:org :editing-org] path) value)))

(rf/reg-event-fx ::set-current-tab
  (fn [{:keys [db]} [_ tab]]
    (let [org-id (get-in db [:org :org-id])]
      (cond-> {:db (assoc-in db [:org :current-tab] tab)}
                       ;; Initialize bulk operations when switching to that tab
        (= tab "bulk-operations")
        (assoc :dispatch [:lipas.ui.bulk-operations.events/init {:org-id org-id}])

                       ;; Lazily load data for the new org-management tabs
                       ;; The Our-sites list is driven by bulk-ops' editable-sites
                       ;; (owned ∪ granted, with :owned?); the "editable"
                       ;; fetch is only the setup-checklist's count.
        (= tab "our-sites")
        (assoc :fx [[:dispatch [:lipas.ui.bulk-operations.events/init {:org-id org-id}]]
                    [:dispatch [::get-org-sites org-id "editable"]]])

        (= tab "history")
        (assoc :dispatch [::get-org-history org-id])

                       ;; Seed the lipas-admin catalog editor from the org's catalog
        (= tab "roles-templates")
        (assoc-in [:db :org :catalog-editor]
                  (get-in db [:org :editing-org :role-templates] {}))))))

(rf/reg-event-fx ::save-org-success
  (fn [{:keys [db]} [_ org new? _resp]]
    (let [tr (:translator db)
          base-fx [[:dispatch [::get-user-orgs]]
                   [:dispatch [:lipas.ui.events/set-active-notification
                               {:message (tr :notifications/save-success)
                                :success? true}]]]
          selected-ptv-org? (and (:id org)
                                 (= (str (:id org)) (str (get-in db [:ptv :selected-org :id]))))]
      ;; The PTV views cache the orgs' PTV config (e.g. :supported-languages).
      ;; Drop the cache so the next PTV view refetches it, and refresh the
      ;; selected org in place, so a language enabled here shows up without a
      ;; page reload.
      {:db (cond-> (update db :ptv dissoc :ptv-orgs)
             selected-ptv-org? (assoc-in [:ptv :selected-org :ptv-data] (:ptv-data org)))
       :fx (if new?
             (conj base-fx
                   [:dispatch [:lipas.ui.events/navigate :lipas.ui.routes/orgs]])
             base-fx)})))

;; Nearly same as in ui.admin.events
(rf/reg-event-fx ::save-org
  (fn [{:keys [db]} [_ org]]
    (let [token (-> db :user :login :token)
          ;; Clean up the org data before sending
          body (-> org
                   ;; Remove old phone field if it exists in data
                   (update :data #(dissoc % :phone))
                   ;; org-schema/org requires :id as a uuid; the loaded org carries
                   ;; it as a string (JSON), so coerce before sending (transit
                   ;; round-trips a real uuid).
                   (update :id #(if (string? %) (uuid %) %)))
          ;; Check if we're on the "new" route
          org-id (get-in db [:org :org-id])
          new? (= "new" org-id)]
      {:http-xhrio
       {:method :post
        :uri (if new?
               (str (:backend-url db) "/actions/create-org")
               (str (:backend-url db) "/actions/update-org"))
        :headers {:Authorization (str "Token " token)}
        :params body
        :format (ajax/transit-request-format)
        :response-format (ajax/transit-response-format)
        :on-success [::save-org-success org new?]
        :on-failure [::failure]}})))

;; Bulk operations integration
(rf/reg-event-fx ::init-bulk-operations
  (fn [_ [_ org-id]]
    {:dispatch [:lipas.ui.bulk-operations.events/init {:org-id org-id}]}))

 ;; PTV configuration events
(rf/reg-event-fx ::fetch-ptv-language-usage
  ;; How many of the PTV org's published service locations each language
  ;; version is in, for warning before a language is removed from the config.
  ;; Fetched once per PTV org; a failure leaves it empty (no warning).
  (fn [{:keys [db]} [_ ptv-org-id]]
    (when (and ptv-org-id
               (not (contains? (get-in db [:org :ptv-language-usage]) ptv-org-id)))
      {:db (assoc-in db [:org :ptv-language-usage ptv-org-id] {})
       :http-xhrio {:method :post
                    :uri (str (:backend-url db) "/actions/get-ptv-language-usage")
                    :headers {:Authorization (str "Token " (-> db :user :login :token))}
                    :params {:ptv-org-id ptv-org-id}
                    :format (ajax/transit-request-format)
                    :response-format (ajax/transit-response-format)
                    :on-success [::fetch-ptv-language-usage-success ptv-org-id]
                    :on-failure [::fetch-ptv-language-usage-failure ptv-org-id]}})))

(rf/reg-event-db ::fetch-ptv-language-usage-success
  (fn [db [_ ptv-org-id resp]]
    (assoc-in db [:org :ptv-language-usage ptv-org-id] resp)))

(rf/reg-event-db ::fetch-ptv-language-usage-failure
  (fn [db _] db))

(rf/reg-event-fx ::save-ptv-config-success
  (fn [{:keys [db]} [_ org-id ptv-config _resp]]
    (let [tr (:translator db)]
      {:db (update-in db [:user :orgs]
                      (fn [orgs]
                        (mapv (fn [org]
                                (if (= (:id org) org-id)
                                  (assoc org :ptv-data ptv-config)
                                  org))
                              orgs)))
       :fx [[:dispatch [:lipas.ui.events/set-active-notification
                        {:message (tr :lipas.org.ptv/save-success)
                         :success? true}]]]})))

(rf/reg-event-fx ::save-ptv-config
  (fn [{:keys [db]} [_]]
    (let [token (-> db :user :login :token)
          org (get-in db [:org :editing-org])
          org-id (:id org)
          ptv-config (utils/clean (:ptv-data org))]
      {:http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/update-org-ptv-config")
        :headers {:Authorization (str "Token " token)}
        :params {:org-id org-id :ptv-config ptv-config}
        :format (ajax/json-request-format)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success [::save-ptv-config-success org-id ptv-config]
        :on-failure [::failure]}})))

 ;; Generic failure handler
(rf/reg-event-fx ::failure
  (fn [{:keys [db]} [_ resp]]
    (let [tr (:translator db)]
      {:dispatch [:lipas.ui.events/set-active-notification
                  {:message (or (-> resp :response :message)
                                (-> resp :response :error)
                                (tr :error/unknown))
                   :success? false}]})))

 ;; TODO placeholder handler - logs error for now

;; =====================================================================
;; Org-management self-service (UX-P1 / Phase A)
;; =====================================================================

(defn- token [db] (-> db :user :login :token))

(defn- auth-headers [db] {:Authorization (str "Token " (token db))})

(rf/reg-event-db ::set-invite-member-form
  (fn [db [_ path value]]
    (assoc-in db (into [:org :invite-member-form] path) value)))

;; Email is the single source of truth (no separate user-id path). Editing it
;; invalidates any prior existence verdict so stale status never lingers.
(rf/reg-event-db ::set-invite-email
  (fn [db [_ email]]
    (update-in db [:org :invite-member-form]
               assoc :email email :existing? nil :checking? false)))

(rf/reg-event-db ::clear-invite-member-form
  (fn [db _]
    (assoc-in db [:org :invite-member-form] {})))

(def ^:private email-re #".+@.+\..+")

;; Live "is this already a LIPAS account?" check (org-scoped, GDPR-safe — see
;; the backend endpoint). Drives the invite form's inline status + button label.
(rf/reg-event-fx ::check-existing-user
  (fn [{:keys [db]} [_ org-id]]
    (let [email (some-> (get-in db [:org :invite-member-form :email]) str/trim)]
      (if (and email (re-matches email-re email))
        {:db (assoc-in db [:org :invite-member-form :checking?] true)
         :http-xhrio
         {:method :post
          :uri (str (:backend-url db) "/actions/check-is-existing-user")
          :headers (auth-headers db)
          :params {:org-id org-id :email email}
          :format (ajax/json-request-format)
          :response-format (ajax/json-response-format {:keywords? true})
          :on-success [::check-existing-user-success]
          :on-failure [::failure]}}
        {}))))

(rf/reg-event-db ::check-existing-user-success
  (fn [db [_ resp]]
    (update-in db [:org :invite-member-form]
               assoc :checking? false :existing? (:exists resp))))

(rf/reg-event-fx ::invite-member
  (fn [{:keys [db]} [_ org-id]]
    (let [form (get-in db [:org :invite-member-form])
          email (some-> (:email form) str/trim)
          roles (vec (:roles form))]
      (if (seq email)
        {:http-xhrio
         {:method :post
          :uri (str (:backend-url db) "/actions/invite-org-member")
          :headers (auth-headers db)
          :params {:org-id org-id
                   :email email
                   :roles roles
                   :login-url (str (ui-utils/base-url) "/#/kirjaudu")}
          :format (ajax/json-request-format)
          :response-format (ajax/json-response-format {:keywords? true})
          :on-success [::invite-member-success org-id email]
          :on-failure [::invite-member-failure]}}
        {:fx [[:dispatch [:lipas.ui.events/set-active-notification
                          {:message ((:translator db) :lipas.org/invite-email-missing)
                           :success? false}]]]}))))

(rf/reg-event-fx ::invite-member-failure
                 ;; The backend rejects inviting an existing member with 409
                 ;; {:type "already-member"} (a re-invite would silently reset
                 ;; their roles) — show a localized toast for that case instead
                 ;; of the server's English message.
  (fn [{:keys [db]} [_ resp]]
    (let [tr (:translator db)]
      (if (= "already-member" (-> resp :response :type))
        {:fx [[:dispatch [:lipas.ui.events/set-active-notification
                          {:message (tr :lipas.org/already-member)
                           :success? false}]]]}
        {:fx [[:dispatch [::failure resp]]]}))))

(rf/reg-event-fx ::invite-member-success
                 ;; The response's :new-account? tells us what actually happened,
                 ;; so the toast is accurate whether we invited or added.
  (fn [{:keys [db]} [_ org-id email resp]]
    (let [tr (:translator db)]
      {:fx [[:dispatch [::get-org-users org-id]]
            [:dispatch [::clear-invite-member-form]]
            [:dispatch [:lipas.ui.events/set-active-notification
                        {:message (if (:new-account? resp)
                                    (tr :lipas.org/invite-sent email)
                                    (tr :lipas.org/invite-member-added email))
                         :success? true}]]]})))

(rf/reg-event-fx ::set-member-roles
  (fn [{:keys [db]} [_ org-id user-id roles]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/set-org-member-roles")
      :headers (auth-headers db)
      :params {:org-id org-id :user-id user-id :roles (vec roles)}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-org-users org-id]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::remove-member
  (fn [{:keys [db]} [_ org-id user-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/remove-org-member")
      :headers (auth-headers db)
      :params {:org-id org-id :user-id user-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-org-users org-id]
      :on-failure [::failure]}}))

;; --- Catalog editor (lipas-admin): a local map {key {:label :roles [specs]}}
;; seeded on tab switch (::set-current-tab), saved via ::edit-template-catalog ---
(defn- gen-template-key
  "A unique catalog key. Prefers `preferred` when free, else rooli-N."
  [catalog preferred]
  (if (and preferred (not (contains? catalog preferred)))
    preferred
    (->> (range 1 1000)
         (map #(keyword (str "rooli-" %)))
         (remove (set (keys catalog)))
         first)))

(rf/reg-event-db ::add-template
  (fn [db [_ {:keys [key label roles]}]]
    (let [catalog (get-in db [:org :catalog-editor] {})
          k (gen-template-key catalog key)]
      (assoc-in db [:org :catalog-editor k]
                {:label (or label "") :roles (or roles [{}])}))))

(rf/reg-event-db ::remove-template
  (fn [db [_ tkey]]
    (update-in db [:org :catalog-editor] dissoc tkey)))

(rf/reg-event-db ::set-template-label
  (fn [db [_ tkey label]]
    (assoc-in db [:org :catalog-editor tkey :label] label)))

(rf/reg-event-db ::add-template-role
  (fn [db [_ tkey]]
    (update-in db [:org :catalog-editor tkey :roles] (fnil conj []) {})))

(rf/reg-event-db ::remove-template-role
  (fn [db [_ tkey idx]]
    (update-in db [:org :catalog-editor tkey :roles]
               (fn [roles] (vec (concat (subvec roles 0 idx)
                                        (subvec roles (inc idx))))))))

(rf/reg-event-db ::set-template-role
                 ;; role changed → reset to {:role <name>} (drop stale context keys)
  (fn [db [_ tkey idx role-kw]]
    (assoc-in db [:org :catalog-editor tkey :roles idx]
              (if role-kw {:role (name role-kw)} {}))))

(rf/reg-event-db ::set-template-role-context
  (fn [db [_ tkey idx k vals]]
    (let [path [:org :catalog-editor tkey :roles idx]]
      (if (seq vals)
        (update-in db path assoc k (vec vals))
        (update-in db path dissoc k)))))

(defn- sanitize-catalog
  "Drop half-filled role-specs (no `:role` yet) before saving so the working
  editor copy — which seeds new rows as empty `{}` — never fails the strict
  catalog schema on the backend. Also collapse exact-duplicate specs so a
  template never carries the same grant twice (it would render twice and grant
  nothing extra)."
  [catalog]
  (into {} (map (fn [[k entry]]
                  [k (update entry :roles #(vec (distinct (filter :role %))))]))
        catalog))

(rf/reg-event-fx ::edit-template-catalog
  (fn [{:keys [db]} [_ org-id role-templates]]
    (let [role-templates (sanitize-catalog role-templates)]
      {:http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/update-org-role-templates")
        :headers (auth-headers db)
        :params {:org-id (utils/->uuid-safe org-id) :role-templates role-templates}
        :format (ajax/transit-request-format)
        :response-format (ajax/transit-response-format)
        :on-success [::edit-template-catalog-success org-id role-templates]
        :on-failure [::failure]}})))

(rf/reg-event-fx ::edit-template-catalog-success
  (fn [{:keys [db]} [_ _org-id role-templates _resp]]
    {:db (assoc-in db [:org :editing-org :role-templates] role-templates)
     :fx [[:dispatch [::get-user-orgs]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/templates-saved)
                       :success? true}]]]}))

;; =====================================================================
;; Our sites (UX-P2 / Phase D)
;; =====================================================================

(rf/reg-event-db ::get-org-sites-success
  (fn [db [_ flt resp]]
    (assoc-in db [:org :sites (keyword flt)] resp)))

(rf/reg-event-fx ::get-org-sites
                 ;; count-only: the FE consumes only the :total (the card /
                 ;; setup-checklist owned-count) — no need to ship 2000 docs.
  (fn [{:keys [db]} [_ org-id flt]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/get-org-sites")
      :headers (auth-headers db)
      :params {:org-id org-id :filter flt :count-only true}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-org-sites-success flt]
      :on-failure [::failure]}}))

(rf/reg-event-db ::get-site-editors-success
  (fn [db [_ lipas-id resp]]
    (assoc-in db [:org :site-editors lipas-id] resp)))

(rf/reg-event-fx ::get-site-editors
  (fn [{:keys [db]} [_ lipas-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/get-site-editors")
      :headers (auth-headers db)
      :params {:lipas-id lipas-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-site-editors-success lipas-id]
      :on-failure [::failure]}}))

(rf/reg-event-db ::get-site-edit-history-success
  (fn [db [_ lipas-id resp]]
    (assoc-in db [:org :site-edit-history lipas-id] resp)))

(rf/reg-event-fx ::get-site-edit-history
  (fn [{:keys [db]} [_ lipas-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/get-site-edit-history")
      :headers (auth-headers db)
      :params {:lipas-id lipas-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-site-edit-history-success lipas-id]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::grant-site-edit
  (fn [{:keys [db]} [_ org-id lipas-id grantee-org-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/grant-site-edit")
      :headers (auth-headers db)
      :params {:org-id (utils/->uuid-safe org-id) :lipas-id lipas-id :grantee-org-id (utils/->uuid-safe grantee-org-id)}
      :format (ajax/transit-request-format)
      :response-format (ajax/transit-response-format)
      :on-success [::site-edit-grant-success org-id lipas-id]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::revoke-site-edit
  (fn [{:keys [db]} [_ org-id lipas-id grantee-org-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/revoke-site-edit")
      :headers (auth-headers db)
      :params {:org-id (utils/->uuid-safe org-id) :lipas-id lipas-id :grantee-org-id (utils/->uuid-safe grantee-org-id)}
      :format (ajax/transit-request-format)
      :response-format (ajax/transit-response-format)
      :on-success [::site-edit-grant-success org-id lipas-id]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::site-edit-grant-success
  (fn [{:keys [db]} [_ _org-id lipas-id _resp]]
    {:fx [[:dispatch [::get-site-editors lipas-id]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/edit-access-updated)
                       :success? true}]]]}))

;; --- Claim impact warning: fetch preview, show dialog, confirm ---
(rf/reg-event-db ::get-takeover-preview-success
  (fn [db [_ resp]]
    (-> db
        (assoc-in [:org :takeover-preview] resp)
                       ;; curated picker default: everything checked
        (assoc-in [:org :claim-selection]
                  (into #{} (map :lipas-id) (:sites resp))))))

;; --- Curated subset picker (checkboxes in the claim preview) ---
(rf/reg-event-db ::toggle-claim-site
  (fn [db [_ lipas-id]]
    (update-in db [:org :claim-selection]
               (fn [sel]
                 (let [sel (or sel #{})]
                   (if (contains? sel lipas-id)
                     (disj sel lipas-id)
                     (conj sel lipas-id)))))))

;; header select-all/none — operates on the given ids (the currently
;; name-filtered rows), leaving rows outside the filter untouched
(rf/reg-event-db ::select-claim-sites
  (fn [db [_ lipas-ids selected?]]
    (update-in db [:org :claim-selection]
               (fn [sel]
                 (let [sel (or sel #{})]
                   (if selected?
                     (into sel lipas-ids)
                     (apply disj sel lipas-ids)))))))

(rf/reg-event-fx ::get-takeover-preview
  (fn [{:keys [db]} [_ org-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/preview-org-takeover")
      :headers (auth-headers db)
      :params {:org-id org-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-takeover-preview-success]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::open-claim-dialog
                 ;; dialog = {:mode "request"|"approve" :org-id .. :request-id ..}
                 ;; approve mode previews the request's STORED selection (what
                 ;; approval will apply); request/reclaim preview the live rule
  (fn [{:keys [db]} [_ dialog]]
    {:db (-> db
             (assoc-in [:org :claim-dialog] dialog)
             (update :org dissoc :takeover-preview :claim-selection))
     :dispatch (if-let [request-id (:request-id dialog)]
                 [::get-takeover-request-preview request-id]
                 [::get-takeover-preview (:org-id dialog)])}))

(rf/reg-event-fx ::get-takeover-request-preview
  (fn [{:keys [db]} [_ request-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/preview-org-takeover-request")
      :headers (auth-headers db)
      :params {:request-id request-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-takeover-preview-success]
      :on-failure [::failure]}}))

(rf/reg-event-db ::close-claim-dialog
                 ;; the preview + selection are kept through MUI's exit fade —
                 ;; clearing them here flips the still-mounted dialog content to
                 ;; the "…" loading state mid-fade-out (looks like a reopen).
                 ;; ::open-claim-dialog resets both before the next preview.
  (fn [db _]
    (update db :org dissoc :claim-dialog :reclaiming?)))

;; reclaim/approve can take tens of seconds (≈350ms/site, synchronous); keep the
;; dialog open with a spinner until the server responds, rather than firing and
;; forgetting. nginx /api and Jetty both allow 300s — match that on the client.
(def ^:private reclaim-timeout-ms 300000)

(rf/reg-event-fx ::confirm-claim
                 ;; approve  → decide an existing request (lipas-admin queue)
                 ;; reclaim  → lipas-admin applies directly, no queue round-trip
                 ;; request  → org-admin self-service → goes to the approval queue
  (fn [{:keys [db]} _]
    (let [{:keys [mode org-id request-id]} (get-in db [:org :claim-dialog])
          lipas-admin? (roles/check-privilege (get-in db [:user :login]) {} :users/manage)
          sites        (get-in db [:org :takeover-preview :sites])
          selection    (get-in db [:org :claim-selection])
                         ;; send the curated ids only for a strict subset — a full
                         ;; selection keeps full-rule semantics (the backend
                         ;; snapshots the matches either way)
          subset       (when (and (seq sites)
                                  (< (count selection) (count sites)))
                         (vec (sort selection)))]
                     ;; mark in-flight (drives the dialog spinner); the success
                     ;; handler closes the dialog, a failure clears the flag
      {:db (assoc-in db [:org :reclaiming?] true)
       :dispatch (cond
                   (= mode "approve") [::decide-takeover request-id "approve"]
                   lipas-admin?       [::reclaim-now org-id subset]
                   :else              [::request-takeover org-id subset])})))

;; clears the in-flight flag (leaving the dialog open so the error is visible)
(rf/reg-event-fx ::claim-failure
  (fn [{:keys [db]} [_ resp]]
    {:db (assoc-in db [:org :reclaiming?] false)
     :dispatch [::failure resp]}))

(rf/reg-event-fx ::request-takeover
                 ;; lipas-ids (optional) = curated subset from the picker
  (fn [{:keys [db]} [_ org-id lipas-ids]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/request-org-takeover")
      :headers (auth-headers db)
      :params (cond-> {:org-id (utils/->uuid-safe org-id)}
                (seq lipas-ids) (assoc :lipas-ids lipas-ids))
      :format (ajax/transit-request-format)
      :response-format (ajax/transit-response-format)
      :on-success [::request-takeover-success]
      :on-failure [::claim-failure]}}))

(rf/reg-event-fx ::reclaim-now
                 ;; lipas-ids (optional) = curated subset from the picker
  (fn [{:keys [db]} [_ org-id lipas-ids]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/reclaim-org-sites")
      :headers (auth-headers db)
      :params (cond-> {:org-id (utils/->uuid-safe org-id)}
                (seq lipas-ids) (assoc :lipas-ids lipas-ids))
      :timeout reclaim-timeout-ms
      :format (ajax/transit-request-format)
      :response-format (ajax/transit-response-format)
      :on-success [::reclaim-now-success org-id]
      :on-failure [::claim-failure]}}))

(rf/reg-event-fx ::reclaim-now-success
  (fn [{:keys [db]} [_ org-id resp]]
    {:fx [[:dispatch [::close-claim-dialog]]
          [:dispatch [::get-org-sites org-id "editable"]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/reclaim-success
                                                  (:sites-claimed resp))
                       :success? true}]]]}))

(rf/reg-event-fx ::request-takeover-success
  (fn [{:keys [db]} [_ _resp]]
    {:fx [[:dispatch [::close-claim-dialog]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/claim-request-sent)
                       :success? true}]]]}))

;; --- Release ownership: an org gives up selected owned sites (authority-
;; shedding ⇒ self-service for the org admin, no approval queue). Preview →
;; dialog → confirm, mirroring the claim flow. ---

(rf/reg-event-db ::get-release-preview-success
  (fn [db [_ resp]]
    (assoc-in db [:org :release-preview] resp)))

(rf/reg-event-fx ::get-release-preview
  (fn [{:keys [db]} [_ org-id lipas-ids]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/preview-org-release")
      :headers (auth-headers db)
      :params {:org-id org-id :lipas-ids lipas-ids}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-release-preview-success]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::open-release-dialog
                 ;; lipas-ids = the list selection; the preview narrows it to the
                 ;; sites the org actually owns (the rest get skipped server-side)
  (fn [{:keys [db]} [_ org-id lipas-ids]]
    {:db (-> db
             (assoc-in [:org :release-dialog] {:org-id org-id
                                               :lipas-ids (vec lipas-ids)
                                               :owner nil})
             (update :org dissoc :release-preview))
     :dispatch [::get-release-preview org-id (vec lipas-ids)]}))

(rf/reg-event-db ::set-release-owner
                 ;; nil = keep each site's current :owner value
  (fn [db [_ owner]]
    (assoc-in db [:org :release-dialog :owner] owner)))

(rf/reg-event-db ::close-release-dialog
                 ;; :release-preview is kept through MUI's exit fade (mirrors
                 ;; ::close-claim-dialog); ::open-release-dialog resets it.
  (fn [db _]
    (update db :org dissoc :release-dialog :releasing?)))

(rf/reg-event-fx ::confirm-release
  (fn [{:keys [db]} _]
    (let [{:keys [org-id lipas-ids owner]} (get-in db [:org :release-dialog])]
                     ;; mark in-flight (drives the dialog spinner); success closes
                     ;; the dialog, failure clears the flag (error stays visible)
      {:db (assoc-in db [:org :releasing?] true)
       :http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/release-org-sites")
        :headers (auth-headers db)
        :params (cond-> {:org-id (utils/->uuid-safe org-id)
                         :lipas-ids lipas-ids}
                  owner (assoc :owner owner))
                       ;; release applies revisions site-by-site → can be slow
        :timeout reclaim-timeout-ms
        :format (ajax/transit-request-format)
        :response-format (ajax/transit-response-format)
        :on-success [::release-success org-id]
        :on-failure [::release-failure]}})))

(rf/reg-event-fx ::release-failure
  (fn [{:keys [db]} [_ resp]]
    {:db (assoc-in db [:org :releasing?] false)
     :dispatch [::failure resp]}))

(rf/reg-event-fx ::release-success
  (fn [{:keys [db]} [_ org-id resp]]
    {:fx [[:dispatch [::close-release-dialog]]
          [:dispatch [:lipas.ui.bulk-operations.events/deselect-all-sites]]
                         ;; the Kohteet list + the setup-checklist's count both go stale
          [:dispatch [:lipas.ui.bulk-operations.events/get-editable-sites]]
          [:dispatch [::get-org-sites org-id "editable"]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/release-success
                                                  (:sites-released resp))
                       :success? true}]]]}))

;; --- Waive edit access: an org gives up access it was granted. Self-service
;; for the org admin like release, but nothing else about the site changes, so
;; the dialog only needs the rows the list already has (no preview request). ---

(rf/reg-event-db ::open-waive-dialog
  ;; sites = the list's rows ({:lipas-id :name}) the org has a grant on
  (fn [db [_ org-id sites]]
    (assoc-in db [:org :waive-dialog] {:open?  true
                                       :org-id org-id
                                       :sites  (vec (sort-by :name sites))})))

(rf/reg-event-db ::close-waive-dialog
  ;; :sites stay through MUI's exit fade, like ::close-release-dialog
  (fn [db _]
    (update-in db [:org :waive-dialog] assoc :open? false :in-progress? false)))

(rf/reg-event-fx ::confirm-waive
  (fn [{:keys [db]} _]
    (let [{:keys [org-id sites]} (get-in db [:org :waive-dialog])]
      {:db (assoc-in db [:org :waive-dialog :in-progress?] true)
       :http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/waive-org-edit-access")
        :headers (auth-headers db)
        :params {:org-id (utils/->uuid-safe org-id) :lipas-ids (mapv :lipas-id sites)}
        :timeout reclaim-timeout-ms
        :format (ajax/transit-request-format)
        :response-format (ajax/transit-response-format)
        :on-success [::waive-success]
        :on-failure [::waive-failure]}})))

(rf/reg-event-fx ::waive-failure
  (fn [{:keys [db]} [_ resp]]
    {:db (assoc-in db [:org :waive-dialog :in-progress?] false)
     :dispatch [::failure resp]}))

(rf/reg-event-fx ::waive-success
  (fn [{:keys [db]} [_ resp]]
    {:fx [[:dispatch [::close-waive-dialog]]
          [:dispatch [:lipas.ui.bulk-operations.events/deselect-all-sites]]
          ;; refetches the list and the counts
          [:dispatch [::set-current-tab "our-sites"]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/waive-success
                                                  (:sites-waived resp))
                       :success? true}]]]}))

;; --- Grant edit access (LIPAS admin): search sites that have no owner org,
;; pick, grant. The filter is a one-off search kept in the dialog. It is not the
;; org's ownership rule, because org admins may request ownership by that. ---

(def ^:private default-grant-statuses
  "Same as the Kohteet list's default, so what gets granted shows up there."
  ["active" "out-of-service-temporarily"])

(rf/reg-event-db ::open-grant-dialog
  ;; site-filter (optional) prefills the search, e.g. with the ownership rule
  (fn [db [_ org-id site-filter]]
    (assoc-in db [:org :grant-dialog]
              {:open? true
               :org-id org-id
               :site-filter (assoc (select-keys site-filter [:city-codes :owners :type-codes :activities])
                                   :statuses default-grant-statuses)
               :selection #{}})))

(rf/reg-event-db ::close-grant-dialog
  (fn [db _]
    (update-in db [:org :grant-dialog] assoc :open? false :in-progress? false)))

(rf/reg-event-db ::set-grant-filter
  ;; Results belong to the filter they were searched with: changing it drops
  ;; them, so nothing outside the visible filter can stay selected.
  (fn [db [_ k v]]
    (update-in db [:org :grant-dialog]
               (fn [dialog]
                 (-> dialog
                     (assoc-in [:site-filter k] (vec v))
                     (assoc :selection #{})
                     (dissoc :preview :searching?))))))

(rf/reg-event-fx ::search-grantable-sites
  (fn [{:keys [db]} _]
    (let [{:keys [org-id site-filter]} (get-in db [:org :grant-dialog])]
      {:db (-> db
               (assoc-in [:org :grant-dialog :searching?] true)
               (assoc-in [:org :grant-dialog :selection] #{})
               (update-in [:org :grant-dialog] dissoc :preview))
       :http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/preview-org-edit-grants")
        :headers (auth-headers db)
        :params {:org-id org-id :site-filter site-filter}
        :format (ajax/json-request-format)
        :response-format (ajax/json-response-format {:keywords? true})
        :on-success [::search-grantable-sites-success org-id site-filter]
        :on-failure [::search-grantable-sites-failure]}})))

(rf/reg-event-db ::search-grantable-sites-success
  (fn [db [_ org-id site-filter resp]]
    (let [dialog (get-in db [:org :grant-dialog])]
      ;; ignore a response to a search the user has since changed
      (if (= [org-id site-filter] [(:org-id dialog) (:site-filter dialog)])
        (update-in db [:org :grant-dialog] assoc :preview resp :searching? false)
        db))))

(rf/reg-event-fx ::search-grantable-sites-failure
  (fn [{:keys [db]} [_ resp]]
    {:db (assoc-in db [:org :grant-dialog :searching?] false)
     :dispatch [::failure resp]}))

(rf/reg-event-db ::select-grant-sites
  (fn [db [_ lipas-ids selected?]]
    (update-in db [:org :grant-dialog :selection]
               #(reduce (if selected? conj disj) (or % #{}) lipas-ids))))

(rf/reg-event-fx ::confirm-grant
  (fn [{:keys [db]} _]
    (let [{:keys [org-id selection]} (get-in db [:org :grant-dialog])]
      {:db (assoc-in db [:org :grant-dialog :in-progress?] true)
       :http-xhrio
       {:method :post
        :uri (str (:backend-url db) "/actions/grant-org-edit-access")
        :headers (auth-headers db)
        :params {:org-id (utils/->uuid-safe org-id) :lipas-ids (vec (sort selection))}
        :timeout reclaim-timeout-ms
        :format (ajax/transit-request-format)
        :response-format (ajax/transit-response-format)
        :on-success [::grant-success]
        :on-failure [::grant-failure]}})))

(rf/reg-event-fx ::grant-failure
  (fn [{:keys [db]} [_ resp]]
    {:db (assoc-in db [:org :grant-dialog :in-progress?] false)
     :dispatch [::failure resp]}))

(rf/reg-event-fx ::grant-success
  (fn [{:keys [db]} [_ resp]]
    {:fx [[:dispatch [::close-grant-dialog]]
          ;; show the result: the granted sites are listed on this tab
          [:dispatch [::set-current-tab "our-sites"]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/grant-success
                                                  (:sites-granted resp))
                       :success? true}]]]}))

;; =====================================================================
;; History + take-over approvals (UX-P3 / Phase E)
;; =====================================================================

(rf/reg-event-db ::get-org-history-success
  (fn [db [_ resp]]
    (assoc-in db [:org :history] resp)))

(rf/reg-event-fx ::get-org-history
  (fn [{:keys [db]} [_ org-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/get-org-history")
      :headers (auth-headers db)
      :params {:org-id org-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-org-history-success]
      :on-failure [::failure]}}))

(rf/reg-event-db ::get-takeover-requests-success
  (fn [db [_ resp]]
    (assoc-in db [:org :takeover-requests] resp)))

(rf/reg-event-fx ::get-takeover-requests
  (fn [{:keys [db]} [_ status]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/list-org-takeover-requests")
      :headers (auth-headers db)
      :params (cond-> {} status (assoc :status status))
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::get-takeover-requests-success]
      :on-failure [::failure]}}))

(rf/reg-event-fx ::decide-takeover
                 ;; decision is "approve" | "deny" → /actions/approve-org-takeover etc.
  (fn [{:keys [db]} [_ request-id decision]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/" decision "-org-takeover")
      :headers (auth-headers db)
      :params {:request-id (utils/->uuid-safe request-id)}
                     ;; approve applies ownership site-by-site → can be slow
      :timeout reclaim-timeout-ms
      :format (ajax/transit-request-format)
      :response-format (ajax/transit-response-format)
      :on-success [::decide-takeover-success]
      :on-failure [::claim-failure]}}))

(rf/reg-event-fx ::decide-takeover-success
  (fn [{:keys [db]} [_ _resp]]
    {:fx [[:dispatch [::close-claim-dialog]]
          [:dispatch [::get-takeover-requests "requested"]]
          [:dispatch [:lipas.ui.events/set-active-notification
                      {:message ((:translator db) :lipas.org/request-processed)
                       :success? true}]]]}))

;;; PTV member suggestions ;;;
;; Accounts with PTV rights for the org's municipalities that aren't members
;; (lipas.backend.ptv.core/ptv-member-suggestions). Names only, no emails.

(rf/reg-event-fx ::fetch-ptv-member-suggestions
  (fn [{:keys [db]} [_ org-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/get-ptv-member-suggestions")
      :headers (auth-headers db)
      :params {:org-id org-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::fetch-ptv-member-suggestions-success]
      :on-failure [::fetch-ptv-member-suggestions-success []]}}))

(rf/reg-event-db ::fetch-ptv-member-suggestions-success
  (fn [db [_ resp]]
    (assoc-in db [:org :ptv-member-suggestions] (vec resp))))

(rf/reg-event-fx ::add-suggested-ptv-member
  ;; Plain membership; roles are then chosen in the members table.
  (fn [{:keys [db]} [_ org-id user-id]]
    {:http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/add-suggested-ptv-member")
      :headers (auth-headers db)
      :params {:org-id org-id :user-id user-id}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::add-suggested-ptv-member-done org-id true]
      :on-failure [::add-suggested-ptv-member-done org-id false]}}))

(rf/reg-event-fx ::add-suggested-ptv-member-done
  (fn [{:keys [db]} [_ org-id ok? _resp]]
    (let [tr (:translator db)]
      {:fx [[:dispatch [::get-org-users org-id]]
            [:dispatch [::fetch-ptv-member-suggestions org-id]]
            [:dispatch [:lipas.ui.events/set-active-notification
                        {:message (tr (if ok? :notifications/save-success :notifications/save-failed))
                         :success? ok?}]]]})))

;; =====================================================================
;; Org-management rollout (LIPAS admin): switch an org's access level
;; =====================================================================

(rf/reg-event-db ::open-access-dialog
  (fn [db [_ org access-level]]
    (assoc-in db [:org :access-dialog] {:open? true :org org :access-level access-level})))

;; Closing keeps the content so the dialog doesn't go blank while fading out.
(rf/reg-event-db ::close-access-dialog
  (fn [db _]
    (update-in db [:org :access-dialog] assoc :open? false :saving? false)))

(rf/reg-event-fx ::set-access-level
  (fn [{:keys [db]} [_ org-id access-level]]
    {:db (assoc-in db [:org :access-dialog :saving?] true)
     :http-xhrio
     {:method :post
      :uri (str (:backend-url db) "/actions/set-org-access-level")
      :headers {:Authorization (str "Token " (token db))}
      :params {:org-id org-id :access-level access-level}
      :format (ajax/json-request-format)
      :response-format (ajax/json-response-format {:keywords? true})
      :on-success [::set-access-level-success org-id access-level]
      :on-failure [::set-access-level-failure]}}))

(defn- assoc-access-level
  "The org's access level lives in two places in app-db: the shared org list
  ([:user :orgs], which drives the admin rollout table, org cards, nav gate,
  profile card and owner-org picker) and the open org page's copy. Update both
  so a switch shows everywhere at once."
  [db org-id access-level]
  (let [same? #(= (str org-id) (str (:id %)))]
    (cond-> (update-in db [:user :orgs]
                       (fn [orgs]
                         (some->> orgs
                                  (mapv #(cond-> % (same? %) (assoc :access-level access-level))))))
      (same? (get-in db [:org :editing-org]))
      (assoc-in [:org :editing-org :access-level] access-level))))

(rf/reg-event-fx ::set-access-level-success
  (fn [{:keys [db]} [_ org-id access-level _resp]]
    (let [tr (:translator db)]
      {:db (-> db
               (assoc-access-level org-id access-level)
               (update-in [:org :access-dialog] assoc :open? false :saving? false))
       :dispatch [:lipas.ui.events/set-active-notification
                  {:message (tr :notifications/save-success)
                   :success? true}]})))

(rf/reg-event-fx ::set-access-level-failure
  (fn [{:keys [db]} [_ resp]]
    {:db (update-in db [:org :access-dialog] assoc :open? false :saving? false)
     :dispatch [::failure resp]}))
