(ns lipas.backend.handler
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [lipas.backend.analysis.heatmap :as heatmap]
            [lipas.backend.api.v1.routes :as v1]
            [lipas.backend.api.v2 :as v2]
            [lipas.backend.assistant :as assistant]
            [lipas.backend.auth :as auth]
            [lipas.backend.bulk-operations.core :as bulk-ops]
            [lipas.backend.control-chars :as control-chars]
            [lipas.backend.core :as core]
            [lipas.backend.help :as help]
            [lipas.backend.jwt :as jwt]
            [lipas.backend.middleware :as mw]
            [lipas.backend.org :as org]
            [lipas.backend.org-grants :as org-grants]
            [lipas.backend.org-takeover :as org-takeover]
            [lipas.backend.ptv.handler :as ptv-handler]
            [lipas.backend.ptv.workbench :as workbench-handler]
            [lipas.backend.rate-limit :as rate-limit]
            [lipas.backend.search :as search*]
            [lipas.backend.search-guard :as search-guard]
            [lipas.backend.site-notes :as site-notes]
            [lipas.jobs.handler :as jobs-handler]
            [lipas.roles :as roles]
            [lipas.schema.diversity :as diversity-schema]
            [lipas.schema.feedback :as feedback-schema]
            [lipas.schema.handler :as handler-schema]
            [lipas.schema.help :as help-schema]
            [lipas.schema.lois :as loi-schema]
            [lipas.schema.org :as org-schema]
            [lipas.schema.reminders :as reminders-schema]
            [lipas.schema.sports-sites :as sports-site-schema]
            [lipas.schema.sports-sites.types :as types-schema]
            [lipas.schema.users :as users-schema]
            [lipas.utils :as utils]
            [malli.core :as malli]
            [malli.error :as me]
            [muuntaja.core :as m]
            [reitit.coercion.malli]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [reitit.ring.middleware.exception :as exception]
            [reitit.ring.middleware.multipart :as multipart]
            [reitit.ring.middleware.muuntaja :as muuntaja]
            [reitit.swagger :as swagger]
            [reitit.swagger-ui :as swagger-ui]
            [ring.middleware.params :as params]
            [ring.util.http-response :as resp]
            [ring.util.io :as ring-io]
            [taoensso.timbre :as log]))

(defn exception-handler
  ([status type]
   (exception-handler status type false))
  ([status type print-stack?]
   (fn [^Exception e _request]
     (when print-stack?
       (log/error e))
     (-> {:status status
          :body {:message (.getMessage e)
                 :type type}}
         mw/add-cors-headers))))

(def exception-handlers
  {:username-conflict (exception-handler 409 :username-conflict)
   :email-conflict (exception-handler 409 :email-conflict)
   ;; Registration link expired, tampered with, or not a registration token.
   :invalid-registration-token (exception-handler 400 :invalid-registration-token)
   ;; Email-change link expired, tampered with, already used or superseded.
   :invalid-email-change-token (exception-handler 400 :invalid-email-change-token)
   ;; Password-reset link expired, tampered with, already used or superseded.
   :invalid-password-reset-token (exception-handler 400 :invalid-password-reset-token)
   :same-email (exception-handler 400 :same-email)
   ;; Re-authentication failed (current password). 403, not 401: the session
   ;; itself is fine, and 401 would read as "logged out" to the client.
   :invalid-password (exception-handler 403 :invalid-password)
   :no-permission (exception-handler 403 :no-permission)
   :impersonation-not-allowed (exception-handler 403 :impersonation-not-allowed)
   :user-not-found (exception-handler 404 :user-not-found)
   :email-not-found (exception-handler 404 :email-not-found)
   :reminder-not-found (exception-handler 404 :reminder-not-found)
   :invalid-payload (exception-handler 400 :invalid-payload)
   ;; Untrusted ES query body rejected by lipas.backend.search-guard —
   ;; client error, never a 500.
   :invalid-search-query (exception-handler 400 :invalid-search-query)
   ;; NUL or ESC in user input, rejected by lipas.backend.control-chars —
   ;; :paths tells the client where they are.
   :control-characters (fn [^Exception e _request]
                         (-> {:status 400
                              :body {:message (.getMessage e)
                                     :type :control-characters
                                     :paths (:paths (ex-data e))}}
                             mw/add-cors-headers))
   ;; Uploaded file whose magic bytes are not PNG/JPEG/WebP, rejected by
   ;; lipas.backend.core/upload-utp-image! — client error, never a 500.
   :invalid-image (exception-handler 400 :invalid-image)
   :roles-outside-catalog (exception-handler 400 :roles-outside-catalog)
   ;; site save rejected by core/check-ptv-save! — :blockers tells the client
   ;; what to fix (same keys as lipas.data.ptv/sync-blockers)
   :ptv-sync-blocked (fn [^Exception e _request]
                       (-> {:status 400
                            :body {:message (.getMessage e)
                                   :type :ptv-sync-blocked
                                   :blockers (:blockers (ex-data e))}}
                           mw/add-cors-headers))
   :ptv-org-mismatch (exception-handler 400 :ptv-org-mismatch)
   ;; inviting an email that is already a member must not silently replace
   ;; their roles — conflict, like :username-conflict
   :already-member (exception-handler 409 :already-member)
   :invalid-catalog (exception-handler 400 :invalid-catalog)
   :invalid-takeover-state (exception-handler 409 :invalid-takeover-state)
   ;; curated take-over selection contains ids outside the org's rule matches
   :invalid-selection (exception-handler 400 :invalid-selection)
   ;; site :owner enum is locked by the owning org's type — conflict, like
   ;; :invalid-takeover-state
   :owner-locked (exception-handler 409 :owner-locked)
   :site-not-found (exception-handler 404 :site-not-found)
   ;; e.g. archiving an already archived site note — conflict with its state
   :invalid-note-status (exception-handler 409 :invalid-note-status)
   :sports-site-not-found (exception-handler 404 :sports-site-not-found)
   ;; saved from an older version than the current one — core/check-based-on!
   :sports-site-changed (exception-handler 409 :sports-site-changed)
   ;; permanent closure saved without its year — core/check-decommission-year
   :decommission-year-required (exception-handler 400 :decommission-year-required)

   :qbits.spandex/response-exception (exception-handler 500 :internal-server-error :print-stack)

   ;; Return 500 and print stack trace for exceptions that are not
   ;; specifically handled
   ::exception/default (exception-handler 500 :internal-server-error :print-stack)

   :reitit.coercion/response-coercion
   (let [handler (:reitit.coercion/response-coercion exception/default-handlers)]
     (fn [e x]
       (log/errorf e "Response coercion error")
       (handler e x)))

   :reitit.coercion/request-coercion
   (let [default-handler (:reitit.coercion/request-coercion exception/default-handlers)]
     (fn [e request]
       (log/errorf e "Request coercion error")
       (if (str/starts-with? (:uri request) "/v1")
         ;; Legacy API format: {"errors":{"fieldName":["error message"]}}
         ;; Use malli.error/humanize to get human-readable messages
         (let [{:keys [schema value errors]} (ex-data e)
               humanized (me/humanize {:schema schema :value value :errors errors})
               ;; humanized is a map like {:pageSize ["should be a positive int"]}
               ;; Convert to match production format where values are vectors of strings
               formatted (reduce-kv
                           (fn [acc k v]
                             (assoc acc k (if (sequential? v) v [v])))
                           {}
                           humanized)]
           {:status 400
            :body {:errors formatted}})
         ;; Default format for other APIs
         (default-handler e request))))})

(def exceptions-mw
  (exception/create-exception-middleware
    (merge
      exception/default-handlers
      exception-handlers)))

