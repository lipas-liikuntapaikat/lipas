(ns lipas.ui.org.subs
  (:require [clojure.string :as str]
            [lipas.roles :as roles]
            [lipas.schema.org :as org-schema]
            [malli.core :as m]
            [re-frame.core :as rf]))

(rf/reg-sub ::user-orgs
  (fn [db _]
    (:orgs (:user db))))

(rf/reg-sub ::user-orgs-by-id
  :<- [::user-orgs]
  (fn [orgs _]
    (into {} (map (juxt :id identity) orgs))))

;; The user's orgs that have the org-management UI switched on (see
;; lipas.schema.org/access-levels). A LIPAS admin's ::user-orgs is every org,
;; and the admin sees them all regardless of the setting. PTV-only orgs stay
;; out of every org-management surface: nav, profile card, orgs list, owner-org
;; picker. nil until the orgs have been fetched.
(rf/reg-sub ::org-management-orgs
  :<- [::user-orgs]
  :<- [::is-lipas-admin]
  (fn [[orgs admin?] _]
    (when orgs
      (if admin?
        orgs
        (filterv #(= "org-management" (:access-level %)) orgs)))))

;; The user's org-management orgs among `org-ids` (a site's owner + edit
;; grantees, as strings — roles/site-roles-context :org-id). Non-empty means
;; the user may see the site's org-management surfaces (editing rights, notes).
(rf/reg-sub ::site-org-management-orgs
  :<- [::org-management-orgs]
  (fn [orgs [_ org-ids]]
    (let [org-ids (set (map str org-ids))]
      (filterv #(contains? org-ids (str (:id %))) orgs))))

;; Orgs the user may set as a site's owner: those where they hold
;; :site/create-edit (org-editor of the org, or lipas-admin). Drives the
;; owner-org autocomplete in the sports-site form. Mirrors the backend gate
;; `owner-org-assignment-authorized?`.
(rf/reg-sub ::ownable-orgs
  :<- [::org-management-orgs]
  :<- [:lipas.ui.user.subs/user-data]
  (fn [[orgs user] _]
    (filterv (fn [{:keys [id]}]
               ;; :org-id role-context must be a set (set-intersection matcher)
               (roles/check-privilege user {:org-id #{(str id)}} :site/create-edit))
             orgs)))

(rf/reg-sub ::user-org-by-id
  :<- [::user-orgs-by-id]
  (fn [orgs [_ id]]
    (get orgs id)))

(rf/reg-sub ::editing-org
  (fn [db _]
    (get-in db [:org :editing-org])))

(defn- empty-string->nil [x]
  (if (and (string? x) (str/blank? x))
    nil
    x))

(defn- prepare-org-for-validation [org]
  (when org
    (-> org
        ;; Convert string ID to UUID for validation
        (update :id #(if (string? %) (uuid %) %))
        ;; Remove old phone field if it exists
        (update :data #(dissoc % :phone))
        ;; Convert empty strings to nil in contact fields
        (update-in [:data :primary-contact :phone] empty-string->nil)
        (update-in [:data :primary-contact :email] empty-string->nil)
        (update-in [:data :primary-contact :website] empty-string->nil)
        (update-in [:data :primary-contact :reservations-link] empty-string->nil))))

(rf/reg-sub ::org-validation-errors
  :<- [::editing-org]
  (fn [org _]
    (when-let [prepared-org (prepare-org-for-validation org)]
      (m/explain org-schema/org-form-validation prepared-org))))

(rf/reg-sub ::org-valid?
  :<- [::org-validation-errors]
  (fn [errors _]
    (nil? errors)))

(rf/reg-sub ::current-tab
  (fn [db _]
    ;; Default to the most-used "Kohteet" (our-sites) tab, which is shown first.
    (get-in db [:org :current-tab] "our-sites")))

(rf/reg-sub ::org-users
  (fn [db _]
    (:users (:org db))))

(rf/reg-sub ::is-lipas-admin
  :<- [:lipas.ui.user.subs/user-data]
  (fn [user _]
    (roles/check-privilege user {} :users/manage)))

;; Gate for the org-management UI as a whole (nav links, profile card,
;; routes) — distinct from the in-app capability gating in ::can? below. LIPAS
;; admins always pass; everyone else needs membership in at least one org whose
;; LIPAS admin has switched org management on (`:access-level`). nil while the
;; user's orgs are still loading, so route guards can wait instead of bouncing.
;;
;; Visibility only, never the security boundary: the org endpoints enforce the
;; same rule server-side (lipas.backend.handler/org-gate).
(rf/reg-sub ::can-access-org-management?
  :<- [::is-lipas-admin]
  :<- [::org-management-orgs]
  (fn [[admin? orgs] _]
    (cond
      admin?      true
      (nil? orgs) nil
      :else       (boolean (seq orgs)))))

(rf/reg-sub ::is-org-admin?
  (fn [[_ org-id] _]
    ;; :org-id role-context must be a set (set-intersection matcher, like :activity)
    (rf/subscribe [:lipas.ui.user.subs/check-privilege {:org-id #{org-id}} :org/manage]))
  (fn [v _]
    v))

(rf/reg-sub ::is-org-member?
  (fn [[_ org-id] _]
    (rf/subscribe [:lipas.ui.user.subs/check-privilege {:org-id #{org-id}} :org/member]))
  (fn [v _]
    v))

;; Bulk-edit ACTIONS (selection checkboxes + "Massapäivitys") require
;; :site/create-edit on the org (org-editor template or lipas-admin). Plain
;; members (e.g. an org-admin without an editor template) still SEE the
;; read-only sites list — they just can't launch the mass-update. Mirrors the
;; backend gate on /actions/mass-update-org-sites.
(rf/reg-sub ::can-bulk-edit?
  (fn [[_ org-id] _]
    (rf/subscribe [:lipas.ui.user.subs/check-privilege {:org-id #{org-id}} :site/create-edit]))
  (fn [v _]
    v))

;; --- Capability gating (UX plan §2). Every new control gates through this. ---
(rf/reg-sub ::can?
  (fn [[_ _capability org-id] _]
    [(rf/subscribe [::is-lipas-admin])
     (rf/subscribe [::is-org-admin? org-id])
     (rf/subscribe [::is-org-member? org-id])])
  (fn [[lipas-admin? org-admin? org-member?] [_ capability _org-id]]
    (case capability
      ;; lipas-admin only — the ceiling
      (:org/edit-type+ownership :org/edit-catalog :org/create
                                :org/grant-edit-access)
      (boolean lipas-admin?)

      ;; lipas-admin or org-admin
      (:org/edit-contact :org/edit-ptv :org/manage-members :org/grant-site-edit
                         :org/view-history :org/edit-instructions :org/release-sites
                         :org/waive-edit-access)
      (boolean (or lipas-admin? org-admin?))

      ;; any member
      :org/view
      (boolean (or lipas-admin? org-admin? org-member?))

      false)))

;; --- Role-template catalog (the org's ceiling) ---
(rf/reg-sub ::org-templates
  :<- [::editing-org]
  (fn [org _]
    (:role-templates org)))

(rf/reg-sub ::member-template-options
  :<- [::org-templates]
  (fn [catalog _]
    ;; catalog keys → {:value "<key>" :label "<label or key>"} for multi-select
    (->> catalog
         (map (fn [[k v]]
                {:value (name k)
                 :label (or (:label v) (name k))}))
         (sort-by :label)
         vec)))

(rf/reg-sub ::invite-member-form
  (fn [db _]
    (get-in db [:org :invite-member-form] {})))

(rf/reg-sub ::catalog-editor
  (fn [db _]
    (get-in db [:org :catalog-editor])))

;; --- Our sites (Phase D) ---
;; The Our-sites tab is driven by bulk-ops' editable-sites; only this count
;; (owned + granted, for the setup-checklist) lives here. ::get-org-sites
;; fetches count-only — the response is {:total n :sites []}
(rf/reg-sub ::editable-sites-count
  (fn [db _]
    (get-in db [:org :sites :editable :total] 0)))

;; in-flight flag for the (slow, synchronous) reclaim/approve op → drives the
;; dialog spinner + button disabling
(rf/reg-sub ::reclaiming?
  (fn [db _]
    (boolean (get-in db [:org :reclaiming?]))))

(rf/reg-sub ::site-editors
  (fn [db [_ lipas-id]]
    (get-in db [:org :site-editors lipas-id])))

(rf/reg-sub ::site-edit-history
  (fn [db [_ lipas-id]]
    (get-in db [:org :site-edit-history lipas-id])))

;; --- History (Phase E) ---
(rf/reg-sub ::org-history
  (fn [db _]
    (get-in db [:org :history])))

;; --- Take-over approval queue (Phase E, lipas-admin) ---
(rf/reg-sub ::takeover-requests
  (fn [db _]
    (get-in db [:org :takeover-requests])))

;; --- Claim impact warning dialog ---
(rf/reg-sub ::claim-dialog
  (fn [db _]
    (get-in db [:org :claim-dialog])))

(rf/reg-sub ::takeover-preview
  (fn [db _]
    (get-in db [:org :takeover-preview])))

;; the curated picker: set of lipas-ids checked in the claim dialog
;; (initialized to all matching sites when the preview loads)
(rf/reg-sub ::claim-selection
  (fn [db _]
    (get-in db [:org :claim-selection] #{})))

;; --- Release ownership dialog (the inverse of a claim) ---
(rf/reg-sub ::release-dialog
  (fn [db _]
    (get-in db [:org :release-dialog])))

(rf/reg-sub ::release-preview
  (fn [db _]
    (get-in db [:org :release-preview])))

(rf/reg-sub ::releasing?
  (fn [db _]
    (boolean (get-in db [:org :releasing?]))))

;; --- Edit grants: waive (org admin) and grant (LIPAS admin) dialogs ---
(rf/reg-sub ::waive-dialog
  (fn [db _]
    (get-in db [:org :waive-dialog])))

(rf/reg-sub ::grant-dialog
  (fn [db _]
    (get-in db [:org :grant-dialog])))

(rf/reg-sub ::ptv-member-suggestions
  (fn [db _]
    (get-in db [:org :ptv-member-suggestions])))

;; --- Org-management rollout (LIPAS admin) ---
(rf/reg-sub ::access-dialog
  (fn [db _]
    (get-in db [:org :access-dialog])))

(rf/reg-sub ::ptv-language-usage
  ;; LIPAS language code -> published service locations in it
  (fn [db [_ ptv-org-id]]
    (get-in db [:org :ptv-language-usage ptv-org-id])))