;; --- CQRS org-action helpers ---------------------------------------------
;; Every org-management endpoint is a POST /actions/<business-event> — commands
;; and queries alike (see the other /actions/* routes). The identifier/predicate
;; always travels in the request body, so the org-scoped privilege checks
;; (`org-gate`) read it from there. POST-for-reads keeps one consistent shape
;; and lets a query grow a richer payload (filters, paging, id lists) without
;; URL-encoding quirks.

(defn- org-management-enabled?
  "True if the org named by `org-id` has the org-management UI switched on
  (`:access-level`). Read from the DB on every request, not from the token, so
  a LIPAS admin's switch takes effect immediately."
  [db org-id]
  (boolean (some->> org-id (org/get-org db) org/org-management-enabled?)))

(defn- org-gate
  "Privilege fn for the org-management endpoints: LIPAS admin, or `privilege`
  on the org named by `:org-id` in the body (`id-key` overrides the key) AND
  that org has org management enabled. A PTV-only org's members still hold
  their membership-derived roles; they just don't get these endpoints."
  ([db privilege] (org-gate db privilege :org-id))
  ([db privilege id-key]
   (fn [req]
     (let [user   (:identity req)
           org-id (-> req :parameters :body id-key)]
       (or (roles/check-role user :admin)
           (and (roles/check-privilege user {:org-id #{(str org-id)}} privilege)
                (org-management-enabled? db org-id)))))))

(defn- site-org-member-or-admin?
  "Boolean privilege fn for POST /actions/get-site-editors: LIPAS admin, or
  `:org/member` on an org tied to the site named in the body — its owner org or
  one it has granted edit to — that has org management enabled.

  That set is exactly `search-meta.editor-org-ids`, which is what the Kohteet
  tab queries to build its list, so every row a member can see there can also
  open its drawer, and nothing else can. Before this the route was
  `:require-privilege nil`: ANY authenticated user could ask who edits ANY
  lipas-id."
  [db req]
  (let [user (:identity req)]
    (or (roles/check-role user :admin)
        (let [site    (core/get-sports-site db (-> req :parameters :body :lipas-id))
              org-ids (->> (:org-id (roles/site-roles-context site))
                           (filter #(org-management-enabled? db %))
                           set)]
          (boolean (and (seq org-ids)
                        (roles/check-privilege user {:org-id org-ids} :org/member)))))))

;; --- Site notes: org-private notes on the org's own sites ------------------

(defn- note-org-ids
  "Org ids whose site notes `user` may read: every org for a LIPAS admin,
  otherwise the user's orgs that have org management enabled."
  [db user]
  (->> (if (roles/check-role user :admin)
         (org/all-orgs db)
         (->> (org/user-orgs db (parse-uuid (str (:id user))))
              (filter org/org-management-enabled?)))
       (mapv :id)))

(defn- note-org-member-or-admin?
  "Privilege fn for changing a note's status: LIPAS admin, or a member of the
  note's org while that org has org management enabled."
  [db req]
  (let [user (:identity req)
        note (site-notes/get-note db (-> req :parameters :body :note-id))]
    (boolean
      (and note
           (or (roles/check-role user :admin)
               (and (roles/check-privilege user {:org-id #{(str (:org-id note))}} :org/member)
                    (org-management-enabled? db (:org-id note))))))))

(defn- utp-image-upload-access?
  "Boolean privilege fn for POST /actions/upload-utp-image.

  The one upload endpoint serves two editors, so no single privilege covers it:
  the UTP activity content editor (`:activity/edit`) and the LOI content editor
  (`:loi/create-edit`). Either one legitimately uploads images, so either one
  grants access.

  In practice both privileges live on the same two roles today
  (`:activities-manager` and `:admin`, see lipas.roles), so the OR is about
  intent rather than reach: whichever editor a role is granted for, its image
  upload keeps working. A plain editor (`basic`: :site/create-edit,
  :activity/view, :analysis-tool/use) has neither and is rejected.

  ::roles/any for type-code/city-code/activity mirrors the /actions/save-loi
  gate: the upload happens before the image is attached to anything, so there is
  no concrete site to scope against."
  [req]
  (let [user (:identity req)
        ctx {:type-code ::roles/any :city-code ::roles/any :activity ::roles/any}]
    (or (roles/check-privilege user ctx :activity/edit)
        (roles/check-privilege user ctx :loi/create-edit))))

(defn create-app
  [{:keys [db emailer search mailchimp ptv] :as ctx}]
  (ring/ring-handler
    (ring/router

      [["/favicon.ico"
        {:get
         {:no-doc true
          :handler
          (fn [_]
            {:status 200
             :headers {"Content-Type" "image/x-icon"}
             :body (io/input-stream (io/resource "public/favicon.ico"))})}}]

       ["/index.html"
        {:get
         {:no-doc true
          :handler
          (fn [_]
            {:status 200
             :headers {"Content-Type" "text/html"}
             :body (io/input-stream (io/resource "public/index.html"))})}}]

       ["/api"
        {:cors true
         :no-doc true}

        ["/swagger.json"
         {:get
          {:no-doc true
           :swagger {:info {:title "Internal API"}
                     :securityDefinitions
                     {:token-auth
                      {:type "apiKey"
                       :in "header"
                       :name "Authorization"}}}
           :handler (swagger/create-swagger-handler)}}]

        ["/health"
         {:get
          {:no-doc true
           :handler
           (fn [_]
             {:status 200
              :body {:status "OK"}})}}]

        ["/sports-sites"
         {:post
          {:no-doc false
           :middleware [mw/token-auth mw/auth]
           ;; All authorization for save lives in core (it needs the STORED site
           ;; to authorize content edits and to gate the security-sensitive
           ;; :owner-org-id / :edit-grants fields — see core/upsert-sports-site!
           ;; and the ownership/edit-grant business rules). The route only
           ;; authenticates; doing the org-ownership check here (without the
           ;; current revision) was both insufficient and a false-reject for
           ;; legacy city/type editors of org-owned sites.
           :require-privilege nil
           :responses {201 {:body sports-site-schema/new-or-existing-sports-site}
                       400 {:body [:map {:closed false}]}}
           :parameters
           {:query [:map [:draft {:optional true} :boolean]]
            :body #'sports-site-schema/new-or-existing-sports-site}
           :handler
           (fn [{:keys [body-params identity] :as req}]
             (let [spec sports-site-schema/new-or-existing-sports-site
                   draft? (-> req :parameters :query :draft utils/->bool)
                   valid? (malli/validate spec body-params)]
               (if valid?
                 {:status 201
                  :body (core/save-sports-site! db search ptv identity body-params draft?)}
                 {:status 400
                  :body (malli/explain spec body-params)})))}}]

        ["/sports-sites/:lipas-id"
         {:get
          {:no-doc false
           :parameters {:path {:lipas-id int?}
                        :query [:map [:lang {:optional true} [:enum "fi" "en" "se" "all"]]]}
         ;; Use compatibility schema to coerce type-codes and
         ;; city-codes as Long's. The default malli json transformer
         ;; turns them into strings (V2 API model).
           :responses {200 {:body sports-site-schema/sports-site-compat}
                       404 {:body [:map {:closed false}]}}
           :handler
           (fn [req]
             (let [lipas-id (-> req :parameters :path :lipas-id)
                   locale (or (-> req :parameters :query :lang keyword)
                              :none)]
               (if-let [res (core/get-sports-site2 search lipas-id locale)]
                 {:status 200 :body res}
                 {:status 404 :body {:message "Not found"}})))}}]

        ["/sports-sites/history/:lipas-id"
         {:get
          {:no-doc false
           :parameters {:path {:lipas-id int?}}
           :responses {200 {:body [:sequential sports-site-schema/sports-site-compat]}}
           :handler
           (fn [{{{:keys [lipas-id]} :path} :parameters}]
             {:status 200
              :body (core/get-sports-site-history db lipas-id)})}}]

        ;; Full, raw revision log (every row, including drafts) for a single
        ;; lipas-id. Unlike the endpoint above, this is admin-only: it exposes
        ;; author ids and draft/incorrect-data revisions across the site's
        ;; entire history, not just one deduped row per year.
        ["/sports-sites/history/:lipas-id/full"
         {:get
          {:no-doc false
           :require-privilege :users/manage
           :parameters {:path {:lipas-id int?}}
           :responses {200 {:body [:sequential sports-site-schema/sports-site-compat]}}
           :handler
           (fn [{{{:keys [lipas-id]} :path} :parameters}]
             {:status 200
              :body (core/get-full-sports-site-history db lipas-id)})}}]

        ["/sports-sites/type/:type-code"
         {:get
          {:no-doc false
           :responses {200 {:body [:sequential [:map {:closed false}]]}}
           :parameters
           {:path {:type-code #'types-schema/type-code-with-legacy}
            :query handler-schema/sports-sites-query-params}
           :handler
           (fn [{:keys [parameters]}]
             (let [type-code (-> parameters :path :type-code)
                   #_#_revs (or (-> parameters :query :revs)
                                "latest")
                   locale (or (-> parameters :query :lang keyword)
                              :none)]
               {:status 200
                :body (core/get-sports-sites-by-type-code db
                                                          type-code
                                                          {#_#_:revs revs
                                                           :locale locale})}))}}]

        ["/lois"
         {:get
          {:no-doc false
           :responses {200 {:body [:sequential loi-schema/loi]}}
           :parameters {}
           :handler
           (fn []
             (let [query {:size 10000 :query {:match_all {}}}]
               {:status 200
                :body (core/search-lois search query)}))}}]

        ["/lois/:loi-id"
         {:get
          {:no-doc false
           :responses {200 {:body loi-schema/loi}}
           :parameters {:path {:loi-id #'loi-schema/loi-id}}
           :handler
           (fn [{:keys [parameters]}]
             {:status 200
              :body (core/get-loi search (get-in parameters [:path :loi-id]))})}}]

        ["/lois/type/:loi-type"
         {:get
          {:no-doc false
           :responses {200 {:body [:sequential loi-schema/loi]}}
           :parameters
           {:path {:loi-type #'loi-schema/loi-type}
            :query handler-schema/sports-sites-query-params}
           :handler
           (fn [{:keys [parameters]}]
             (let [loi-type (-> parameters :path :loi-type)
                   query {:size 10000 :query {:term {:loi-type.keyword loi-type}}}]
               {:status 200
                :body (core/search-lois search query)}))}}]

        ["/lois/category/:loi-category"
         {:get
          {:no-doc false
           :responses {200 {:body [:sequential loi-schema/loi]}}
           :parameters
           {:path {:loi-category #'loi-schema/loi-category}
            :query handler-schema/sports-sites-query-params}
           :handler
           (fn [{:keys [parameters]}]
             (let [loi-category (-> parameters :path :loi-category)
                   query {:size 10000 :query {:term {:loi-category.keyword loi-category}}}]
               {:status 200
                :body (core/search-lois search query)}))}}]

        ["/lois/status/:status"
         {:get
          {:no-doc false
           :responses {200 {:body [:sequential loi-schema/loi]}}
           :parameters
           {:path {:status #'loi-schema/loi-status}
            :query handler-schema/sports-sites-query-params}
           :handler
           (fn [{:keys [parameters]}]
             (let [loi-status (-> parameters :path :status)
                   query {:size 10000 :query {:term {:status.keyword loi-status}}}]
               {:status 200
                :body (core/search-lois search query)}))}}]

        ["/users"
         {:get
          {:no-doc true
           :require-privilege :users/manage
           :handler
           (fn [_]
             {:status 200
              ;; + read-only :orgs / :org-roles (org membership grants
              ;; roles that aren't stored on the account)
              :body (org/with-org-info db (core/get-users db))})}}]

      ;; =====================================================================
      ;; Org management — CQRS actions (POST /actions/<command>,
      ;; GET /actions/<query>). The org identity travels in the body
      ;; (commands) / query string (queries), never the path.
      ;; =====================================================================

      ;; --- Queries ---------------------------------------------------------

        ["/actions/get-current-user-orgs"
         {:post
          {:no-doc true
           ;; Doesn't require privileges, no :org/member just means no orgs.
           :require-privilege nil
           ;; Need to mount the auth manually when no :require-privilege enabled
           :middleware [mw/token-auth mw/auth]
           :handler (fn [req]
                      (let [user (:identity req)
                            orgs (cond
                                 ;; Admins see all organizations
                                   (roles/check-role user :admin)
                                   (org/all-orgs db)

                                 ;; PTV auditors see all organizations (they need to audit any org)
                                   (roles/check-privilege user {} :ptv/audit)
                                   (org/all-orgs db)

                                 ;; Regular users see only their assigned organizations
                                   :else
                                   (org/user-orgs db (parse-uuid (:id user))))
                          ;; One ES terms agg for all orgs (owned-site counts) — the
                          ;; orgs-list site-count chip. Cheap & exact (see core
                          ;; docstring). Skipped entirely for the common zero-org
                          ;; user (this route runs on every session init) (F19).
                            counts (when (seq orgs)
                                     (core/org-owned-site-counts search))]
                        {:status 200
                         :body (mapv (fn [o]
                                       (assoc o :site-count (get counts (str (:id o)) 0)))
                                     orgs)}))}}]

      ;; All orgs (lipas-admin only)
        ["/actions/get-all-orgs"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :handler (fn [_]
                      {:status 200
                       :body (org/all-orgs db)})}}]

      ;; Org members — both org-admins and org-members (and lipas-admins) may view
        ["/actions/get-org-members"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/member)
           :parameters {:body [:map [:org-id org-schema/org-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (org/get-org-users db (-> req :parameters :body :org-id))})}}]

      ;; --- Org dashboard: owned / editable sites (Q1) — members may view ---
        ["/actions/get-org-sites"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/member)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:filter {:optional true} [:enum "owned" "editable"]]
                               ;; count-only: same response shape, :size 0 query —
                               ;; the FE owned-count flow needs no documents (F18)
                               [:count-only {:optional true} :boolean]]}
           :handler (fn [req]
                      {:status 200
                       :body (core/org-sites search
                                             (-> req :parameters :body :org-id)
                                             (or (-> req :parameters :body :filter) "owned")
                                             {:count-only? (-> req :parameters :body :count-only)})})}}]

      ;; --- Org history (the append-only org revisions) — members may view ---
        ["/actions/get-org-history"
         {:post
          {:no-doc true
         ;; History/audit is admin-only (lipas-admin or org-admin), not members —
         ;; so every caller who gets this far is already at the `:full` tier of
         ;; the PM PII rule (2026-09-07: "org admin and LIPAS admin see the full
         ;; emails"). Hence `true` unconditionally.
         ;;
         ;; NOTE this REPLACES the earlier F38 behaviour, where org admins saw a
         ;; coarse :author-role and only :users/manage saw :author-name. That was
         ;; the conservative placeholder taken "pending data-protection guidance"
         ;; (docs/organizations.md); this is that guidance. Reverting is a
         ;; one-word change back to the check-privilege call.
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map [:org-id org-schema/org-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (org/get-history db (-> req :parameters :body :org-id) true)})}}]

      ;; --- Bulk contact update candidates (org-only). Read-only candidate
      ;; listing is member-visible (same gate as /actions/get-org-sites) so the
      ;; org Kohteet tab works for org-admins without an editor template. The
      ;; mass-update WRITE endpoint keeps its strict :site/create-edit gate and
      ;; additionally re-authorizes per-user/per-site against DB state in
      ;; bulk-operations.core (F2 fix). ---
        ["/actions/get-org-sites-for-bulk"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/member)
           :parameters {:body [:map [:org-id org-schema/org-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (bulk-ops/get-org-editable-sites search (-> req :parameters :body :org-id))})}}]

      ;; --- Take-over claim impact preview (count + owner relabel + sample) ---
        ["/actions/preview-org-takeover"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map [:org-id org-schema/org-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (org-takeover/preview db (-> req :parameters :body :org-id))})}}]

      ;; --- "Who can edit site Z" (Q2) — scoped to the site's own orgs: LIPAS
      ;; admins, plus members of the org that owns the site or has been granted
      ;; edit on it. Person entries within that are still rendered at the
      ;; caller's core/site-pii-tier (full email for admins, masked for plain
      ;; members). ---
        ["/actions/get-site-editors"
         {:post
          {:no-doc true
           :require-privilege (fn [req] (site-org-member-or-admin? db req))
           :parameters {:body [:map [:lipas-id #'sports-site-schema/lipas-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (core/site-editors db
                                                (-> req :parameters :body :lipas-id)
                                                (:identity req))})}}]

      ;; --- Site edit history — any authenticated user, surfaced in the org
      ;; Kohteet drawer for the members maintaining the data. Same three tiers
      ;; as get-site-editors: full author email for LIPAS/org admins, masked for
      ;; org members and the site's own editors, and timestamp + a coarse role
      ;; label for anyone else (GDPR, F38). ---
        ["/actions/get-site-edit-history"
         {:post
          {:no-doc true
           :require-privilege nil
           :middleware [mw/token-auth mw/auth]
           :parameters {:body [:map [:lipas-id #'sports-site-schema/lipas-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (core/site-edit-history
                               db (-> req :parameters :body :lipas-id)
                               (:identity req))})}}]

      ;; --- Site notes on one site: the caller's org-management orgs' notes
      ;; (all orgs' for a LIPAS admin). Deleted notes are left out. ---
        ["/actions/get-site-notes"
         {:post
          {:no-doc true
           :require-privilege nil
           :middleware [mw/token-auth mw/auth]
           :parameters {:body [:map [:lipas-id #'sports-site-schema/lipas-id]]}
           :handler (fn [req]
                      {:status 200
                       :body (site-notes/site-notes db
                                                    (-> req :parameters :body :lipas-id)
                                                    (note-org-ids db (:identity req)))})}}]

      ;; --- The org's notes across its sites (the org page's notes tab) ---
        ["/actions/get-org-site-notes"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/member)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:statuses {:optional true}
                                [:vector (into [:enum] site-notes/listed-statuses)]]]}
           :handler (fn [req]
                      (let [{:keys [org-id statuses]} (-> req :parameters :body)]
                        {:status 200
                         :body (site-notes/org-notes db search org-id
                                                     (cond-> {}
                                                       statuses (assoc :statuses statuses)))}))}}]

      ;; --- Commands --------------------------------------------------------

      ;; Create org (lipas-admin only)
        ["/actions/create-org"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :parameters {:body org-schema/new-org}
           :handler (fn [req]
                      {:status 200
                       :body (org/create-org db
                                             (-> req :parameters :body)
                                             (-> req :identity :id))})}}]

      ;; Update org details (org-admin of the org; :id carries the org identity)
        ["/actions/update-org"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage :id)
           :parameters {:body org-schema/org-update}
           :handler (fn [req]
                    ;; `:type`/`:ownership` (the take-over ceiling) and `:ptv-data`
                    ;; (lipas-admin-only, has its own :users/manage endpoint) are
                    ;; enforced in the org layer: lipas-admins get the privileged
                    ;; full update, everyone else the admin-editable whitelist
                    ;; (name/contact/instructions) — see org/update-org-details!.
                      (let [body      (-> req :parameters :body)
                            author-id (-> req :identity :id)]
                        (if (roles/check-privilege (:identity req) {} :users/manage)
                          (org/update-org! db (:id body) body author-id)
                          (org/update-org-details! db (:id body) body author-id)))
                      {:status 200 :body {}})}}]

      ;; Update org PTV config (lipas-admin only). The LIPAS org id is :org-id;
      ;; the PTV config (which has its own PTV :org-id) is nested under :ptv-config.
        ["/actions/update-org-ptv-config"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:ptv-config org-schema/ptv-config-update]]}
           :handler (fn [req]
                      (org/update-org-ptv-config! db
                                                  (-> req :parameters :body :org-id)
                                                  (-> req :parameters :body :ptv-config)
                                                  (-> req :identity :id))
                      {:status 200
                       :body {:message "PTV configuration updated successfully"}})}}]

      ;; How many of the org's published service locations each language
      ;; version is in: what removing a language from the PTV config deletes
      ;; from PTV on their next syncs (lipas-admin only, as editing it).
        ["/actions/get-ptv-language-usage"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters {:body [:map [:ptv-org-id :string]]}
           :handler (fn [req]
                      {:status 200
                       :body (core/get-ptv-language-usage db (-> req :parameters :body :ptv-org-id))})}}]

      ;; --- Org-management rollout: which orgs' members get the org UI.
      ;; LIPAS-admin only; the admin page's rollout tab is the one place it
      ;; changes (it is also set at creation, see /actions/create-org). ---
        ["/actions/set-org-access-level"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:access-level org-schema/access-level]]}
           :handler (fn [req]
                      (let [{:keys [org-id access-level]} (-> req :parameters :body)]
                        (if (org/get-org db org-id)
                          (do (org/set-access-level! db org-id access-level
                                                     (-> req :identity :id))
                              {:status 200 :body {:access-level access-level}})
                          {:status 404 :body {:error "Organization not found"}})))}}]

      ;; --- Role-template catalog (the ceiling): lipas-admin only ---
        ["/actions/update-org-role-templates"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:role-templates org-schema/role-templates]]}
           :handler (fn [req]
                      (org/update-catalog! db
                                           (-> req :parameters :body :org-id)
                                           (-> req :parameters :body :role-templates)
                                           (-> req :identity :id))
                      {:status 200 :body {}})}}]

      ;; --- Org-admin self-service: invite a member by email (separate from the
      ;; lipas-admin user-management plane). Catalog-validated; creates an
      ;; account + sends the custom invitation email for unknown emails. ---
        ["/actions/invite-org-member"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:email :string]
                               [:roles {:optional true} [:vector :string]]
                               [:login-url handler-schema/magic-link-login-url]]}
           :handler (fn [req]
                      (let [{:keys [org-id login-url] :as body} (-> req :parameters :body)
                            result (core/invite-org-member!
                                     db emailer
                                     org-id
                                     (select-keys body [:email :roles])
                                     (-> req :identity :id)
                                     login-url)]
                        {:status 200 :body result}))}}]

      ;; --- Invite-form helper: is this email already a LIPAS account? Org-scoped
      ;; on purpose — you may only probe within an org you administer (same gate
      ;; as invite), so it can't be used to harvest valid addresses or enumerate
      ;; the user directory (GDPR). Returns ONLY a boolean. ---
        ["/actions/check-is-existing-user"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:email :string]]}
           :handler (fn [req]
                      {:status 200
                       :body {:exists (core/email-registered?
                                        db (-> req :parameters :body :email))}})}}]

      ;; --- Member management (org-admin, own org) ---
        ["/actions/remove-org-member"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:user-id :uuid]]}
           :handler (fn [req]
                      (org/remove-member! db
                                          (-> req :parameters :body :org-id)
                                          (-> req :parameters :body :user-id)
                                          (-> req :identity :id))
                      {:status 200 :body {}})}}]

        ["/actions/set-org-member-roles"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:user-id :uuid]
                               [:roles [:vector :string]]]}
           :handler (fn [req]
                      (org/set-member-roles! db
                                             (-> req :parameters :body :org-id)
                                             (-> req :parameters :body :user-id)
                                             (-> req :parameters :body :roles)
                                             (-> req :identity :id))
                      {:status 200 :body {}})}}]

      ;; --- Site notes: any member of an org-management org may write a note
      ;; on a site the org owns, archive/restore its notes, and delete archived
      ;; ones. Notes are append-only; status changes are logged, never
      ;; overwritten, and a deleted note stays in the database. ---
        ["/actions/create-site-note"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/member)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-id #'sports-site-schema/lipas-id]
                               [:body [:and
                                       [:string {:min 1 :max 4000}]
                                       [:fn {:error/message "should not be blank"}
                                        (complement str/blank?)]]]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-id] :as body} (-> req :parameters :body)
                            site (core/get-sports-site db lipas-id)]
                        (if (= (str org-id) (some-> site :owner-org-id str))
                          {:status 200
                           :body (site-notes/create-note! db
                                                          (update body :body str/trim)
                                                          (-> req :identity :id))}
                          {:status 403
                           :body {:error "Notes are only for sites the org owns"}})))}}]

        ["/actions/set-site-note-status"
         {:post
          {:no-doc true
           :require-privilege (fn [req] (note-org-member-or-admin? db req))
           :parameters {:body [:map
                               [:note-id :uuid]
                               [:status (into [:enum] site-notes/all-statuses)]]}
           :handler (fn [req]
                      (let [{:keys [note-id status]} (-> req :parameters :body)]
                        {:status 200
                         :body (site-notes/set-status! db
                                                       (site-notes/get-note db note-id)
                                                       status
                                                       (-> req :identity :id))}))}}]

      ;; --- Cross-org edit grants on owned sites (org-admin of the owner org) ---
        ["/actions/grant-site-edit"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-id #'sports-site-schema/lipas-id]
                               [:grantee-org-id org-schema/org-id]]}
           :handler (fn [req]
                    ;; Authorization (owning-org admin or LIPAS admin) is enforced
                    ;; in core/grant-site-edit! so every caller shares one rule.
                      (let [{:keys [org-id lipas-id grantee-org-id]} (-> req :parameters :body)]
                        (core/grant-site-edit! db search (:identity req) lipas-id grantee-org-id org-id)
                        {:status 200 :body {}}))}}]

        ["/actions/revoke-site-edit"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-id #'sports-site-schema/lipas-id]
                               [:grantee-org-id org-schema/org-id]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-id grantee-org-id]} (-> req :parameters :body)]
                        (core/revoke-site-edit! db search (:identity req) lipas-id grantee-org-id org-id)
                        {:status 200 :body {}}))}}]

      ;; --- Bulk field update (org-only): apply a partial patch (contact info,
      ;; core attributes, address, common properties) to many of the org's sites.
      ;; Gated by :site/create-edit for the org (admits admin + org-editor). ---
        ["/actions/mass-update-org-sites"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :site/create-edit)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids [:vector #'sports-site-schema/lipas-id]]
                               [:updates bulk-ops/updates-schema]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids updates]} (-> req :parameters :body)]
                        {:status 200
                         :body (bulk-ops/mass-update-org-sites!
                                 db search ptv (:identity req)
                                 org-id
                                 lipas-ids updates)}))}}]

      ;; --- Take-over: an org requests to claim the sites matching its rule.
      ;; Optional :lipas-ids = curated picker subset (must ⊆ the rule's
      ;; matches, else 400 :invalid-selection); approval applies exactly the
      ;; stored set. ---
        ["/actions/request-org-takeover"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids {:optional true} [:vector {:min 1} #'sports-site-schema/lipas-id]]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids]} (-> req :parameters :body)]
                        {:status 200
                         :body (org-takeover/create-request! db org-id
                                                             (-> req :identity :id)
                                                             :lipas-ids lipas-ids)}))}}]

      ;; --- LIPAS-admin direct reclaim (no approval queue round-trip) ---
        ["/actions/reclaim-org-sites"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids {:optional true} [:vector {:min 1} #'sports-site-schema/lipas-id]]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids]} (-> req :parameters :body)]
                        {:status 200
                         :body (org-takeover/reclaim-now! db search org-id
                                                          (:identity req)
                                                          :lipas-ids lipas-ids)}))}}]

      ;; --- Release: an org gives up ownership of selected sites (authority-
      ;; shedding ⇒ self-service for the org admin, no approval queue). The
      ;; preview drives the explicit confirmation (count + dropped edit-grants);
      ;; release! applies revisions clearing :owner-org-id/:edit-grants, with an
      ;; optional :owner relabel now that the org-type lock vanishes. ---
        ["/actions/preview-org-release"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids [:vector {:min 1} #'sports-site-schema/lipas-id]]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids]} (-> req :parameters :body)]
                        {:status 200
                         :body (org-takeover/preview-release db org-id lipas-ids)}))}}]
        ["/actions/release-org-sites"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids [:vector {:min 1} #'sports-site-schema/lipas-id]]
                               [:owner {:optional true} sports-site-schema/owner]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids owner]} (-> req :parameters :body)]
                        {:status 200
                         :body (org-takeover/release! db search org-id
                                                      (:identity req)
                                                      :lipas-ids lipas-ids
                                                      :owner owner)}))}}]

      ;; --- Edit grants in bulk. LIPAS admins grant an org edit access to sites
      ;; that have no owner org; the org's admin may waive any access it was
      ;; granted (authority-shedding ⇒ self-service, like release). ---
        ["/actions/preview-org-edit-grants"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:site-filter org-schema/edit-grant-filter]]}
           :handler (fn [req]
                      (let [{:keys [org-id site-filter]} (-> req :parameters :body)]
                        {:status 200
                         :body (org-grants/preview db org-id site-filter)}))}}]
        ["/actions/grant-org-edit-access"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids [:vector {:min 1} #'sports-site-schema/lipas-id]]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids]} (-> req :parameters :body)]
                        (if (org/get-org db org-id)
                          {:status 200
                           :body (org-grants/grant! db search org-id (:identity req) lipas-ids)}
                          {:status 404 :body {:error "Organization not found"}})))}}]
        ["/actions/waive-org-edit-access"
         {:post
          {:no-doc true
           :require-privilege (org-gate db :org/manage)
           :parameters {:body [:map
                               [:org-id org-schema/org-id]
                               [:lipas-ids [:vector {:min 1} #'sports-site-schema/lipas-id]]]}
           :handler (fn [req]
                      (let [{:keys [org-id lipas-ids]} (-> req :parameters :body)]
                        {:status 200
                         :body (org-grants/waive! db search org-id (:identity req) lipas-ids)}))}}]

      ;; --- Take-over approvals: lipas-admin reviews requested claims ---
        ["/actions/list-org-takeover-requests"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :parameters {:body [:map [:status {:optional true} [:enum "requested" "approved" "denied"]]]}
           :handler (fn [req]
                      {:status 200
                       :body (org-takeover/list-requests db (-> req :parameters :body :status))})}}]
      ;; the approver's preview: the request's STORED selection snapshot
      ;; (count + lightweight site rows), not a live rule re-run — approval
      ;; applies exactly this set
        ["/actions/preview-org-takeover-request"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :parameters {:body [:map [:request-id :uuid]]}
           :handler (fn [req]
                      {:status 200
                       :body (org-takeover/request-preview db
                                                           (-> req :parameters :body :request-id))})}}]
        ["/actions/approve-org-takeover"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :parameters {:body [:map [:request-id :uuid]]}
           :handler (fn [req]
                      {:status 200
                       :body (org-takeover/approve! db search
                                                    (-> req :parameters :body :request-id)
                                                    (:identity req))})}}]
        ["/actions/deny-org-takeover"
         {:post
          {:no-doc true
           :require-privilege :org/admin
           :parameters {:body [:map [:request-id :uuid]]}
           :handler (fn [req]
                      {:status 200
                       :body (org-takeover/deny! db
                                                 (-> req :parameters :body :request-id)
                                                 (:identity req))})}}]

        ["/actions/gdpr-remove-user"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :handler
           (fn [{:keys [body-params]}]
             (let [{:keys [id] :as user} (core/get-user! db (or (:id body-params)
                                                                (:username body-params)
                                                                (:email body-params)))]
               (core/gdpr-remove-user! db user)
               {:status 200
                :body (core/get-user db (str id))}))}}]

        ["/actions/autocomplete-sports-site"
         {:post
          {:no-doc false
           :handler
           (fn [{:keys [body-params]}]
             (let [s (some-> (:search-string body-params) str str/trim)
                   idx (get-in search [:indices :sports-site :search])
                   client (:client search)]
               (if (or (empty? s) (< (count s) 2))
                 {:status 200 :body []}
                 (let [lipas-id-num (try (Long/parseLong s) (catch Exception _ nil))
                       text-query {:multi_match
                                   {:query s
                                    :fields ["name^10" "search-meta.type.name.fi^3"
                                             "search-meta.location.city.name.fi^2"]
                                    :type "best_fields"
                                    :operator "and"}}
                       must-clause (if lipas-id-num
                                     [{:bool {:should [text-query
                                                       {:term {:lipas-id lipas-id-num}}]}}]
                                     [text-query])
                       resp (search*/search
                              client idx
                              {:size 15
                               :_source ["lipas-id" "name"
                                         "search-meta.type.name.fi"
                                         "search-meta.location.city.name.fi"]
                               :query
                               {:bool
                                {:must must-clause
                                 :filter [{:terms {:status ["active"
                                                            "out-of-service-temporarily"]}}]}}})
                       hits (-> resp :body :hits :hits)]
                   {:status 200
                    :body (mapv (fn [h]
                                  (let [src (:_source h)]
                                    {:lipas-id (:lipas-id src)
                                     :name (:name src)
                                     :type-name (get-in src [:search-meta :type :name :fi])
                                     :city-name (get-in src [:search-meta :location :city :name :fi])}))
                                hits)}))))}}]

        ["/actions/search"
         {:post
          {:no-doc false
           :handler
           ;; Unauthenticated raw passthrough to ES `_search` — the body must
           ;; be validated here, at the public boundary. See
           ;; lipas.backend.search-guard.
           (fn [{:keys [body-params]}]
             (core/search search (search-guard/check-query! body-params)))}}]

        ["/actions/find-fields"
         {:post
          {:no-doc false
           :parameters {:body handler-schema/find-fields-payload}
           :responses {200 {:body [:sequential [:map {:closed false}]]}}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (core/search-fields search body-params)})}}]

        ["/actions/request-registration"
         {:post
          {:no-doc true
           ;; Self-registration step 1: mails a registration link (or an
           ;; "account exists" note) to the address. Unauthenticated mail to an
           ;; address of the caller's choosing, so it gets the register budget.
           ;; `:register-url` is host-whitelisted like every other emailed-link
           ;; sink: the link carries the email-verification token.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 5}
           :parameters {:body [:map {:closed true}
                               [:email users-schema/email-schema]
                               [:register-url handler-schema/magic-link-login-url]
                               [:lang {:optional true} users-schema/registration-lang]]}
           :handler
           (fn [req]
             (core/request-registration! db emailer (-> req :parameters :body))
             {:status 200
              :body {:status "OK"}})}}]

        ["/actions/register"
         {:post
          {:no-doc true
           ;; Self-registration step 2: creates the account and mails Lipas support.
           ;; Gated by the email-verification token from step 1; the email is
           ;; read from the token, and only the coerced `:parameters` are used —
           ;; never the raw body — so nothing the client adds (permissions,
           ;; status, verification fields) reaches the account row.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 5}
           :parameters {:body users-schema/registration-payload-schema}
           :handler
           (fn [req]
             (core/register! db emailer (-> req :parameters :body))
             {:status 201
              :body {:status "OK"}})}}]

        ["/actions/request-email-change"
         {:post
          {:no-doc true
           ;; Self-service email change, step 1. Any logged-in user: the
           ;; always-true privilege makes privilege-middleware authenticate,
           ;; which also runs it before the per-user rate limit (that needs
           ;; :identity). Mails a confirmation link to the new address; nothing
           ;; changes until it is opened (core/request-email-change!).
           ;;
           ;; Requires the current password: a session alone must not be
           ;; enough to move the account to another inbox, or a stolen 6h
           ;; token becomes permanent ownership (change → confirm → password
           ;; reset). This also keeps impersonating admins out — they don't
           ;; know the password and have the admin endpoint instead. The
           ;; per-user rate limit bounds guessing.
           :require-privilege (fn [_req] true)
           :rate-limit {:key :user :window-ms rate-limit/hour-ms :max 5}
           :parameters {:body [:map {:closed true}
                               [:new-email users-schema/email-schema]
                               [:password [:string {:min 1 :max 128}]]
                               [:confirm-url handler-schema/magic-link-login-url]
                               [:lang {:optional true} users-schema/registration-lang]]}
           :handler
           (fn [{:keys [identity parameters]}]
             (let [{:keys [new-email password confirm-url lang]} (:body parameters)
                   user (core/get-user! db (str (:id identity)))]
               (core/check-current-password! user password)
               (core/request-email-change! db emailer {:user        user
                                                       :new-email   new-email
                                                       :confirm-url confirm-url
                                                       :lang        lang
                                                       :actor       (or (:impersonator identity) user)
                                                       :admin?      false}))
             {:status 200 :body {:status "OK"}})}}]

        ["/actions/request-email-change-for-user"
         {:post
          {:no-doc true
           ;; Admin-initiated email change. Same confirmation as self-service:
           ;; the new address must open the link, so a typo can't hand an
           ;; account to a stranger.
           :require-privilege :users/manage
           :parameters {:body [:map {:closed true}
                               [:id :string]
                               [:new-email users-schema/email-schema]
                               [:confirm-url handler-schema/magic-link-login-url]
                               [:lang {:optional true} users-schema/registration-lang]]}
           :handler
           (fn [{:keys [identity parameters]}]
             (let [{:keys [id new-email confirm-url lang]} (:body parameters)]
               (core/request-email-change! db emailer {:user        (core/get-user! db id)
                                                       :new-email   new-email
                                                       :confirm-url confirm-url
                                                       :lang        lang
                                                       :actor       identity
                                                       :admin?      true}))
             {:status 200 :body {:status "OK"}})}}]

        ["/actions/confirm-email-change"
         {:post
          {:no-doc true
           ;; Email change, step 2, from the link in the new inbox.
           ;; Unauthenticated on purpose: the email-change token is the
           ;; credential, and the link is typically opened in a mail client's
           ;; browser, not the logged-in one. It mails the old address, hence
           ;; the budget.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 10}
           :parameters {:body [:map {:closed true}
                               [:token [:string {:min 1 :max 4096}]]]}
           :handler
           (fn [{:keys [parameters]}]
             (core/confirm-email-change! db emailer (-> parameters :body :token))
             {:status 200 :body {:status "OK"}})}}]

        ["/actions/login"
         {:post
          {:no-doc true
           :middleware [(mw/basic-auth db) mw/auth]
           :handler
           (fn [{:keys [identity]}]
             (core/login! db identity)
             {:status 200 :body identity})}}]

        ["/actions/refresh-login"
         {:get
          {:no-doc true
           :middleware [mw/token-auth mw/auth]
           :handler
           (fn [{:keys [identity]}]
             (let [stored (core/get-user! db (-> identity :id))]
               ;; A deactivated or GDPR-archived account must not be able to
               ;; renew its session. See lipas.backend.auth/active?.
               ;;
               ;; Belt and braces now: archiving via core/update-user-status!
               ;; also moves the account's `tokens_valid_from`, so mw/auth above
               ;; already rejected the presented token before this handler ran
               ;; (lipas.backend.token-revocation). This stays as the check that
               ;; does not depend on the archiving path having revoked — a
               ;; status set by hand in the database, say.
               (if-not (auth/active? stored)
                 (resp/unauthorized {:error "Not authorized"})
                 (let [user (auth/enrich-org-roles db stored)
                       ;; Impersonation sessions keep the :impersonator claim and
                       ;; the short expiry across refreshes so they can't be
                       ;; laundered into regular sessions.
                       impersonator (:impersonator identity)]
                   ;; This is where an emailed magic link lands, so for an
                   ;; unverified invite account it is the first proof of the
                   ;; inbox. Never for an impersonation session — that's the
                   ;; admin, not the owner.
                   (when-not impersonator
                     (core/mark-email-verified-by-login! db stored))
                   {:status 200
                    :body (merge (dissoc user :password)
                                 {:token (if impersonator
                                           (jwt/create-token user
                                                             :valid-seconds core/impersonation-token-valid-seconds
                                                             :extra-claims {:impersonator impersonator})
                                           (jwt/create-token user))}
                                 (when impersonator
                                   {:impersonator impersonator}))}))))}}]

        ["/actions/request-password-reset"
         {:post
          {:no-doc true
           ;; Unauthenticated and it sends mail, so it is both a mail-bomb
           ;; vector and free work for anyone who wants it.
           ;;
           ;; The budget is per client IP and deliberately not tight: LIPAS
           ;; users are municipal staff, and a whole municipality often shares
           ;; one public address, so a low cap would lock real colleagues out
           ;; of password reset. 10/h still turns "unlimited" into a nuisance.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 10}
           ;; `:reset-url` is domain-whitelisted exactly like the `:login-url`
           ;; on /actions/order-magic-link, and the map is CLOSED. The emailed
           ;; link carries a 7-day login token, so an attacker-chosen host
           ;; turns this unauthenticated endpoint into account takeover for
           ;; any address they name. The previous schema declared only
           ;; `:email`, but the handler passed the RAW body through — reitit
           ;; coercion writes to `:parameters`, never to `:body-params`, so
           ;; `:reset-url` reached `create-magic-link` unvalidated. Read from
           ;; `:parameters` here so the schema is actually load-bearing.
           ;; `:email` stays a plain string on purpose: it is only ever looked
           ;; up in the DB, and a stricter regex would lock legacy accounts
           ;; with unusual-but-valid addresses out of password reset.
           :parameters {:body [:map {:closed true}
                               [:email :string]
                               [:reset-url handler-schema/magic-link-login-url]]}
           :handler
           (fn [req]
             (core/send-password-reset-link! db emailer (-> req :parameters :body))
             {:status 200
              :body {:status "OK"}})}}]

        ["/actions/reset-password"
         {:post
          {:no-doc true
           ;; Unauthenticated on purpose: the password-reset token from the
           ;; emailed link is the credential, and a session is NOT accepted —
           ;; otherwise a stolen session could set a password it knows and keep
           ;; the account (core/reset-password-with-token!). Signed-in users get
           ;; the same link mailed to their own address.
           :parameters {:body [:map {:closed true}
                               [:token [:string {:min 1 :max 4096}]]
                               [:password users-schema/password-schema]]}
           :handler
           (fn [{:keys [parameters]}]
             (let [{:keys [token password]} (:body parameters)]
               (core/reset-password-with-token! db token password))
             {:status 200
              :body {:status "OK"}})}}]

        ["/actions/impersonate"
         {:post
          {:no-doc true
           :require-privilege :users/impersonate
           :parameters {:body {:id string?}}
           :handler
           (fn [{:keys [identity parameters]}]
             {:status 200
              :body (core/impersonate! db identity (-> parameters :body :id))})}}]

        ["/actions/update-user-permissions"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters
           {:body
            {:id string?
             :login-url handler-schema/magic-link-login-url
             :permissions users-schema/permissions-schema}}
           :handler
           (fn [req]
             (let [params (-> req :parameters :body)
                   _ (core/update-user-permissions! db emailer params)]
               {:status 200
                :body {:status "OK"}}))}}]

        ["/actions/update-user-status"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters
           {:body
            {:id string?
             :status users-schema/user-status}}
           :handler
           (fn [req]
             {:status 200
              :body (core/update-user-status! db (-> req :parameters :body))})}}]

        ["/actions/update-user-data"
         {:post
          {:no-doc true
           :middleware [mw/token-auth mw/auth]
           :parameters
           {:body users-schema/user-data-schema}
           :handler
           (fn [req]
             (let [user-data (-> req :parameters :body)
                   user (:identity req)]
               {:status 200
                :body (core/update-user-data! db user user-data)}))}}]

        ["/actions/order-magic-link"
         {:post
          {:no-doc true
           ;; Same shape and same shared-NAT reasoning as
           ;; /actions/request-password-reset above.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 10}
           :parameters
           {:body
            {:email users-schema/email-schema
             :login-url handler-schema/magic-link-login-url
             :variant handler-schema/email-variant}}
           :handler
           ;; An unknown address is a no-op answering 200, not a 404. Using
           ;; `get-user!` here made this an account-existence oracle for an
           ;; unauthenticated caller, exactly as request-password-reset was —
           ;; see core/send-password-reset-link!.
           (fn [req]
             (let [{:keys [email login-url variant]} (-> req :parameters :body)]
               (if-let [user (core/get-user db email)]
                 (core/send-magic-link! db emailer {:user user
                                                    :login-url login-url
                                                    :variant (keyword variant)})
                 (log/infof "Magic link requested for an address with no account"))
               {:status 200 :body {:status "OK"}}))}}]

        ["/actions/send-magic-link"
         {:post
          {:no-doc true
           :require-privilege :users/manage
           :parameters
           ;; Whitelisted like every other magic-link sink. Admin-gated, so
           ;; this was never the exposed one, but it emails the same 7-day
           ;; login token — leaving one unvalidated sink is how the next
           ;; bypass gets found.
           {:body
            {:login-url handler-schema/magic-link-login-url
             :variant handler-schema/email-variant
             :user users-schema/new-user-schema}}
           :handler
           (fn [req]
             (let [user (-> req :parameters :body :user)
                   variant (-> req :parameters :body :variant keyword)
                   user (or (core/get-user db (:email user))
                            ;; No password from the client: an account made
                            ;; here must only be reachable through the emailed
                            ;; link, which is what lets its first login count as
                            ;; email verification (core/mark-email-verified-by-login!).
                            (do (core/add-user! db (dissoc user :password))
                                (core/get-user db (:email user))))
                   url (-> req :parameters :body :login-url)
                   params {:user user :variant variant :login-url url}
                   _ (core/send-magic-link! db emailer params)]
               {:status 200 :body {:status "OK"}}))}}]

        ["/actions/add-reminder"
         {:post
          {:no-doc true
           :middleware [mw/token-auth mw/auth]
           :parameters
           {:body reminders-schema/new-reminder}
           :handler
           (fn [{:keys [identity parameters]}]
             (let [reminder (:body parameters)]
               {:status 200
                :body (core/add-reminder! db identity reminder)}))}}]

        ["/actions/update-reminder-status"
         {:post
          {:no-doc true
           :middleware [mw/token-auth mw/auth]
           :parameters
           {:body
            {:id uuid?
             :status reminders-schema/reminder-status}}
           :handler
           (fn [{:keys [identity parameters]}]
             (let [params (:body parameters)]
               {:status 200
                :body (core/update-reminder-status! db identity params)}))}}]

        ["/actions/get-upcoming-reminders"
         {:post
          {:no-doc true
           :middleware [mw/token-auth mw/auth]
           :handler
           (fn [{:keys [identity]}]
             {:status 200
              :body (core/get-users-pending-reminders! db identity)})}}]

        ["/actions/create-energy-report"
         {:post
          {:no-doc true
           :parameters
           {:body handler-schema/energy-report-req}
           :handler
           (fn [{:keys [parameters]}]
             (let [type-code (-> parameters :body :type-code)
                   year (-> parameters :body :year)]
               {:status 200
                :body (core/energy-report db type-code year)}))}}]

        ["/actions/create-sports-sites-report"
         {:post
          {:no-doc false
           :parameters
           {:body handler-schema/sports-site-report-req}
           :handler
           (fn [{:keys [parameters]}]
             ;; :search-query is handed to search/scroll verbatim — validate it
             ;; before the piped-input-stream body is built.
             (let [query (search-guard/check-query! (-> parameters :body :search-query))
                   fields (-> parameters :body :fields)
                   locale (-> parameters :body :locale)
                   format* (or (-> parameters :body :format) "xlsx")]
               {:status 200
                :headers (condp = format*
                           "xlsx" {"Content-Type" (-> utils/content-type :xlsx)
                                   "Content-Disposition" "inline; filename=\"lipas.xlsx\""}
                           "geojson" {"Content-Type" "application/json"
                                      "Content-Disposition" "inline; filename=\"lipas.geojson\""}
                           "csv" {"Content-Type" "text/csv"
                                  "Content-Disposition" "inline; filename=\"lipas.csv\""})
                :body
                (ring-io/piped-input-stream
                  (fn [out]
                    (condp = format*
                      "xlsx" (core/sports-sites-report-excel search query fields locale out)
                      "geojson" (core/sports-sites-report-geojson search query fields locale out)
                      "csv" (core/sports-sites-report-csv search query fields locale out))))}))}}]

        ["/actions/create-data-model-report"
         {:post
          {:no-doc false
           :parameters {:body {}}
           :handler
           (fn [{:keys [_parameters]}]
             {:status 200
              :headers {"Content-Type" (-> utils/content-type :xlsx)
                        "Content-Disposition" "inline; filename=\"lipas_tietomalli.xlsx\""}
              :body (ring-io/piped-input-stream (fn [out] (core/data-model-report out)))})}}]

      ;; Old simple db version
        ["/actions/create-finance-report"
         {:post
          {:no-doc true
           :parameters
           {:body handler-schema/finance-report-req}
           :handler
           (fn [{:keys [parameters]}]
             (let [params (:body parameters)]
               {:status 200
                :body (core/finance-report db params)}))}}]

      ;; New version that uses ES backend
        ["/actions/query-finance-report"
         {:post
          {:no-doc true
           :parameters
           {:body [:map {:closed false}]}
           :handler
           (fn [{:keys [parameters]}]
             (let [params (search-guard/check-query! (:body parameters))]
               {:status 200
                :body (core/query-finance-report search params)}))}}]

      ;; Subsidies
        ["/actions/query-subsidies"
         {:post
          {:no-doc true
           :parameters
           {:body [:map {:closed false}]}
           :handler
           (fn [{:keys [parameters]}]
             (let [params (search-guard/check-query! (:body parameters))]
               {:status 200
                :body (core/query-subsidies search params)}))}}]

        ["/actions/calculate-stats"
         {:post
          {:no-doc true
           :parameters {:body handler-schema/calculate-stats-payload}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (core/calculate-stats db search body-params)})}}]

      ;; Accessibility
        ["/actions/get-accessibility-statements"
         {:post
          {:no-doc true
           :parameters {:lipas-id int?}
           :handler
           (fn [{:keys [body-params]}]
             (let [lipas-id (-> body-params :lipas-id)]
               {:status 200
                :body (core/get-accessibility-statements lipas-id)}))}}]

        ["/actions/get-accessibility-app-url"
         {:post
          {:no-doc true
           :middleware [mw/token-auth mw/auth]
           :parameters {:lipas-id int?}
           :handler
           (fn [{:keys [body-params identity]}]
             (let [lipas-id (-> body-params :lipas-id)]
               {:status 200
                :body (core/get-accessibility-app-url db identity lipas-id)}))}}]

      ;;; Analysis ;;;

      ;; Search Schools
        ["/actions/search-schools"
         {:post
          {:no-doc true
           :handler
           (fn [{:keys [body-params]}]
             (core/search-schools search (search-guard/check-query! body-params)))}}]

      ;; Search population
        ["/actions/search-population"
         {:post
          {:no-doc true
           :handler
           (fn [{:keys [body-params]}]
             (core/search-population search (search-guard/check-query! body-params)))}}]

      ;; Calc distances and travel-times
        ["/actions/calc-distances-and-travel-times"
         {:post
          {:no-doc true
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (core/calc-distances-and-travel-times search body-params)})}}]

      ;; Create analysis report
        ["/actions/create-analysis-report"
         {:post
          {:no-doc true
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :headers {"Content-Type" (-> utils/content-type :xlsx)
                        "Content-Disposition" "inline; filename=\"lipas.xlsx\""}
              :body
              (ring-io/piped-input-stream
                (fn [out]
                  (core/create-analysis-report body-params out)))})}}]

      ;; Front page stats
        ["/actions/get-front-page-stats"
         {:post
          {:no-doc true
           :handler
           (fn [_]
             {:status 200
              :body (core/get-front-page-stats db search)})}}]

      ;; Get newsletter
        ["/actions/get-newsletter"
         {:post
          {:no-doc false
           :handler
           (fn [_]
             {:status 200
              :body (core/get-newsletter mailchimp)})}}]

      ;; Subscribe newsletter
        ["/actions/subscribe-newsletter"
         {:post
          {:no-doc false
           ;; Unauthenticated write to the external Mailchimp list.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 5}
           :parameters
           {:body
            {:email users-schema/email-schema}}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (core/subscribe-newsletter mailchimp body-params)})}}]

      ;; Calculate diversity indices
        ["/actions/calc-diversity-indices"
         {:post
          {:no-doc true
           :parameters {:body [:map {:closed false}]}
           :handler
           (fn [{:keys [parameters]}]
             (let [body (:body parameters)]
               (if (malli/validate diversity-schema/diversity-indices-req body)
                 {:status 200
                  :body (core/calc-diversity-indices search body)}
                 {:status 400
                  :body {:error (-> (malli/explain diversity-schema/diversity-indices-req body)
                                    me/humanize)}})))}}]

      ;; Send feedback
        ["/actions/send-feedback"
         {:post
          {:no-doc false
           ;; Unauthenticated mail straight into the ops inbox.
           :rate-limit {:key :ip :window-ms rate-limit/hour-ms :max 10}
           :parameters
           {:body feedback-schema/feedback-payload}
           :handler
           ;; The coerced body, not the raw one: only the schema's keys may
           ;; reach the ops inbox.
           (fn [{:keys [parameters]}]
             (core/send-feedback! emailer (:body parameters))
             {:status 200
              :body {:status "OK"}})}}]

        ;; Check sports-site name
        ["/actions/check-sports-site-name"
         {:post
          {:no-doc true
           :parameters
           {:body handler-schema/check-sports-site-name-payload}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (core/check-sports-site-name search body-params)})}}]

        ["/actions/upload-utp-image"
         {:post
          {:no-doc false
           :require-privilege utp-image-upload-access?
           ;; multipart/multipart-middleware parses the body AND coerces
           ;; `:parameters {:multipart ...}` itself — the global
           ;; coerce-request-middleware has no :multipart parameter source, so it
           ;; ignores this route's schema entirely. That coupling is why the
           ;; middleware has to stay HERE, inside the route vector, and why a
           ;; caller who clears the gate but sends a malformed multipart body gets
           ;; 400 rather than a handler error. Do NOT "fix" the ordering: the
           ;; handler is unreachable to unauthorized callers either way
           ;; (privilege-middleware mounts token-auth + auth ABOVE this vector, so
           ;; it answers 401/403 before the body is even parsed), real multipart
           ;; uploads authenticate correctly, and hoisting it risks breaking a
           ;; working upload for no security gain. mw/token-auth + mw/auth below
           ;; are now redundant with privilege-middleware; kept so the route still
           ;; reads as authenticated if the privilege ever becomes `nil`.
           :middleware [multipart/multipart-middleware mw/token-auth mw/auth]
           ;; Server-side mirror of the `accept` list both file pickers use
           ;; (sports_sites/activities/views.cljs, loi/views.cljs). Declaring the
           ;; limits in the schema means the multipart coercer answers 400 for a
           ;; bad content-type or an oversized file for free, before the handler
           ;; (and before the CMS) sees anything. `:content-type` is
           ;; client-supplied and trivially spoofed, so the bytes are verified
           ;; again in core/upload-utp-image!.
           :parameters {:multipart {:file [:map
                                           [:filename :string]
                                           [:content-type [:enum
                                                           "image/png"
                                                           "image/jpeg"
                                                           "image/jpg"
                                                           "image/webp"]]
                                           [:tempfile :any]
                                           ;; 20 MB. nginx already caps request
                                           ;; bodies at 50m (nginx/nginx.conf) and
                                           ;; phone photos routinely run 5-10 MB,
                                           ;; so this bounds abuse rather than
                                           ;; optimising storage.
                                           [:size [:int {:max (* 20 1024 1024)}]]]}}
           :handler
           (fn [{:keys [parameters multipart-params identity]}]
             (let [params {:lipas-id (get multipart-params "lipas-id")
                           :filename (-> parameters :multipart :file :filename)
                           :data (-> parameters :multipart :file :tempfile)
                           :user identity}]
               {:status 200
                :body (core/upload-utp-image! params)}))}}]

        ["/actions/save-loi"
         {:post
          {:no-doc false
           :require-privilege [{:type-code ::roles/any
                                :city-code ::roles/any
                                :activity ::roles/any}
                               :loi/create-edit]
           :parameters
           {:body loi-schema/loi}
           :handler
           (fn [{:keys [body-params identity]}]
             {:status 200
              :body (core/upsert-loi! db search identity body-params)})}}]

        ["/actions/search-lois"
         {:post
          {:no-doc false
           ;; Same check the FE already makes client-side before it will even
           ;; issue this request (lipas.ui.loi.events/::search). It was
           ;; commented out here because the tests didn't send a token — which
           ;; meant the only enforcement was in the client. `:loi/view` is not
           ;; in the `:default` role, so anonymous callers were never supposed
           ;; to reach this.
           :require-privilege [{:type-code ::roles/any
                                :city-code ::roles/any
                                :activity ::roles/any}
                               :loi/view]
           :parameters {:body handler-schema/search-lois-payload}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (core/search-lois-with-params search body-params)})}}]

        ["/actions/save-help-data"
         {:post
          {:no-doc true
           :require-privilege :help/manage
           :parameters {:body help-schema/SaveHelpDataBody}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (help/save-help-data db (:locale body-params) (:data body-params))})}}]

        ["/actions/get-help-data"
         {:post
          {:no-doc true
           :responses {200 {:body help-schema/HelpData}}
           :handler
           (fn [_]
             {:status 200
              :body (help/get-help-data db)})}}]

        ["/actions/save-help-draft"
         {:post
          {:no-doc true
           :require-privilege :help/manage
           :parameters {:body help-schema/SaveHelpDataBody}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (help/save-help-draft db (:locale body-params) (:data body-params))})}}]

        ["/actions/get-help-versions"
         {:post
          {:no-doc true
           :require-privilege :help/manage
           :parameters {:body help-schema/HelpVersionsBody}
           :handler
           (fn [{:keys [body-params]}]
             {:status 200
              :body (help/get-help-versions db (:locale body-params))})}}]

        ["/actions/get-help-version"
         {:post
          {:no-doc true
           :require-privilege :help/manage
           :parameters {:body [:map [:id :string]]}
           :handler
           (fn [{:keys [body-params]}]
             (if-let [version (help/get-help-version
                                db (java.util.UUID/fromString (:id body-params)))]
               {:status 200 :body version}
               {:status 404 :body {:error "Version not found"}}))}}]

        ["/actions/assistant-chat"
         {:post
          {:no-doc true
           :require-privilege :ai-assistant/use
           ;; Was `assistant/chat-rate-limit`, enforced by a private limiter
           ;; inside `assistant/chat!`. Now the shared limiter: it rejects
           ;; before the handler (and before the tool loop) runs, sends
           ;; Retry-After, and evicts empty buckets.
           ;;
           ;; The old private limiter allowed 30/h. Raised to 300/h because a
           ;; budget a real user can hit mid-conversation is a support problem,
           ;; not a saving; this is a runaway/abuse backstop. Note one chat can
           ;; fan out to `assistant/max-tool-iterations` rounds of model calls,
           ;; so the provider-call ceiling is a multiple of this number.
           :rate-limit {:key :user :window-ms rate-limit/hour-ms :max 300}
           :parameters {:body [:map
                               [:message [:string {:min 1 :max 2000}]]
                               [:history {:optional true}
                                [:vector
                                 [:map
                                  [:role [:enum "user" "assistant"]]
                                  [:text :string]]]]
                               [:context {:optional true} assistant/context-schema]]}
           :handler
           (fn [req]
             (let [{:keys [message history context]} (:body-params req)]
               (assistant/chat! {:db db
                                 :search search
                                 :user (:identity req)
                                 :message message
                                 :history (or history [])
                                 :context context})))}}]

        ["/actions/assistant-escalate"
         {:post
          {:no-doc true
           :require-privilege :ai-assistant/use
           ;; Was `assistant/escalation-rate-limit` (5 per 24 h per user).
           ;; Mails Lipas support through the job queue, so the budget bounds an
           ;; ops-inbox flood rather than a model bill.
           :rate-limit {:key :user :window-ms rate-limit/day-ms :max 5}
           :parameters {:body [:map
                               [:summary [:string {:min 1 :max 2000}]]
                               [:transcript {:optional true}
                                [:vector
                                 [:map
                                  [:role [:enum "user" "assistant"]]
                                  [:text :string]]]]
                               [:context {:optional true} assistant/context-schema]]}
           :handler
           (fn [req]
             (let [{:keys [summary transcript context]} (:body-params req)]
               (assistant/escalate! {:db db
                                     :user (:identity req)
                                     :summary summary
                                     :transcript (or transcript [])
                                     :context context})))}}]

      ;; Heatmap analysis
        ["/actions/create-heatmap"
         {:post
          {:no-doc false
           ;; Heatmap is a released analysis tool, gated like the analysis
           ;; panel that hosts it (lipas.ui.map.views). ::roles/any is needed
           ;; because :analysis-tool/use comes from `basic`, i.e. from
           ;; city/type/site-scoped roles that a nil context never matches.
           :require-privilege [{:type-code ::roles/any
                                :city-code ::roles/any
                                :lipas-id ::roles/any}
                               :analysis-tool/use]
           :parameters {:body heatmap/HeatmapParams}
           :responses {200 {:body heatmap/CreateHeatmapResponse}}
           :handler
           (fn [req]
             (let [params (:body-params req)
                   data (heatmap/create ctx params)]
               {:status 200
                :body {:data data
                       :metadata {:dimension (:dimension params)
                                  :weight-by (:weight-by params)
                                  :total-features (count data)}}}))}}]

        ["/actions/get-heatmap-facets"
         {:post
          {:no-doc false
           ;; See /actions/create-heatmap above.
           :require-privilege [{:type-code ::roles/any
                                :city-code ::roles/any
                                :lipas-id ::roles/any}
                               :analysis-tool/use]
           :parameters {:body heatmap/FacetParams}
           :responses {200 {:body heatmap/GetHeatmapFacetsResponse}}
           :handler
           (fn [req]
             (let [params (:body-params req)]
               {:status 200
                :body (heatmap/get-facets ctx params)}))}}]

        (ptv-handler/routes ctx)
        (workbench-handler/routes ctx)
        (jobs-handler/routes ctx)]

       (v1/routes ctx)
       (v2/routes ctx)]

      {:data
       {:coercion reitit.coercion.malli/coercion
        :muuntaja m/instance
        :middleware [;; database into the request, FIRST so everything below can
                   ;; rely on it. mw/auth needs it for the per-user token
                   ;; revocation check and has no other way to reach ctx.
                     (mw/wrap-db db)
                   ;; query-params & form-params
                     params/wrap-params
                   ;; content-negotiation
                     muuntaja/format-negotiate-middleware
                   ;; encoding response body
                     muuntaja/format-response-middleware
                   ;; add cors headers and respond to OPTIONS requests,
                   ;; - before privilege check, so options request is handled first.
                   ;; - before exception handling, so error responses also get cors headers.
                     mw/cors-middleware
                   ;; exception handling
                     exceptions-mw
                   ;; decoding request body
                     muuntaja/format-request-middleware
                   ;; rejecting NUL and ESC in user input, once the body is
                   ;; decoded and before coercion
                     control-chars/middleware
                   ;; coercing response bodys
                     coercion/coerce-response-middleware
                   ;; coercing request parameters
                     coercion/coerce-request-middleware
                   ;; privilege check based on route-data,
                   ;; also enables token-auth and auth checks
                   ;; per route.
                     mw/privilege-middleware
                   ;; per-route rate limiting based on route-data. INSIDE the
                   ;; privilege check on purpose: `:key :user` needs
                   ;; `:identity`, and a request that is going to be rejected
                   ;; with 401/403 shouldn't spend anyone's budget.
                     rate-limit/middleware]}})
    (ring/routes
      (swagger-ui/create-swagger-ui-handler {:path "/api/swagger-ui" :url "/api/swagger.json"})
      (ring/create-default-handler))))
