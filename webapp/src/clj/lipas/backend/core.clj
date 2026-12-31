(ns lipas.backend.core
  (:require [buddy.core.codecs :as codecs]
            [buddy.core.hash :as buddy-hash]
            [buddy.hashers :as hashers]
            [cheshire.core :as json]
            [clojure.core.async :as async]
            [clojure.data.csv :as csv]
            [clojure.java.jdbc :as jdbc]
            [clojure.string :as str]
            [dk.ative.docjure.spreadsheet :as excel]
            [lipas.backend.accessibility :as accessibility]
            [lipas.backend.analysis.diversity :as diversity]
            [lipas.backend.analysis.reachability :as reachability]
            [lipas.backend.api.v1.locations :as legacy-locations]
            [lipas.backend.api.v1.sports-place :as legacy-sports-place]
            [lipas.backend.api.v1.transform :as legacy-transform]
            [lipas.backend.db.db :as db]
            [lipas.backend.db.sports-site :as sports-site-db]
            [lipas.backend.email :as email]
            [lipas.backend.geom-utils :refer [feature-coll->geom-coll]]
            [lipas.backend.gis :as gis]
            [lipas.backend.jwt :as jwt]
            [lipas.backend.municipalities :as municipalities]
            [lipas.backend.newsletter :as newsletter]
            [lipas.backend.org :as org]
            [lipas.backend.search :as search]
            [lipas.backend.token-revocation :as revocation]
            [lipas.data-model-export :as data-model-export]
            [lipas.data.admins :as admins]
            [lipas.data.cities :as cities]
            [lipas.data.loi :as loi-data]
            [lipas.data.owners :as owners]
            [lipas.data.ptv :as ptv-data]
            [lipas.data.types :as types]
            [lipas.i18n.core :as i18n]
            [lipas.integration.utp.cms :as utp-cms]
            [lipas.jobs.core :as jobs]
            [lipas.jobs.registry :as jobs-registry]
            [lipas.reports :as reports]
            [lipas.roles :as roles]
            [lipas.search-query :as search-query]
            [lipas.utils :as utils]
            [next.jdbc :as next-jdbc]
            [next.jdbc.result-set :as rs]
            [taoensso.timbre :as log])
  (:import [java.io File FileInputStream OutputStreamWriter]))

(def cache "Simple atom cache for things that (hardly) never change."
  (atom {}))

(def cities (utils/index-by :city-code cities/all))
(def types types/all)
(def admins admins/all)
(def owners owners/all)

;;; Jobs ;;;

(defn get-job-admin-metrics
  "Get comprehensive job queue metrics for admin dashboard."
  [db opts]
  (jobs/get-admin-metrics db opts))

(defn get-job-queue-health
  "Get current job queue health for admin monitoring."
  [db]
  (jobs/get-queue-health db))

;;; User ;;;

(defn username-exists? [db user]
  (some? (db/get-user-by-username db user)))

(defn email-exists? [db user]
  (some? (db/get-user-by-email db user)))

(defn add-user! [db user]
  (when (username-exists? db user)
    (throw (ex-info "Username is already in use!"
                    {:type :username-conflict})))

  (when (email-exists? db user)
    (throw (ex-info "Email is already in use!"
                    {:type :email-conflict})))

  (let [defaults {:permissions {:roles []}
                  :status "active"
                  :username (:email user)
                  :user-data {}
                  :password (str (utils/gen-uuid))}
        user (-> (merge defaults user)
                 (update :password hashers/encrypt))]

    (db/add-user! db user)
    {:status "OK"}))

(defn- add-user-event!
  ([db user evt-name]
   (add-user-event! db user evt-name {}))
  ([db user evt-name data]
   (let [user (db/get-user-by-id db user)
         defaults {:event-date (utils/timestamp) :event evt-name}
         evt (merge defaults data)
         user (update-in user [:history :events] conj evt)]
     (db/update-user-history! db user))))

(defn mark-email-verified-by-login!
  "Records the first login of an account whose email was never verified.

  After the email-verification migration, every unverified account was created
  FOR its address — by an org invite or an admin magic link — with a random
  password nobody knows (self-registration verifies before the row exists; the
  admin endpoint strips any client-supplied password). The only ways in are
  the emailed link or a password reset, both of which go through the inbox, so
  a successful login proves the address.

  Callers must not pass an impersonation session: that login is the admin's,
  not the account owner's."
  [db user]
  (when (and (:id user) (nil? (:email-verified-via user)))
    (db/mark-user-email-verified! db user "login")))

(defn login! [db user]
  (mark-email-verified-by-login! db user)
  (add-user-event! db user "login"))

(defn- url-origin
  "`scheme://host[:port]` of a URL that already passed the magic-link host
  whitelist (lipas.schema.handler/magic-link-url?)."
  [url]
  (let [uri (java.net.URI. ^String url)]
    (str (.getScheme uri) "://" (.getRawAuthority uri))))

(defn request-registration!
  "Self-registration, step 1: mail a link proving the requester reads `email`.

  No account row is written. The link carries a signed, 24h email-verification
  token (lipas.backend.jwt); the account is created only when the form it opens
  is submitted (see `register!`). A mistyped address therefore leaves nothing
  behind but a mail nobody reads.

  An address that already has an account gets a \"you already have an account\"
  mail instead. The caller sees the same 200 either way, so this is not an
  account-existence oracle — same reasoning as `send-password-reset-link!`, and
  likewise the address is kept out of the log."
  [db emailer {:keys [email register-url lang]}]
  (let [lang (keyword (or lang "fi"))]
    (if (db/get-user-by-email db {:email email})
      (let [origin (url-origin register-url)]
        (email/send-registration-account-exists-email!
          emailer email lang {:login-url (str origin "/kirjaudu")
                              :reset-url (str origin "/passu-hukassa")})
        (log/infof "Registration link requested for an address that already has an account"))
      (let [token (jwt/create-email-verification-token email)]
        (email/send-registration-link-email!
          emailer email lang {:link        (str register-url "?token=" token)
                              :valid-hours (quot jwt/email-verification-valid-seconds 3600)})
        (log/infof "Registration link sent")))
    {:status "OK"}))

(defn register!
  "Self-registration, step 2: create the account from the form the emailed link
  opened. The email address comes from the verified token, never from the
  request — which is what makes the account's `email_verified_via` true.

  The account starts with no roles; a LIPAS admin grants them after reading the
  notification sent to Lipas support."
  [db emailer {:keys [token username password user-data]}]
  (let [email (or (jwt/unsign-email-verification-token token)
                  (throw (ex-info "Invalid or expired registration link"
                                  {:type :invalid-registration-token})))
        user  {:email              email
               :username           username
               :password           password
               :user-data          user-data
               :email-verified-at  (java.sql.Timestamp/from (java.time.Instant/now))
               :email-verified-via "registration"}]
    (add-user! db user)
    (email/send-register-notification! emailer "lipas@lvv.fi" user)
    {:status "OK"}))

;;; Email change ;;;
;;
;; The stored address is a credential, not contact data: magic links, password
;; reset, invites and permission mails all trust whoever reads it. So a change —
;; self-service or admin — takes effect only when a link sent to the NEW address
;; is opened. See docs/wip/email-change.md.

(defn mask-email
  "n***@example.fi: enough for the owner to recognise, not enough to learn."
  [email]
  (let [[local domain] (str/split (str email) #"@" 2)]
    (str (subs local 0 (min 1 (count local))) "***@" domain)))

(defn- address-taken?
  "Whether another account already uses `email` as its email OR its username.
  Invite-created accounts have username = email, so an address can be claimed
  either way; both lookups compare case-insensitively."
  [db email except-id]
  (some (fn [u] (and u (not= (str (:id u)) (str except-id))))
        [(db/get-user-by-email db {:email email})
         (db/get-user-by-username db {:username email})]))

(defn check-current-password!
  "Re-authentication before a change that could hand the account to someone
  else. Throws :invalid-password unless `password` matches `user`'s.

  Accounts created by an org invite or an admin magic link have a random
  password their owner never saw; they set one via password reset first, which
  goes through the current inbox and so proves the same thing."
  [user password]
  (when-not (and (some? (:password user))
                 (some? password)
                 (hashers/check password (:password user)))
    (throw (ex-info "Wrong password" {:type :invalid-password}))))

(defn request-email-change!
  "Email change, step 1: mail a confirmation link to `new-email`. Nothing
  changes yet; the link carries a signed email-change token (lipas.backend.jwt)
  and the change happens in `confirm-email-change!`.

  `actor` is who asked: the user, or the admin (also an impersonating one).
  `admin?` changes the wording and how a taken address is reported. An admin
  gets 409 :email-conflict, since they can list every account anyway. A user
  gets the same 200 either way, and the address's owner gets a note instead,
  so self-service can't be used to find out which addresses have accounts."
  [db emailer {:keys [user new-email confirm-url lang actor admin?]}]
  (let [lang (keyword (or lang "fi"))]
    (when (= (str/lower-case new-email) (str/lower-case (:email user)))
      (throw (ex-info "The new address is the current one" {:type :same-email})))
    (if (address-taken? db new-email (:id user))
      (if admin?
        (throw (ex-info "Email is already in use!" {:type :email-conflict}))
        (do
          (email/send-email-change-in-use-email! emailer new-email lang)
          (log/infof "Email change requested to an address that already has an account")))
      (let [token (jwt/create-email-change-token {:account-id (str (:id user))
                                                  :old-email  (:email user)
                                                  :new-email  new-email
                                                  :by         (str (:id actor))
                                                  :lang       (name lang)})]
        (email/send-email-change-link-email!
          emailer new-email lang
          {:link        (str confirm-url "?token=" token)
           :valid-hours (quot jwt/email-change-valid-seconds 3600)
           :admin?      admin?})
        ;; Ids only, no addresses: history outlives GDPR removal (see the
        ;; scrub-impersonation-emails-from-history migration).
        (add-user-event! db user "email-change-requested" {:by (str (:id actor))})))
    {:status "OK"}))

(defn confirm-email-change!
  "Email change, step 2: apply the change the emailed link confirms.

  The token names the account and the address it had when the change was
  requested. The account must still have that address, which makes a link
  single-use and lets a newer request supersede an older one without storing
  anything. In one transaction:
  - move the email, and the username too when it equalled the old address
    (invite accounts), so the old address stops working as a login name;
  - record `email_verified_via = 'change'`;
  - revoke every token. Sessions carry the old email, and links already sent
    to the old inbox (7-day magic links, reset links) must die with it.
  Afterwards, the old address is told where the account went (masked)."
  [db emailer token]
  (let [{:keys [account-id old-email new-email by lang] :as claims}
        (jwt/unsign-email-change-token token)
        invalid! #(throw (ex-info "Invalid, expired or already used email change link"
                                  {:type :invalid-email-change-token}))]
    (when-not claims (invalid!))
    (let [user (jdbc/with-db-transaction [tx db]
                 (let [user (db/get-user-by-id tx {:id account-id})]
                   (when-not (and user
                                  (= "active" (:status user))
                                  (= (str/lower-case (str (:email user)))
                                     (str/lower-case (str old-email))))
                     (invalid!))
                   (when (address-taken? tx new-email (:id user))
                     (throw (ex-info "Email is already in use!" {:type :email-conflict})))
                   ;; The UPDATE re-checks the old address itself, so of two
                   ;; links confirmed concurrently (both read the old address
                   ;; above) only one can apply; the other matches no row.
                   (when-not (= 1 (db/change-user-email! tx {:id        (:id user)
                                                             :old-email old-email
                                                             :email     new-email
                                                             :username  (if (= (str/lower-case (str (:username user)))
                                                                               (str/lower-case (str old-email)))
                                                                          new-email
                                                                          (:username user))}))
                     (invalid!))
                   (revocation/revoke! tx user)
                   (add-user-event! tx user "email-changed" {:by by})
                   user))]
      (email/send-email-changed-notice! emailer (:email user) (keyword (or lang "fi"))
                                        {:masked-email (mask-email new-email)})
      {:status "OK"})))

(defn publish-users-drafts! [db {:keys [id] :as user}]
  (let [drafts (->> (db/get-users-drafts db user)
                    (filter (fn [draft]
                              (roles/check-privilege user (roles/site-roles-context draft) :site/create-edit))))]
    (log/info "Publishing" (count drafts) "drafts from user" id)
    (doseq [draft drafts]
      (db/upsert-sports-site! db user (assoc draft :status "active")))))

(defn get-user [db identifier]
  (or (db/get-user-by-email db {:email identifier})
      (db/get-user-by-username db {:username identifier})
      (db/get-user-by-id db {:id identifier})))

(defn get-user! [db identifier]
  (if-let [user (get-user db identifier)]
    user
    (throw (ex-info "User not found."
                    {:type :user-not-found}))))

(defn get-users [db]
  (db/get-users db))

(def magic-link-valid-seconds
  "Default life of an emailed login link: 7 days.

  Long on purpose. These links are how a user who cannot log in gets back in,
  and an org invitation can sit unread in an inbox over a holiday, so a short
  span here mostly generates \"my link doesn't work\" support traffic. Password
  reset is the exception — see `password-reset-valid-seconds`."
  (* 7 24 60 60))

(def password-reset-valid-seconds
  "Life of a password-reset link: 24h.

  Whoever holds a reset link can take the account over. Unlike a magic login or an invitation it is requested at a known
  moment by someone sitting at the keyboard, so there is no reason for it to
  outlive the day, and 7 days of exposure in a mailbox bought nothing.

  Only the reset link moved. Magic login, the permissions-updated mail and org
  invitations keep the 7 days deliberately."
  (* 24 60 60))

(defn create-magic-link
  "Builds a `url?token=<terse login token>` link and the copy figure that goes
  with it.

  `valid-seconds` defaults to `magic-link-valid-seconds` (7 days). Password
  reset doesn't use this: its link carries a password-reset token, which can't
  log anyone in (see `send-password-reset-link!`)."
  [url user & {:keys [valid-seconds]
               :or {valid-seconds magic-link-valid-seconds}}]
  (let [token (jwt/create-token user :terse? true :valid-seconds valid-seconds)]
    {:link (str url "?token=" token)
     ;; Used verbatim in the magic-login / permissions-updated / invitation
     ;; copy ("voimassa {{valid-days}} päivää"), all of which keep the 7 days.
     ;; send-reset-password-email! doesn't render it at all.
     :valid-days (quot valid-seconds (* 24 60 60))}))

(defn- send-permissions-updated-email!
  [emailer login-url {:keys [email] :as user}]
  (let [link (create-magic-link login-url user)]
    (email/send-permissions-updated-email! emailer email link)))

(defn update-user-permissions!
  [db emailer {:keys [id permissions login-url]}]
  (let [user (get-user! db id)
        old-perms (-> user :permissions)
        new-user (assoc user :permissions permissions)]
    (db/update-user-permissions! db new-user)
    ;; Roles are baked into the JWT, so every token this user already holds
    ;; carries the OLD roles until it expires (up to 6h). That is the stale-roles
    ;; half of finding M7: stripping someone's rights here did nothing for hours.
    ;; Revoke before the email below, so the magic link it carries — minted
    ;; after this point — is on the valid side of the new revocation point.
    (revocation/revoke! db user)
    (publish-users-drafts! db new-user)
    (send-permissions-updated-email! emailer login-url user)
    (add-user-event! db new-user "permissions-updated"
                     {:from old-perms :to permissions})))

(defn update-user-status!
  [db {:keys [status] :as user}]
  (let [user (db/get-user-by-id db user)
        old-status (-> user :status)
        new-user (assoc user :status status)]
    (db/update-user-status! db new-user)
    ;; Archiving an account has to end its sessions, not just stop it renewing
    ;; them (finding M7). Unconditional, including on "archived" -> "active":
    ;; reactivation has no live session to kill, and a plain revoke! is easier to
    ;; reason about than a conditional one.
    (revocation/revoke! db user)
    (add-user-event! db new-user "status-changed"
                     {:from old-status :to status})
    new-user))

(defn- password-fingerprint
  "A short digest of the account's password HASH, carried in a reset link so the
  link dies with the password it was issued for. Not reversible into anything
  useful: it is 64 bits of a SHA-256 of a bcrypt hash."
  [user]
  (-> (str (:password user)) buddy-hash/sha256 codecs/bytes->hex (subs 0 16)))

(defn send-password-reset-link!
  "Mails a password-reset link, if `email` belongs to an account.

  An unknown address is a NO-OP, not an error. Answering 404 :email-not-found
  for an unknown address and 200 for a known one made this a clean
  account-existence oracle for an unauthenticated caller. The cost is small —
  LIPAS addresses are municipal work addresses, often published on the
  municipality's own site — but it is free to close, and the caller has no
  legitimate need for the answer. See the endpoint's copy, which says \"if this
  address has an account\" rather than claiming a mail was sent."
  [db emailer {:keys [email reset-url]}]
  (if-let [user (db/get-user-by-email db {:email email})]
    (let [token (jwt/create-password-reset-token
                  {:account-id           (str (:id user))
                   :email                (:email user)
                   :password-fingerprint (password-fingerprint user)}
                  password-reset-valid-seconds)]
      (email/send-reset-password-email! emailer email {:link (str reset-url "?token=" token)})
      (add-user-event! db user "password-reset-link-sent"))
    (log/infof "Password reset requested for an address with no account")))

(defn send-magic-link! [db emailer {:keys [user login-url variant]}]
  (let [email (-> user :email)
        magic-link (create-magic-link login-url user)]
    (email/send-magic-login-email! emailer email variant magic-link)
    (add-user-event! db user "magic-link-sent")))

(defn reset-password! [db user password]
  (db/reset-user-password! db (assoc user :password
                                     (hashers/encrypt password)))
  ;; A password change must end the sessions the old password could have leaked
  ;; into — otherwise a stolen token outlives the reset by up to 6h and the reset
  ;; achieves nothing against the case it exists for.
  ;;
  ;; The caller holds a password-reset token, not a session, so revoking can't
  ;; bounce it mid-flow; the frontend navigates to the login page next (see
  ;; lipas.ui.forgot-password.events/reset-success).
  ;;
  ;; Ordering: after the password write, so a failed write leaves nothing
  ;; revoked, and before the event log, which is not authenticated.
  (revocation/revoke! db user)
  (add-user-event! db user "password-reset"))

(defn reset-password-with-token!
  "Sets a new password from an emailed reset link. The link's token is the only
  credential accepted: a session can't change the password, or a stolen 6h token
  would become permanent ownership of the account (set a password, which also
  logs the owner out). Signed-in users change their password through the same
  link, mailed to their own address.

  The token names the account's address and password at issue time; both must
  still match. So a link is single-use (the reset changes the password), an
  older link dies when a newer one is used, and an email change voids links
  sent to the old inbox."
  [db token password]
  (let [{:keys [account-id email] fingerprint :password-fingerprint :as claims}
        (jwt/unsign-password-reset-token token)
        user (when claims (db/get-user-by-id db {:id account-id}))]
    (when-not (and user
                   (= "active" (:status user))
                   (= (str/lower-case (str (:email user))) (str/lower-case (str email)))
                   (= (password-fingerprint user) fingerprint))
      (throw (ex-info "Invalid, expired or already used password reset link"
                      {:type :invalid-password-reset-token})))
    (reset-password! db user password)))

(def impersonation-token-valid-seconds 3600)

(defn impersonate!
  "Mints a login session for the user identified by `target-id` on behalf
  of `admin` (the request identity). The returned body has the same shape
  as refresh-login, plus an :impersonator key that is also baked into the
  token as a claim for audit purposes.

  Refuses self-impersonation and targets that hold user management
  privileges. Records audit events on both users' histories."
  [db admin target-id]
  (let [target (get-user! db target-id)
        target-conformed (update-in target [:permissions :roles] roles/conform-roles)
        impersonator (select-keys admin [:id :email])]
    (when (or (= (str (:id admin)) (str (:id target)))
              (roles/check-privilege target-conformed nil :users/manage)
              (roles/check-privilege target-conformed nil :users/impersonate))
      (throw (ex-info "Impersonation not allowed for this user"
                      {:type :impersonation-not-allowed})))
    (log/info "Impersonation started:" (:id admin) "->" (:id target))
    ;; Ids only, no emails: each event lands in the OTHER party's history
    ;; row, where GDPR removal (which only anonymizes the removed account's
    ;; own row) could never scrub an embedded address. The id resolves to
    ;; the — possibly since-anonymized — account when actually needed.
    (add-user-event! db target "impersonation-started"
                     {:impersonator-id (str (:id admin))})
    (add-user-event! db admin "impersonated-user"
                     {:target-id (str (:id target))})
    ;; Same projection login and refresh apply (org/enrich-org-roles): org
    ;; membership confers NO stored role, so a token minted from the raw
    ;; account silently lacks :org/member and :org/manage. An impersonated org
    ;; member would read as belonging to no organization at all — org endpoints
    ;; 403, and the org UI does not render.
    (let [target (org/enrich-org-roles db target)]
      (merge (dissoc target :password)
             {:token (jwt/create-token target
                                       :valid-seconds impersonation-token-valid-seconds
                                       :extra-claims {:impersonator impersonator})
              :impersonator impersonator}))))

;;; Reminders ;;;

(defn get-users-pending-reminders! [db {:keys [id]}]
  (db/get-users-pending-reminders db id))

(defn add-reminder! [db user m]
  (let [m (assoc m :status "pending" :account-id (:id user))]
    (db/add-reminder! db m)))

(defn update-reminder-status! [db user {:keys [id] :as params}]
  (let [exists (->> user
                    (get-users-pending-reminders! db)
                    (map :id)
                    (some #{id}))]

    (when-not exists
      (throw (ex-info "Reminder not found" {:type :reminder-not-found})))

    (db/update-reminder-status! db params)
    {:status "OK"}))

(defn update-user-data!
  [db user user-data]
  (db/update-user-data! db (assoc user :user-data user-data))
  user-data)

(defn gdpr-remove-user!
  "Removes personal data associated with the user and archives the user."
  [db user]
  (jdbc/with-db-transaction [tx db]
    (let [username (str "gdpr_removed_" (java.util.UUID/randomUUID))
          email (str username "@lipas.fi")]
      (db/update-user-username! tx (assoc user :username username))
      (db/update-user-email! tx (assoc user :email email))
      ;; :email and :username are baked into the token payload and both just
      ;; changed, so tokens holding the removed identity must stop working
      ;; immediately. update-user-status! below revokes too; this one is here
      ;; because the reason is different and must survive the archive step being
      ;; moved or dropped.
      (revocation/revoke! tx user)
      (update-user-data! tx user {})
      (add-user-event! tx user "GDPR removal")
      (update-user-status! tx (assoc user :status "archived"))))
  {:status "OK"})

(def non-activity-events
  "History events that are not the account owner's own doing and must not
  postpone GDPR removal. impersonation-started is written by an admin onto
  the dormant target's history; without this exclusion impersonating an
  account would reset its 5-year inactivity clock. impersonated-user sits
  on the admin's own account but always co-occurs with the admin's login
  event, so excluding it too loses nothing and keeps the rule simple:
  impersonation never counts as activity."
  #{"impersonation-started" "impersonated-user"})

(defn gdpr-remove?
  "User data is removed if the user has been inactive for > 5 years.
  Fails closed: an account with no created-at (the column is nullable,
  legacy rows may lack it) is never eligible."
  [now {:keys [created-at history] :as user}]
  (boolean
    (and created-at
         (not (str/ends-with? (:email user) "@lipas.fi"))
         (let [created-at+5y (-> (.toInstant created-at)
                                 (.atZone (java.time.ZoneId/of "UTC"))
                                 (.plus 5 java.time.temporal.ChronoUnit/YEARS)
                                 (.toInstant))]
           (.isAfter now created-at+5y))
         (let [activity-dates (->> history :events
                                   (remove (comp non-activity-events :event))
                                   (map :event-date))]
           ;; An activity event with no date is unprovable inactivity - fail
           ;; closed, consistent with unparseable dates (which throw and get
           ;; the user skipped at the batch level).
           (and (every? some? activity-dates)
                (let [last-event (first (sort utils/reverse-cmp activity-dates))]
                  (or (nil? last-event)
                      (let [last-event+5y (-> (java.time.Instant/parse last-event)
                                              (.atZone (java.time.ZoneId/of "UTC"))
                                              (.plus 5 java.time.temporal.ChronoUnit/YEARS)
                                              (.toInstant))]
                        (.isAfter now last-event+5y)))))))))

(def gdpr-removals-default-limit
  "Max removals in one process-gdpr-removals! run. GDPR removal is
  irreversible, so a bug in the eligibility predicate must not be able to
  anonymize the whole user base in one sweep; the nightly job drains a
  legitimate backlog within days."
  50)

(defn process-gdpr-removals!
  "Anonymize every user gdpr-remove? deems inactive, at most `limit` per run.

  This is a bulk-destructive operation, so it is deliberately fenced in:
  - an eligibility check that throws (legacy rows with odd data) skips that
    user, never removes it
  - at most `limit` users are removed per run
  - :dry-run? true writes nothing and only reports what a live run would do
  - a failed removal doesn't stop the batch, but the batch then throws at
    the end so the job system retries / dead-letters it visibly; users
    already removed are excluded from the rerun by gdpr-remove? itself
    (their email becomes @lipas.fi)

  Returns {:eligible :batch :removed :failed :check-errors :dry-run?}."
  [db & [{:keys [limit dry-run?] :or {limit gdpr-removals-default-limit}}]]
  (let [now (java.time.Instant/now)
        checked (mapv (fn [user]
                        (try
                          {:user user :eligible? (gdpr-remove? now user)}
                          (catch Exception ex
                            (log/warn ex "GDPR eligibility check failed - skipping user"
                                      {:user-id (:id user)})
                            {:user user :error? true})))
                      (get-users db))
        eligible (into [] (comp (filter :eligible?) (map :user)) checked)
        batch (into [] (take limit) eligible)
        summary {:eligible (count eligible)
                 :batch (count batch)
                 :check-errors (count (filter :error? checked))
                 :dry-run? (boolean dry-run?)}]
    (log/info "GDPR removal batch starting" (assoc summary :limit limit))
    (let [result (reduce
                   (fn [acc user]
                     (if dry-run?
                       (do (log/info "GDPR dry-run - would remove user" {:user-id (:id user)})
                           acc)
                       (try
                         (log/info "GDPR removing user" {:user-id (:id user)})
                         (gdpr-remove-user! db user)
                         (update acc :removed inc)
                         (catch Exception ex
                           (log/error ex "GDPR removal failed" {:user-id (:id user)})
                           (update acc :failed inc)))))
                   (assoc summary :removed 0 :failed 0)
                   batch)]
      (log/info "GDPR removal batch done" result)
      (when (pos? (:failed result))
        (throw (ex-info "GDPR removal batch had failures" result)))
      result)))

;;; Sports-sites ;;;

(defn- deref-fids
  [sports-site route]
  (let [fids (-> route :fids set)
        geoms (when (seq fids)
                {:type "FeatureCollection"
                 :features (->> (get-in sports-site [:location :geometries :features])
                                (filterv #(contains? fids (:id %))))})]
    (if geoms
      (assoc route :geometries geoms)
      route)))

(defn enrich-activities
  [sports-site]
  (if (:activities sports-site)
    (update sports-site :activities
            (fn [activities]
              (reduce-kv (fn [m k _v]
                           (if (and (get-in m [k :routes])
                                    (get-in sports-site [:activities k :routes]))
                             (update-in m [k :routes] (fn [routes]
                                                        (mapv #(deref-fids sports-site %) routes)))
                             m))
                         activities
                         activities)))
    sports-site))

(defn get-sports-site
  ([db lipas-id] (get-sports-site db lipas-id :none))
  ([db lipas-id locale]
   (let [m (-> (db/get-sports-site db lipas-id)
               (enrich-activities))]
     (cond
       (#{:fi :en :se} locale) (i18n/localize locale m)
       (#{:all} locale) (i18n/localize2 [:fi :se :en] m)
       :else m))))

(defn get-sports-site2
  ([search lipas-id] (get-sports-site2 search lipas-id :none))
  ([{:keys [client indices]} lipas-id locale]
   (let [idx (get-in indices [:sports-site :search])
         doc (try
               (search/fetch-document client idx lipas-id)
               (catch Exception ex
                 (if (= 404 (-> ex ex-data :status))
                   nil
                   (throw ex))))
         m (some-> doc
                   (get-in [:body :_source])
                   (enrich-activities))]
     (cond
       (nil? m) m
       (#{:fi :en :se} locale) (i18n/localize locale m)
       (#{:all} locale) (i18n/localize2 [:fi :se :en] m)
       :else m))))

(defn- new? [sports-site]
  (nil? (:lipas-id sports-site)))

;; Map-level keys stripped before comparing revisions to decide whether a save
;; is an "images-only" change. :event-date is always bumped per save.
;; :search-meta can leak into the persisted document via UI round-trips (known
;; issue) but gets recomputed on every save, so differences there don't
;; reflect user intent. :author-id and :doc-status live on Clojure metadata,
;; not the map, so they're irrelevant to = and not listed here.
(def ^:private revision-noise-keys
  #{:event-date :search-meta})

(defn- images-only-diff?
  "True when the incoming sports-site differs from the persisted one only in
  the :images field. New sites (no persisted revision) are never considered
  images-only."
  [new-site current-site]
  (boolean
    (when current-site
      (let [strip (fn [m] (apply dissoc m revision-noise-keys))
            a (strip new-site)
            b (strip current-site)]
        (= (dissoc a :images) (dissoc b :images))))))

(defn- check-permissions! [db user sports-site draft?]
  (when-not draft?
    (let [ctx (roles/site-roles-context sports-site)
          new-site? (new? sports-site)
          current (when-not new-site?
                    (not-empty (db/get-sports-site db (:lipas-id sports-site))))
          ;; Save endpoint gate: a general editor (:site/create-edit) OR an
          ;; aspect-specific editor (:site/save-api — activities/floorball/itrs)
          ;; may persist a change. The OR lets general editors carry just
          ;; create-edit (no redundant save-api); see lipas.roles/basic.
          can-save? (or (roles/check-privilege user ctx :site/save-api)
                        (roles/check-privilege user ctx :site/create-edit))
          can-edit-images? (roles/check-privilege user ctx :site/edit-images)
          images-changed? (if new-site?
                            (boolean (seq (:images sports-site)))
                            (not= (:images sports-site) (:images current)))
          no-permission! #(throw (ex-info "User doesn't have enough permissions!"
                                          {:type :no-permission}))]
      ;; Changing :images always requires the dedicated privilege, regardless
      ;; of other save rights. :site/save-api / :site/create-edit alone is not
      ;; enough; this keeps the image-links pilot scoped to explicitly assigned
      ;; roles.
      (when (and images-changed? (not can-edit-images?))
        (no-permission!))
      (when-not new-site?
        (if (images-only-diff? sports-site current)
          (when-not (or can-save? can-edit-images?)
            (no-permission!))
          (when-not can-save?
            (no-permission!)))))))

;; Moved to lipas.data.owners so the FE form can derive the same locked :owner
;; when an org is selected as a site's owner. Aliased here for existing callers.
(def org-type->owner owners/org-type->owner)

(defn check-owner-lock!
  "When a site is org-owned, its :owner enum is locked to the value implied by
  the owning org's :type. Throws :owner-locked if the site's :owner diverges.
  No-op for non-org-owned (legacy) sites — zero cost on the common path."
  [db {:keys [owner owner-org-id] :as _sports-site}]
  (when owner-org-id
    (when-let [expected (some-> (org/get-org db owner-org-id) :type org-type->owner)]
      (when (and owner (not= owner expected))
        (throw (ex-info (str "Site :owner is locked to '" expected
                             "' because the site is owned by an organization of type")
                        {:type :owner-locked :expected expected :got owner
                         :owner-org-id (str owner-org-id)}))))))

;;; --- Ownership & edit-grant authorization (business rules) ------------------
;;; Single source of truth for WHO may change a site's `:owner-org-id` and
;;; `:edit-grants`. These two fields are security-sensitive (they decide cross-org
;;; edit access), yet they ride on the same document as ordinary content, so the
;;; generic save endpoint could otherwise be used to grant oneself access. Pure
;;; predicates over the acting user and the site's CURRENT (stored) ownership —
;;; never the submitted body. Consulted by both the save path
;;; (`upsert-sports-site!`) and the dedicated grant/revoke endpoints, so the rule
;;; lives in exactly one place (unit-tested in business-logic-test).

(defn lipas-admin?
  "True if the user holds the global :users/manage privilege (LIPAS admin)."
  [user]
  (roles/check-privilege user {} :users/manage))

(defn owns-site-org?
  "True if the user is an admin (:org/manage) of the org `owner-org-id` — i.e. an
  admin of the org that owns the site."
  [user owner-org-id]
  (boolean
    (and owner-org-id
         (roles/check-privilege user {:org-id #{(str owner-org-id)}} :org/manage))))

(defn ownership-change-authorized?
  "May `user` move a site's owner-org from `prev` to `next`?
   - unchanged          → always ok (no-op)
   - creating a site    → may claim an org they can `:site/create-edit` on (or none)
   - release (next nil) → LIPAS admin or an admin of the owning org — shedding
                          authority is self-service, gaining it is not
   - existing site change → LIPAS admin only; everyone else uses the take-over flow."
  [user creating? prev next]
  (cond
    (= (some-> prev str) (some-> next str)) true
    creating? (or (nil? next)
                  (roles/check-privilege user {:org-id #{(str next)}} :site/create-edit))
    (nil? next) (or (lipas-admin? user)
                    (owns-site-org? user prev))
    :else (lipas-admin? user)))

(defn edit-grant-change-authorized?
  "May `user` change a site's `:edit-grants`? Only a LIPAS admin or an admin of
  the org that owns the site (`owner-org-id`)."
  [user owner-org-id]
  (or (lipas-admin? user)
      (owns-site-org? user owner-org-id)))

(defn- check-sports-site-exists! [db lipas-id]
  (when (empty? (db/get-sports-site db lipas-id))
    (throw (ex-info "Sports site not found"
                    {:type :sports-site-not-found
                     :lipas-id lipas-id}))))

(defn upsert-sports-site!*
  "Should be used only when data is from trusted sources (migrations
  etc.). Doesn't check users permissions or if lipas-id exists."
  ([db user sports-site]
   (upsert-sports-site!* db user sports-site false))
  ([db user sports-site draft?]
   (db/upsert-sports-site! db user sports-site draft?)))

(defn ensure-permission!
  "Checks if user has access to sports-site and if not explicit access
  is added to users permissions.

  Motivation is to ensures that user who creates the sports-site has
  permission to it."
  [db user {:keys [lipas-id status] :as sports-site}]
  (let [regular-permission (roles/check-privilege user (roles/site-roles-context sports-site) :site/create-edit)
        is-planning (= "planning" status)
        planning-permission (and is-planning (roles/check-privilege user {} :analysis-tool/use))]
    (when (and (not regular-permission)
               (not planning-permission))
      (let [user (update-in user [:permissions :roles]
                            (fnil conj [])
                            {:role :site-manager
                             :lipas-id #{lipas-id}})]
        (db/update-user-permissions! db user)))))

(defn- check-decommission-year
  "`doc` (a site or a LOI) with :decommission-year only where it belongs.

  A permanent closure must say which year the site was closed: 400 without
  it. Any other status has no closure year, so a reactivated site drops it."
  [doc]
  (if (= db/closed-status (:status doc))
    (if (some? (:decommission-year doc))
      doc
      (throw (ex-info "A permanent closure (out-of-service-permanently) requires :decommission-year"
                      {:type :decommission-year-required})))
    (dissoc doc :decommission-year)))

(defn upsert-sports-site!
  ([db user sports-site]
   (upsert-sports-site! db user sports-site false))
  ([db user sports-site draft?]
   (let [lipas-id  (:lipas-id sports-site)
         ;; Authoritative current state. nil ⇒ no such revision (a create, or an
         ;; edit of a not-yet-existing id — the latter 404s after authz below).
         stored    (when lipas-id (not-empty (get-sports-site db lipas-id)))
         creating? (nil? stored)
         ;; The server owns :owner-org-id / :edit-grants: when the submitted
         ;; body OMITS the key entirely (clients that don't round-trip them —
         ;; integrations, GET-modify-POST scripts), carry the stored value
         ;; forward instead of treating absence as removal. An explicit nil
         ;; (key present) is a genuine removal attempt and is authorized below.
         sports-site (if stored
                       (merge (select-keys stored [:owner-org-id :edit-grants])
                              sports-site)
                       sports-site)
         ;; The PTV audit is not part of the document (see
         ;; lipas.backend.ptv.audit): drop whatever the client sent back.
         sports-site (sports-site-db/strip-audit sports-site)]
     ;; 1. Content-edit permission. For an existing site the privilege must hold
     ;;    for BOTH the stored revision (a scoped editor can't touch sites
     ;;    outside their scope, and org-owned-site editors keep edit rights via
     ;;    the stored :owner-org-id even when the body changes content) AND the
     ;;    submitted document (the editor can't relocate/retype a site out of —
     ;;    or into — a scope they don't hold). Note the body is checked AFTER
     ;;    the carry-forward above, so injected :owner-org-id/:edit-grants can't
     ;;    grant access (any change to them is separately authorized in step 2).
     ;;    For a create (no stored revision) the body alone is checked,
     ;;    preserving the legacy permission check (and its 403-before-404
     ;;    ordering) for a posted-but-missing lipas-id. `db` is threaded so the
     ;;    image-links gate can diff :images against the stored revision.
     (check-permissions! db user (or stored sports-site) draft?)
     (when stored
       (check-permissions! db user sports-site draft?))
     ;; 2. Ownership & edit-grant invariants: a body that changes either
     ;;    security-sensitive field must be authorized to do so (business rule).
     (let [prev-owner  (:owner-org-id stored)
           next-owner  (:owner-org-id sports-site)
           prev-grants (set (map str (:edit-grants stored)))
           next-grants (set (map str (:edit-grants sports-site)))]
       (when-not (ownership-change-authorized? user creating? prev-owner next-owner)
         (throw (ex-info "Not authorized to change site ownership"
                         {:type :no-permission :reason :ownership-change
                          :prev-owner-org-id (some-> prev-owner str)
                          :next-owner-org-id (some-> next-owner str)})))
       (when (and (not= prev-grants next-grants)
                  (not (edit-grant-change-authorized? user prev-owner)))
         (throw (ex-info "Not authorized to change site edit-grants"
                         {:type :no-permission :reason :edit-grant-change}))))
     ;; 3. An edit (lipas-id given) of a site that doesn't exist ⇒ 404 — after
     ;;    authz, matching the pre-existing ordering.
     (when (and lipas-id creating?)
       (check-sports-site-exists! db lipas-id))
     (check-owner-lock! db sports-site)
     ;; After authorization, so an unauthorized save gets its 403 first.
     (let [resp (upsert-sports-site!* db user (check-decommission-year sports-site) draft?)]
       (when creating?
         (ensure-permission! db user resp))
       resp))))

(declare index! index-context)

(defn- set-site-edit-grants!
  "Append a site revision setting :edit-grants to `grants`, acting on behalf of
  `acting-org-id`, and reindex. Trusted path — the caller authorizes (owner-org
  admin only)."
  [db search user lipas-id grants acting-org-id]
  (let [site    (get-sports-site db lipas-id)
        updated (assoc site
                       ;; fresh timestamp — reusing the stored :event-date would
                       ;; collide with the previous revision (FE keys history by
                       ;; event-date) and misdate the grant in the event log
                       :event-date (utils/timestamp)
                       :edit-grants (vec (distinct (map str grants)))
                       :acting-org-id (some-> acting-org-id str))
        resp    (upsert-sports-site!* db user updated)]
    (index! search resp false (index-context db))
    resp))

(defn- check-edit-grant-authorized!
  "Authorize a grant/revoke against the site's CURRENT owner (business rule):
  only a LIPAS admin or an admin of the owning org may change edit-grants."
  [user site]
  (when-not (edit-grant-change-authorized? user (:owner-org-id site))
    (throw (ex-info "Not authorized to change edit access on this site"
                    {:type :no-permission :reason :edit-grant-change
                     :lipas-id (:lipas-id site)}))))

(defn- get-existing-site!
  "Current revision of `lipas-id`, or throw :site-not-found (404). Guards the
  grant/revoke paths from upserting a fragment revision for an unknown id
  (which would allocate a fresh lipas-id from the sequence and blow up on a
  NOT NULL constraint)."
  [db lipas-id]
  (or (not-empty (get-sports-site db lipas-id))
      (throw (ex-info "Site not found"
                      {:type :site-not-found :lipas-id lipas-id}))))

(defn grant-site-edit!
  "Grant another org edit access to a site (cross-org collaboration). Only the
  owning org's admin (or a LIPAS admin) may grant — enforced here, not in the
  route, so every caller goes through the same rule."
  [db search user lipas-id grantee-org-id acting-org-id]
  (let [site   (get-existing-site! db lipas-id)
        _      (check-edit-grant-authorized! user site)
        grants (conj (set (map str (:edit-grants site))) (str grantee-org-id))]
    (set-site-edit-grants! db search user lipas-id grants acting-org-id)))

(defn revoke-site-edit!
  "Revoke an org's edit access to a site. Same authority as granting."
  [db search user lipas-id grantee-org-id acting-org-id]
  (let [site   (get-existing-site! db lipas-id)
        _      (check-edit-grant-authorized! user site)
        grants (disj (set (map str (:edit-grants site))) (str grantee-org-id))]
    (set-site-edit-grants! db search user lipas-id grants acting-org-id)))

(defn email-registered?
  "True iff an account exists for `email`. Returns ONLY a boolean — never the
  account — so it can back the invite-form existence check without exposing user
  data (GDPR). Reachable only through the org-scoped invite flow, never openly."
  [db email]
  (boolean (db/get-user-by-email db {:email email})))

(defn invite-org-member!
  "Org-admin invite (separate from the lipas-admin user-management plane). The
  assignment is hard-validated against the org's catalog BEFORE any side effect.
  If the email has no account, one is created (active, random password, name
  guessed from a firstname.lastname@ address) and the invitee is emailed a
  magic login link. The member is added to the org document with the
  (catalog-bounded) assignment. Never touches account.permissions.roles.
  Returns {:user-id .. :new-account? bool}."
  [db emailer org-id {:keys [email] :as assignment} author-id login-url]
  (let [org (org/get-org db org-id)]
    ;; Ceiling check first — reject out-of-catalog assignments before creating
    ;; anything (the structural guarantee is in derive-org-roles; this is early UX).
    (org/validate-assignment! org assignment)
    (let [existing (db/get-user-by-email db {:email email})]
      ;; An invite must never silently REPLACE an existing member's roles (the
      ;; form defaults to [], so a re-invite would demote e.g. an org-admin to a
      ;; plain member). Reject; role changes go through set-member-roles!.
      (when (and existing
                 (some #(= (str (:id existing)) (str (:user-id %))) (:members org)))
        (throw (ex-info "User is already a member of this organization"
                        {:type   :already-member
                         :email  email
                         :org-id (str org-id)})))
      (let [new?     (nil? existing)
            ;; Guess a name so the new account isn't nameless ("??" avatar);
            ;; nil for addresses that aren't firstname.lastname@.
            _        (when new? (add-user! db {:email     email
                                               :username  email
                                               :user-data (or (utils/guess-names-from-email email) {})}))
            user     (or existing (db/get-user-by-email db {:email email}))
            org-name (:name org)]
        (org/add-member! db org-id (:id user) assignment author-id)
        ;; Both cases get an email: new accounts a magic login link to set a password;
        ;; existing accounts a plain "you've been added to org X" notification. The
        ;; membership is already committed, so a delivery failure must NOT fail the
        ;; whole operation (which would leave a member added but report an error).
        ;; Report delivery status instead; a new account without its link can still
        ;; reset its password / be re-invited.
        (let [email-sent?
              (try
                (let [magic (create-magic-link login-url user)]
                  (if new?
                    (email/send-org-invitation-email!
                      emailer email (assoc magic :org-name org-name))
                    ;; Existing accounts also get a magic link (one-click login that
                    ;; lands them already authenticated, with the fresh token carrying
                    ;; the new org role) — mirrors send-permissions-updated-email!.
                    (email/send-org-added-email!
                      emailer email (assoc magic :org-name org-name))))
                true
                (catch Exception e
                  (log/error e "Failed to send org-invitation email"
                             {:email email :org-id (str org-id) :new-account? new?})
                  false))]
          {:user-id (str (:id user)) :new-account? new? :email-sent? email-sent?})))))

(defn get-sports-sites-by-type-code
  ([db type-code]
   (get-sports-sites-by-type-code db type-code {}))
  ([db type-code {:keys [locale] :as opts}]
   (let [data (->> (db/get-sports-sites-by-type-code db type-code opts)
                   (map enrich-activities))]
     (cond
       (#{:fi :en :se} locale) (map (partial i18n/localize locale) data)
       (#{:all} locale) (map (partial i18n/localize2 [:fi :se :en]) data)
       :else data))))

(defn get-sports-site-history [db lipas-id]
  (->> (db/get-sports-site-history db lipas-id)
       (map (fn [sports-site]
              (let [metadata (meta sports-site)]
                (-> sports-site
                    (assoc :author (:author-id metadata))
                    (assoc :doc-status (:doc-status metadata))))))))

(defn get-full-sports-site-history [db lipas-id]
  (->> (db/get-full-sports-site-history db lipas-id)
       (map (fn [sports-site]
              (let [metadata (meta sports-site)]
                (-> sports-site
                    (assoc :revision-id (:id metadata))
                    (assoc :revision-created-at (:created-at metadata))
                    (assoc :author (:author-id metadata))
                    (assoc :doc-status (:doc-status metadata))))))))

;; ES doesn't support indexing FeatureCollections
;; NOTE: feature-coll->geom-coll moved to lipas.backend.geom-utils to avoid circular dependency

(defn feature-type
  [sports-site]
  (-> sports-site :location :geometries :features first :geometry :type))

;; Elasticsearch doesn't like Polygons with consequent duplicate
;; coordinates or self-intersecting polygons so we fix them here.
;; Multimethod was added because there probably will be similar issues
;; with LineStrings once we find them out.
(defmulti fix-geoms feature-type)
(defmethod fix-geoms :default [sports-site] sports-site)
(defmethod fix-geoms "Polygon" [sports-site]
  (let [fixed (update-in sports-site [:location :geometries]
                         (comp gis/repair-self-intersecting-polygon
                               gis/drop-degenerate-polygons
                               gis/dedupe-polygon-coords))]
    (when (empty? (get-in fixed [:location :geometries :features]))
      (throw (ex-info (str "No polygon of lipas-id " (:lipas-id sports-site)
                           " encloses any area, so it can't be indexed")
                      {:lipas-id (:lipas-id sports-site)})))
    fixed))

(defn compute-renovations
  "Materializes :renovations from legacy :renovation-years entries. For
  each year in :renovation-years not already covered by a :renovations
  entry (any type), synthesizes {:year y :type \"major-renovation\"}.
  Lets legacy data appear in the structured renovations UI without a
  one-off DB migration."
  [sports-site]
  (let [covered-years (->> (:renovations sports-site) (map :year) set)
        synthesized (->> (:renovation-years sports-site)
                         (remove covered-years)
                         (map (fn [y] {:year y :type "major-renovation"})))
        merged (->> (concat (:renovations sports-site) synthesized)
                    (sort-by :year)
                    vec)]
    (cond-> sports-site
      (seq merged)
      (assoc :renovations merged))))

(defn compute-renovation-years
  "Computes :renovation-years by merging existing values with years from
  \"major-renovation\" entries in :renovations. Used for backwards
  compatibility so that old API consumers still see renovation years
  derived from the new structured renovations data. Pairs with
  compute-renovations as the inverse direction."
  [sports-site]
  (let [major-renovation-years (->> (:renovations sports-site)
                                    (filter #(= "major-renovation" (:type %)))
                                    (map :year))
        computed (->> (concat (:renovation-years sports-site)
                              major-renovation-years)
                      distinct
                      sort
                      vec)]
    (cond-> sports-site
      (seq computed)
      (assoc :renovation-years computed))))

(defn org-names
  "org-id (string) → org name for every org. Used to denormalize the owner
  org's name into :search-meta on (re)index so anonymous/non-member viewers
  see a name instead of a raw UUID (F15). One small query (org counts are
  tens); bulk index paths resolve this once per batch."
  [db]
  (into {} (map (juxt (comp str :id) :name)) (org/all-orgs db)))

(defn index-context
  "Data denormalized into every indexed site document, resolved once per
   (re)index batch — see `enrich*`. Pass it whenever a db handle is in
   scope; without it the doc lacks the owner org's name (UUID shown until
   the next full reindex)."
  [db]
  {:org-name-by-id (org-names db)})

(defn enrich*
  "Enriches sports-site map with :search-meta key where we add data that
  is useful for searching. `ctx` (see `index-context`) carries the owner
  org names, resolved into :search-meta :owner-org-name; without it the
  indexed doc simply lacks :owner-org-name until the next full reindex.
  PTV audits are not indexed: the PTV views join them at read time (see
  lipas.backend.ptv.audit), so a legacy in-document copy is dropped here."
  ([sports-site] (enrich* sports-site nil))
  ([sports-site {:keys [org-name-by-id] :as _ctx}]
   (let [sports-site (fix-geoms sports-site)
         fcoll (-> sports-site :location :geometries)
         geom (-> fcoll :features first :geometry)
         start-coords (case (:type geom)
                        "Point" (-> geom :coordinates)
                        "LineString" (-> geom :coordinates first)
                        "Polygon" (-> geom :coordinates first first))

         center-coords (try (-> fcoll gis/centroid :coordinates)
                            (catch Exception ex
                              (log/warn ex "Failed to calc centroid for lipas-id"
                                        (:lipas-id sports-site) "fcoll" fcoll)
                              nil))

         geom2 (-> fcoll :features last :geometry)
         end-coords (case (:type geom2)
                      "Point" (-> geom2 :coordinates)
                      "LineString" (-> geom2 :coordinates last)
                      "Polygon" (-> geom2 :coordinates last last))

         city-code (-> sports-site :location :city :city-code)
         province-id (-> city-code cities :province-id)
         avi-id (-> city-code cities :avi-id)
         province (cities/provinces province-id)
         avi-area (cities/avi-areas avi-id)

         type-code (-> sports-site :type :type-code)
         main-category (-> type-code types :main-category types/main-categories)
         sub-category (-> type-code types :sub-category types/sub-categories)
         field-types (->> sports-site :fields (map :type) distinct)
         latest-audit (some-> sports-site
                              :audits
                              (->> (sort-by :audit-date utils/reverse-cmp))
                              first
                              :audit-date)
         ;; Extract activity keys for search filtering
         activity-keys (when-let [activities (:activities sports-site)]
                         (when (seq activities)
                           (vec (keys activities))))
         sports-site (-> sports-site
                         compute-renovations
                         compute-renovation-years)

         ;; org-management: a site's editor orgs = owner org + any orgs granted
         ;; edit. Indexed for the reverse/bulk direction (Q1 "facilities owned by
         ;; org X" and the :org-editor ES filter in wrap-es-query).
         owner-org-id (some-> sports-site :owner-org-id str)
         editor-org-ids (some-> (concat (some-> sports-site :owner-org-id vector)
                                        (:edit-grants sports-site))
                                (->> (map str))
                                distinct vec not-empty)

         search-meta {:name (utils/->sortable-name (:name sports-site))
                      ;; Sort keys for the free-text columns the results table
                      ;; offers. nil (→ field absent → sorts last) for values
                      ;; that only look like content: blanks, and the "-" a
                      ;; user types into a mandatory field they can't fill.
                      ;; The document keeps whatever they entered.
                      :sort {:marketing-name (utils/->sortable-text (:marketing-name sports-site))
                             :www (utils/->sortable-text (:www sports-site))
                             :email (utils/->sortable-text (:email sports-site))
                             :phone-number (utils/->sortable-text (:phone-number sports-site))
                             :address (utils/->sortable-text (-> sports-site :location :address))
                             :postal-office (utils/->sortable-text (-> sports-site :location :postal-office))}
                      :admin {:name (-> sports-site :admin admins)}
                      :owner {:name (-> sports-site :owner owners)}
                      :owner-org-id owner-org-id
                      ;; Denormalized owner org name so every viewer (incl.
                      ;; anonymous) sees a name instead of a raw UUID (F15).
                      :owner-org-name (when owner-org-id
                                        (get org-name-by-id owner-org-id))
                      :editor-org-ids editor-org-ids
                      :audits {:latest-audit-date latest-audit}
                      :location
                      {:wgs84-point start-coords
                       :wgs84-center center-coords
                       :wgs84-end end-coords
                       :geometries (feature-coll->geom-coll (gis/strip-z-fcoll fcoll))
                       :city {:name (-> city-code cities :name)}
                       ;; Ids are aggregated on by the sports stats grouping
                       :province {:id province-id :name (:name province)}
                       :avi-area {:id avi-id :name (:name avi-area)}
                       :simple-geoms (gis/simplify-safe fcoll)
                       ;; The map search picks the largest sites in view by
                       ;; this, see lipas.search-query/->largest-aggs
                       :size (try (gis/total-size fcoll)
                                  (catch Exception ex
                                    (log/warn ex "Failed to calc size for lipas-id"
                                              (:lipas-id sports-site))
                                    nil))}
                      :type
                      {:name (-> type-code types :name)
                       :tags (-> type-code types :tags)
                       :main-category {:name (:name main-category)}
                       :sub-category {:name (:name sub-category)}}
                      :fields
                      {:field-types field-types}
                      :activities activity-keys}]
     (-> sports-site
         (assoc :search-meta search-meta)
         sports-site-db/strip-audit))))

#_(defn enrich-ice-stadium [{:keys [envelope building] :as ice-stadium}]
    (let [smaterial (-> envelope :base-floor-structure)
          area-m2 (-> building :total-ice-area-m2)]
      (-> ice-stadium
          (cond->
            smaterial (assoc-in [:properties :surface-material] [smaterial])
            area-m2 (assoc-in [:properties :area-m2] area-m2))
          utils/clean
          enrich*)))

#_(defn enrich-swimming-pool [{:keys [building] :as swimming-pool}]
    (-> swimming-pool
        (assoc-in [:properties :area-m2] (-> building :total-water-area-m2))
        utils/clean
        enrich*))

(defn enrich-cycling-route
  ([sports-site] (enrich-cycling-route sports-site nil))
  ([sports-site ctx]
   (-> sports-site
       (update-in [:location :geometries] gis/sequence-features)
       (enrich* ctx))))

(defmulti enrich (fn [sports-site & _] (-> sports-site :type :type-code)))
(defmethod enrich :default [sports-site & [ctx]]
  (enrich* sports-site ctx))
(defmethod enrich 4412 [sports-site & [ctx]]
  (enrich-cycling-route sports-site ctx))
#_(defmethod enrich 2510 [sports-site] (enrich-ice-stadium sports-site))
#_(defmethod enrich 2520 [sports-site] (enrich-ice-stadium sports-site))
#_(defmethod enrich 3110 [sports-site] (enrich-swimming-pool sports-site))
#_(defmethod enrich 3130 [sports-site] (enrich-swimming-pool sports-site))

(defn index!
  "`ctx` (see `index-context`) denormalizes the owner org's name into the
  doc — pass it whenever a db handle is in scope; without it the doc is
  indexed without :owner-org-name (UUID shown until the next reindex)."
  ([search sports-site]
   (index! search sports-site false))
  ([search sports-site sync?]
   (index! search sports-site sync? nil))
  ([{:keys [indices client]} sports-site sync? ctx]
   (let [idx-name (get-in indices [:sports-site :search])
         data (enrich sports-site ctx)]
     (search/index! client idx-name :lipas-id data sync?))))

(def ^:private legacy-index-statuses
  "The V1 API carries only the sites that are open, or closed for a while."
  #{"active" "out-of-service-temporarily"})

(defn in-legacy-index?
  "True if the V1 API carries the site, by its status."
  [sports-site]
  (contains? legacy-index-statuses (:status sports-site)))

(defn ->legacy-sports-place
  "The site's document in the V1 API's index. A save and the nightly rebuild
  (`lipas.search-indexer`) must both build it here: V1's readers would
  otherwise get a site one way after a save and another the next morning."
  [sports-site]
  (-> sports-site
      compute-renovation-years
      legacy-transform/->old-lipas-sports-site
      (assoc :id (:lipas-id sports-site))
      (legacy-sports-place/format-sports-place
        :all
        legacy-locations/format-location)))

(defn delete-from-legacy-index!
  "Deletes a sports-site from the legacy Elasticsearch index.
   Used when the V1 API doesn't carry the site's status, or its document can't be built."
  [{:keys [indices client]} lipas-id]
  (let [idx-name (get-in indices [:legacy-sports-site :search])]
    (try
      (search/delete! client idx-name lipas-id)
      (catch Exception e
        ;; Log but don't fail - document might not exist
        (log/debug "Could not delete from legacy index" {:lipas-id lipas-id :error (.getMessage e)})))))

(defn index-legacy-sports-place!
  "Indexes sports-site to the legacy Elasticsearch index, which the V1 API
  reads. See `->legacy-sports-place`.

  A site whose document can't be built is logged and taken out of the index,
  as the nightly rebuild leaves it out. It doesn't fail the save, which has
  already stored the site."
  ([search sports-site]
   (index-legacy-sports-place! search sports-site false))
  ([{:keys [indices client] :as search} sports-site sync?]
   (let [idx-name (get-in indices [:legacy-sports-site :search])
         legacy-data (try
                       (->legacy-sports-place sports-site)
                       (catch Exception e
                         (log/error e "Left out of the V1 API: lipas-id" (:lipas-id sports-site))
                         nil))]
     (if legacy-data
       ;; Use :sportsPlaceId as the id-fn since the data is in legacy camelCase format
       (search/index! client idx-name :sportsPlaceId legacy-data sync?)
       (delete-from-legacy-index! search (:lipas-id sports-site))))))

(defn search
  [{:keys [indices client]} params]
  (let [idx-name (get-in indices [:sports-site :search])]
    (search/search client idx-name params)))

(defn org-sites
  "Sites an org owns (filter \"owned\") or may edit (filter \"editable\" = owned ∪
  granted). A thin ES `term` query on the indexed search-meta org fields (Q1).
  Returns flat rows for the org dashboard / card site-count badge.

  With `:count-only? true` no documents are fetched (`:size 0`) — the response
  keeps its `{:total n :sites []}` shape but costs a count, not 2000 docs
  (F18). The FE's owned-sites flow only ever consumes `:total`."
  ([search-comp org-id filter] (org-sites search-comp org-id filter nil))
  ([search-comp org-id filter {:keys [count-only?]}]
   (let [field (if (= "editable" filter)
                 "search-meta.editor-org-ids"
                 "search-meta.owner-org-id")
         params (merge {:track_total_hits true
                        :query {:bool {:filter [{:term {field (str org-id)}}]}}}
                       (if count-only?
                         {:size 0}
                         {:size 2000
                          :_source ["lipas-id" "name" "event-date"
                                    "search-meta.type.name" "search-meta.location.city.name"]}))
         resp (search search-comp params)]
     {:total (get-in resp [:body :hits :total :value])
      :sites (->> resp :body :hits :hits
                  (mapv (fn [h]
                          (let [src (:_source h)]
                            {:lipas-id   (:lipas-id src)
                             :name       (:name src)
                             :event-date (:event-date src)
                             :type-name  (get-in src [:search-meta :type :name :fi])
                             :city-name  (get-in src [:search-meta :location :city :name :fi])}))))})))

(defn org-owned-site-counts
  "Owned-site count per org, as `{org-id-str -> count}`, from one ES `terms`
  aggregation over `search-meta.owner-org-id` (single round trip for all orgs,
  independent of site count). Powers the orgs-list site-count chip. Counts are
  exact (single-shard index); `:size` covers the org-count ceiling (§11.2)."
  [search-comp]
  (let [resp (search search-comp
                     {:size 0
                      :track_total_hits false
                      :aggs {:by_org {:terms {:field "search-meta.owner-org-id"
                                              :size 1000}}}})]
    (->> (get-in resp [:body :aggregations :by_org :buckets])
         (into {} (map (juxt :key :doc_count))))))

(defn- orgs-relevant-to-site
  "Targeted org fetch for site-editors (F20): the given orgs (the site's
  owner/grantees, by id) plus every org with a non-empty role-template catalog.
  An org with no catalog cannot project site privileges to its members beyond
  the owner/grantee mechanism, so it can never appear in the answer — this
  keeps the per-request scan proportional to catalog-bearing orgs instead of
  all orgs. (Today org counts are small either way; the jsonb predicate is the
  cheap insurance, not a full index-backed solution — F20 partially addressed.)"
  [db org-ids]
  (let [ids (->> org-ids (keep utils/->uuid-safe) distinct vec)
        ;; `->` returns NULL for a missing key, so no jsonb `?` operator is
        ;; needed (it would collide with JDBC parameter markers).
        catalog-pred "(document->'role-templates' IS NOT NULL AND document->'role-templates' <> '{}'::jsonb)"
        sql (if (seq ids)
              (str "SELECT org_id, document FROM org_current WHERE org_id IN ("
                   (str/join "," (repeat (count ids) "?")) ") OR " catalog-pred)
              (str "SELECT org_id, document FROM org_current WHERE " catalog-pred))]
    (->> (next-jdbc/execute! db (into [sql] ids)
                             {:builder-fn rs/as-unqualified-kebab-maps})
         (mapv org/unmarshall))))

(defn- catalog-template-roles
  "Project the roles a hypothetical member holding catalog template
  `template-key` in `org` would get — via the exact projection the login path
  bakes into the JWT (org/derive-org-roles; not a reimplementation) — and
  conform them for roles/check-privilege."
  [org template-key]
  (let [uid "00000000-0000-0000-0000-000000000000"]
    (-> (org/derive-org-roles
          uid [(assoc org :members [{:user-id uid :roles [(name template-key)]}])])
        roles/conform-roles)))

(defn site-pii-tier
  "How much of another person's identity this viewer may see on a given site.

  The org-management PII rule (PM + LIPAS, 2026-09-07): org admins and LIPAS
  admins see full email addresses; plain org members see them masked. \"Org\"
  here means an org tied to THIS site — its owner org or an org it has granted
  edit to — which is exactly the `:org-id` set `roles/site-roles-context`
  builds, matched by the usual set-intersection.

  - `:full`   `:users/manage` (LIPAS admin), or `:org/manage` on a related org
  - `:masked` `:org/member` on a related org, or anyone who can edit the site
              themselves. \"Masked\" is per-subject, not blanket — see
              `pii-renderer`: co-members of the viewer's own org stay in full,
              because the Jäsenet tab already shows the viewer those exact
              addresses. The second clause is deliberate: a site can be
              editable through a role-template catalog or a legacy direct
              permission WITHOUT having an owner org at all (owner-org-id nil,
              no grants), and such sites do show up in the Kohteet tab. Without
              it those rows would silently lose every person entry for the very
              people maintaining them.
  - `:none`   everyone else. These endpoints are `:require-privilege nil`, so
              this covers any authenticated LIPAS user asking about any site;
              they are outside the PM rule and get the most conservative
              treatment each surface can offer."
  [user site]
  (let [rc      (roles/site-roles-context site)
        org-ids (:org-id rc)
        in-org? (fn [privilege]
                  (and (seq org-ids)
                       (roles/check-privilege user {:org-id org-ids} privilege)))]
    (cond
      (roles/check-privilege user {} :users/manage)       :full
      (in-org? :org/manage)                               :full
      (in-org? :org/member)                               :masked
      (roles/check-privilege user rc :site/create-edit)    :masked
      :else                                               :none)))

(defn pii-renderer
  "Returns `(fn [subject-id email] -> string|nil)` rendering ONE person at the
  viewer's tier.

  At `:masked`, the viewer themselves and anyone sharing one of `org-ids` with
  them are still shown in full: the viewer already sees those exact addresses
  unmasked in that org's Jäsenet tab, so masking them here would make the same
  colleague look different in two tabs while protecting nothing. Outsiders —
  typically the legacy direct editors, who are usually in no org at all — stay
  masked.

  `org-ids` is the SITE's orgs (owner + grantees), never every org the viewer
  happens to belong to: sharing an unrelated org with someone must not unmask
  them on a site neither org is connected to.

  The co-member lookup costs one query and runs ONLY at the `:masked` tier."
  [db viewer tier org-ids]
  (if (= :masked tier)
    (let [co-members (org/co-member-ids db (:id viewer) org-ids)
          self       (str (:id viewer))]
      (fn [subject-id email]
        (if (or (= self (str subject-id))
                (contains? co-members (str subject-id)))
          email
          (org/mask-email email))))
    (fn [_subject-id email] (org/apply-pii-tier tier email))))

(defn site-editors
  "\"Who can edit site Z\" (Q2, design-spec §6): owner org + grantee orgs (off
  the site document) ∪ orgs whose role-template catalog grants editing on this
  site. Catalogs are interpreted through the SAME machinery enforcement uses:
  each template is projected like login would project it and asked
  roles/check-privilege in this site's context (F16) — so catalog
  city/type/site-manager grants are found, and city/type-scoped templates
  are only listed for matching sites. Legacy direct-user scan is the honest
  unindexed caveat — deferred.

  Person entries (the two legacy-user lists) are rendered at `viewer`'s
  `site-pii-tier`, per subject via `pii-renderer`: full email, masked email
  (except the viewer's own co-members, who stay full), or dropped entirely. `:username`
  is NOT returned any more — it is an email address for ~25% of accounts, so
  shipping it alongside a masked `:email` would have handed back the very
  identifier the mask removes. Org entries are organisation names, not personal
  data, and are unaffected."
  [db lipas-id viewer]
  (let [site         (get-sports-site db lipas-id)
        pii          (site-pii-tier viewer site)
        render       (pii-renderer db viewer pii
                                   (:org-id (roles/site-roles-context site)))
        owner-org-id (some-> site :owner-org-id str)
        grant-ids    (->> (:edit-grants site) (map str) set)
        orgs         (orgs-relevant-to-site db (cons owner-org-id grant-ids))
        org-by-id    (into {} (map (juxt #(str (:id %)) identity)) orgs)
        owner-org    (when-let [o (and owner-org-id (org-by-id owner-org-id))]
                       {:id owner-org-id :name (:name o)})
        grantee-orgs (for [gid grant-ids
                           :let [o (org-by-id gid)]
                           :when o]
                       {:id gid :name (:name o)})
        rc           (roles/site-roles-context site)
        org-grants?  (fn [org privilege]
                       (some (fn [template-key]
                               (roles/check-privilege
                                 {:permissions {:roles (catalog-template-roles org template-key)}}
                                 rc privilege))
                             (keys (:role-templates org))))
        listed-ids   (into grant-ids (when owner-org-id [owner-org-id]))
        ;; Orgs whose catalog grants FULL edit (:site/create-edit) on this site.
        ;; Owner/grantees are excluded — they are already listed above and their
        ;; org-editor templates match precisely via the owner/grant mechanism.
        catalog-editor-orgs
        (for [o orgs
              :let [oid (str (:id o))]
              :when (and (not (listed-ids oid))
                         (org-grants? o :site/create-edit))]
          {:id oid :name (:name o)})
        ;; Orgs whose catalog grants activity editing (:activity/edit) on this
        ;; site (activities-managers are not general editors).
        activity-editor-orgs
        (for [o orgs
              :when (org-grants? o :activity/edit)]
          {:id (str (:id o)) :name (:name o)})
        ;; Legacy direct-permission users (the only unindexed part of Q2): a
        ;; jsonb-containment candidate pre-filter narrows the account table to a
        ;; handful, then the exact check-privilege confirms. Admins are excluded
        ;; (they can edit everything — listing them under every site is noise).
        legacy-candidates (->> (db/users-with-permissions-matching
                                 db {:city-code  (:city-code rc)
                                     :type-code  (:type-code rc)
                                     :lipas-id   (:lipas-id rc)
                                     :activities (:activity rc)})
                               (remove (fn [u] (roles/check-role u :admin))))
        person       (fn [u] (when-let [e (render (:id u) (:email u))]
                               {:email e}))
        legacy-users (->> legacy-candidates
                          (filter (fn [u] (roles/check-privilege u rc :site/create-edit)))
                          (into [] (keep person)))
        ;; Direct activity-only users: may edit the site's UTP data but not the
        ;; site itself — listed separately so the drawer tags them with the
        ;; same Aktiviteetti label as activity-editor orgs.
        legacy-activity-users (->> legacy-candidates
                                   (remove (fn [u] (roles/check-privilege u rc :site/create-edit)))
                                   (filter (fn [u] (roles/check-privilege u rc :activity/edit)))
                                   (into [] (keep person)))]
    {:owner-org             owner-org
     :grantee-orgs          (vec grantee-orgs)
     :catalog-editor-orgs   (vec catalog-editor-orgs)
     :activity-editor-orgs  (vec activity-editor-orgs)
     :legacy-users          legacy-users
     :legacy-activity-users legacy-activity-users}))

(defn site-edit-history
  "Per-revision edit history for a site (org Kohteet drawer), newest first.
  Reads only event-date/author-id/status — no documents — so it stays light
  even for long-lived sites.

  Three payload modes, branched on `viewer`'s `site-pii-tier`, so the FE can
  branch on which key is present:
  - `:full`   → rows {:event-date :status :author} where :author is the
    editor's email. LIPAS admins and org admins of a related org.
  - `:masked` → the same {:author} shape, masked (`org/mask-email`) — except
    when the author shares an org with the viewer, who then sees them in full
    (`pii-renderer`). Plain org members and other editors of the site (PM rule,
    2026-09-07).
  - `:none`   → rows {:event-date :status :author-role} where :author-role ∈
    \"admin\"/\"municipality\"/\"organization\"/\"other\" — a coarse role label, NO
    person identifier (GDPR, F38; supersedes the F5 username mode). This route
    is `:require-privilege nil`, so an authenticated user with no relationship
    to the site still learns nothing about individuals. The label reflects the
    author's CURRENT permissions/org membership, not role-at-edit-time (not
    stored).

  Needs the site document (one extra read) only to resolve the viewer's tier;
  the history rows themselves still carry no documents."
  ([db lipas-id] (site-edit-history db lipas-id nil))
  ([db lipas-id viewer]
   (let [site       (get-sports-site db lipas-id)
         pii        (site-pii-tier viewer site)
         rows       (db/get-sports-site-edit-history db lipas-id)
         author-ids (map :author_id rows)]
     (if (= :none pii)
       (let [labels (org/resolve-author-role-labels db author-ids)]
         (mapv (fn [r]
                 {:event-date  (str (:event_date r))
                  :status      (:status r)
                  :author-role (get labels (str (:author_id r)) "other")})
               rows))
       (let [names  (org/resolve-account-names db author-ids true)
             render (pii-renderer db viewer pii
                                  (:org-id (roles/site-roles-context site)))]
         (mapv (fn [r]
                 {:event-date (str (:event_date r))
                  :status     (:status r)
                  :author     (render (:author_id r) (get names (str (:author_id r))))})
               rows))))))

(defn search-fields
  [{:keys [indices client]}
   {:keys [field-types]}]
  (let [idx-name (get-in indices [:sports-site :search])
        params {:size 1000
                :track_total_hits 60000
                :_source
                {:excludes ["search-meta.*"]}
                :query
                {:bool
                 {:must [{:terms {:status ["active" "out-of-service-temporarily"]}}
                         {:terms {:search-meta.fields.field-types field-types}}]}}}]
    (-> (search/search client idx-name params)
        :body
        :hits
        :hits
        (->> (map :_source)))))

(defn sync-ptv! [tx search ptv-component user props]
  (let [f (resolve 'lipas.backend.ptv.core/sync-ptv!)]
    (f tx search ptv-component user props)))

(defn enqueue-sports-site-jobs!
  "Phase 3 of save-sports-site!: enqueue background enrichment after the
  transaction has committed. Post-commit matters twice over: a worker can
  never claim a job before the revision it should read is visible, and a
  dedup no-op can never stand in for an edit that is not committed yet.

  Registry trigger-fns skip job types whose inputs did not change in this
  save (e.g. a phone-number edit triggers neither analysis nor elevation).

  Failures are logged, not thrown: the site is already saved, and the
  enrichment re-triggers on the next relevant save."
  [db user prev resp]
  (try
    ;; Priority, dedup key and debounce delay come from the job registry:
    ;; repeated saves of the same site coalesce into a single pending job
    ;; per type, and a successor never runs concurrently with its
    ;; predecessor (per-entity sequential execution).
    (when (jobs-registry/should-enqueue? "elevation" prev resp)
      (jobs/enqueue-job! db "elevation"
                         {:lipas-id (:lipas-id resp)}
                         {:created-by (:email user)}))

    ;; Analysis doesn't require elevation information
    (when (jobs-registry/should-enqueue? "analysis" prev resp)
      (jobs/enqueue-job! db "analysis"
                         {:lipas-id (:lipas-id resp)}
                         {:created-by (:email user)}))

    ;; Webhook Notification

    ;; NOTE: Webhook is disabled until UTP or someone else
    ;; starts using it again.

    #_(jobs/enqueue-job! db "webhook"
                         {:lipas-ids [(:lipas-id resp)]
                          :operation-type (if prev "update" "create")
                          :initiated-by (:id user)})
    (catch Exception e
      (log/error e "Failed to enqueue background jobs after save"
                 {:lipas-id (:lipas-id resp)}))))

(defn ptv-sync-by?
  "Whether `user`'s save of `site` (a saved revision) writes to PTV: the
  save would sync or archive it (ptv-data/save-syncs?) and the user manages
  PTV for the site's municipality (D2). An editor without PTV rights saves
  to Lipas only; the PTV tool then lists the site as ready to sync, or as
  waiting to be archived, for a PTV manager."
  [user site]
  (and (ptv-data/save-syncs? site)
       (roles/check-privilege user {:city-code (get-in site [:location :city :city-code])}
                              :ptv/manage)))

(defn get-ptv-language-usage
  "LIPAS language code -> how many of the PTV org's published service
  locations are in it: what removing the language from the org's PTV config
  deletes from PTV on their next syncs."
  [db ptv-org-id]
  (db/get-ptv-language-usage db ptv-org-id))

(defn- ptv-orgs
  "Every LIPAS org with a PTV config."
  [db]
  (filterv #(get-in % [:ptv-data :org-id]) (org/all-orgs db)))

(defn- keep-server-owned-ptv
  "`sports-site` with the `ptv-data/server-owned-ptv-keys` taken from `prev`
  (dropped when `prev` has none), whatever the client sent."
  [prev sports-site]
  (if (:ptv sports-site)
    (update sports-site :ptv
            #(merge (apply dissoc % ptv-data/server-owned-ptv-keys)
                    (select-keys (:ptv prev) ptv-data/server-owned-ptv-keys)))
    sports-site))

(defn check-ptv-save!
  "Hard gate for the `:ptv` part of a user-facing site save. Returns the site
  to persist (org-id filled in when it can be derived) or throws.

  The client's `:ptv` is not trusted:
  - Changing PTV settings (see `ptv-data/ptv-edited?`) needs :ptv/manage for
    the site's city. Untouched `:ptv` passes through, so ordinary editors can
    keep saving integrated sites (which re-syncs them, as before).
  - The org-id must be the site's persisted one or the org whose PTV config
    covers the site — never an arbitrary org that LIPAS would then write to
    with its own PTV credentials.
  - The PTV sync's own record (`ptv-data/server-owned-ptv-keys`: publishing
    status, last sync, PTV ids, error) always comes from `prev`.
  - A PTV edit that leaves sync on must leave the site syncable
    (`ptv-data/sync-blockers`), otherwise it's rejected. An untouched-but-
    unsyncable `:ptv` doesn't block unrelated edits; `sync-ptv!` stores a
    visible error on the site instead."
  [db user prev sports-site draft?]
  (if-not (or (:ptv sports-site) (:ptv prev))
    sports-site
    (let [sports-site (keep-server-owned-ptv prev sports-site)
          edited? (ptv-data/ptv-edited? prev sports-site)
          city-code (get-in sports-site [:location :city :city-code])
          orgs (delay (ptv-orgs db))
          derived-org-id (delay (ptv-data/resolve-org-id
                                  (update sports-site :ptv dissoc :org-id) @orgs))
          site (if (and edited?
                        (get-in sports-site [:ptv :sync-enabled])
                        (str/blank? (get-in sports-site [:ptv :org-id]))
                        @derived-org-id)
                 (assoc-in sports-site [:ptv :org-id] @derived-org-id)
                 sports-site)
          org-id (get-in site [:ptv :org-id])]
      (when (and edited?
                 (not (roles/check-privilege user {:city-code city-code} :ptv/manage)))
        (throw (ex-info "Changing PTV settings requires PTV rights for the site's municipality"
                        {:type :no-permission})))
      (when (and edited?
                 (not (str/blank? org-id))
                 (not= org-id (get-in prev [:ptv :org-id]))
                 (not= org-id @derived-org-id))
        (throw (ex-info "PTV org doesn't match the site's municipality"
                        {:type :ptv-org-mismatch
                         :org-id org-id})))
      (when (and edited? (not draft?))
        (when-let [blockers (not-empty (ptv-data/sync-blockers site))]
          (throw (ex-info "PTV sync is enabled but the site can't be synced"
                          {:type :ptv-sync-blocked
                           :blockers (vec (sort blockers))}))))
      site)))

(defn- parse-instant [s]
  (try (some-> s java.time.Instant/parse)
       (catch Exception _ nil)))

;; TODO refactor upsert-sports-site!, upsert-sports-site!* and
;; save-sports-site! to form more sensible API.
(defn- clamp-future-event-date
  "`sports-site` with an `:event-date` in the future (per the server clock)
  replaced by now. The browser dates a user's revision, the server dates the
  PTV sync's revision written right after it, and the newest revision is the
  current one. A browser clock running ahead therefore made the user's own,
  pre-sync revision win over the sync's result (in prod: sites archived in
  PTV whose current revision still said Published, re-marked incorrect-data
  by the since-removed invalidation rule of db/upsert-sports-site!).
  Backdating is untouched."
  [sports-site]
  (let [event-date (:event-date sports-site)
        submitted (parse-instant event-date)
        now (java.time.Instant/now)]
    (if (and submitted (.isAfter submitted now))
      (do (log/infof "Clamped future event-date of site %s by %d ms (client clock ahead)"
                     (:lipas-id sports-site)
                     (- (.toEpochMilli submitted) (.toEpochMilli now)))
          (assoc sports-site :event-date (utils/timestamp)))
      sports-site)))

(defn- same-version?
  "Whether `based-on` (see `check-based-on!`) is the version `site` of a site.

  The :event-date tells versions apart, but not alone. The elevation job adds
  a copy with the same date, which is no change of anyone's. A closure dated
  before the site's current version also adds a copy with the same date
  (`db/rebase-onto-closure!`), and that is one: the status tells it."
  [based-on site]
  (and (= (:status based-on) (:status site))
       (or (= (:event-date based-on) (:event-date site))
           (some-> (parse-instant (:event-date based-on))
                   (= (parse-instant (:event-date site)))))))

(defn- reindex-if-behind!
  "Makes sure the search index has `current`, the site's current version.

  The interface loads sites from the index. When a save is refused, the
  index may still have the version the save was made from (the other save is
  being indexed right now, or the site was written past the index), and
  loading the site again would lead to another refusal."
  [db search current]
  (try
    (when-not (same-version? (get-sports-site2 search (:lipas-id current)) current)
      (index! search current :sync (index-context db)))
    (catch Exception e
      (log/error e "Failed to reindex after a refused save" {:lipas-id (:lipas-id current)}))))

(defn- same-content?
  "Whether saving `sports-site` would leave the site as it is in `current`.

  So it is when the save is tried again after one that was stored although
  the user was told it failed: the connection broke, or indexing failed.

  What others than the user add to the stored site makes no difference: the
  elevation job's z coordinates, and the activities' copies of geometries
  (see `get-sports-site`). Nor do the ids of features, which the interface
  makes up at every save if there are none, unless activities refer to them."
  [sports-site current]
  (let [comparable-feature (fn [site feature]
                             (cond-> (update-in feature [:geometry :coordinates]
                                                jobs-registry/coords-2d)
                               (empty? (:activities site)) (dissoc :id)))
        comparable (fn [site]
                     (-> (dissoc site :event-date :search-meta :ptv)
                         (update-in [:location :geometries :features]
                                    #(mapv (partial comparable-feature site) %))
                         enrich-activities))]
    (and (= (comparable (merge (select-keys current [:owner-org-id :edit-grants])
                               sports-site))
            (comparable current))
         (not (ptv-data/ptv-edited? current sports-site)))))

(defn- check-based-on!
  "Refuses `sports-site` if it is made from another version of the site than
  `current`: it would put back everything that has been changed since.
  `based-on` is the :event-date and :status of the version the edit started
  from."
  [db search user based-on sports-site current draft?]
  (when-not (and (string? (:event-date based-on)) (string? (:status based-on)))
    (throw (ex-info ":based-on must have the :event-date and :status of the version the edit started from"
                    {:type :invalid-payload})))
  ;; No current version: the save is refused later, as before.
  (when (and (seq current)
             (not (same-version? based-on current))
             (not (same-content? sports-site current)))
    ;; Someone who may not edit the site hears that instead.
    (check-permissions! db user current draft?)
    (reindex-if-behind! db search current)
    (throw (ex-info "The site has been changed since the version this save is based on"
                    {:type :sports-site-changed
                     :lipas-id (:lipas-id current)}))))

(defn- date-after-current
  "`sports-site`, known to be made from the site's current version, dated
  after it. Versions are ordered by :event-date, so a save from a browser
  whose clock is behind would otherwise be stored under the version it
  replaces, and be lost without a word. A closure, or a new year for one, is
  dated as the user chose (see `db/rebase-onto-closure!`)."
  [db current {:keys [lipas-id event-date status decommission-year] :as sports-site}]
  (let [current-date (some-> (db/get-last-modified db [lipas-id])
                             first :event_date .toInstant)
        submitted (parse-instant event-date)
        closes? (and (= db/closed-status status)
                     (not= [status decommission-year]
                           ((juxt :status :decommission-year) current)))]
    (if (and current-date submitted
             (not closes?)
             (not (.isAfter submitted current-date)))
      ;; Milliseconds, like the dates from browsers
      (let [now (java.time.Instant/ofEpochMilli (System/currentTimeMillis))]
        (assoc sports-site :event-date
               (str (if (.isAfter now current-date)
                      now
                      (.plusMillis current-date 1)))))
      sports-site)))

(defn save-sports-site!
  "Saves sports-site to db and search and appends it to outbound
  integrations queue.

  With :based-on, the :event-date and :status of the version the save was
  made from, the save is refused (:sports-site-changed) if the site has a
  newer version. Without it, the save goes over whatever is there."
  ([db search ptv user sports-site]
   (save-sports-site! db search ptv user sports-site false))
  ([db search ptv user sports-site draft?]
   ;; :acting-org-id is per-revision audit metadata ("on whose behalf") that
   ;; only trusted internal paths may stamp (set-site-edit-grants!, takeover
   ;; approve! — they call upsert-sports-site!* directly). This fn serves the
   ;; user-facing save endpoint, so strip it here to keep the audit column
   ;; unforgeable via POST /sports-sites (the save schema is :closed false).
   (let [;; what the user's PTV review was made against, for refusing a sync
         ;; over a change made in PTV since (see ptv core); not stored
         reviewed (:reviewed sports-site)
         based-on (find sports-site :based-on)
         sports-site (-> sports-site
                         (dissoc :acting-org-id :reviewed :based-on)
                         clamp-future-event-date)

         ;; Phase 1: All DB operations inside the transaction.
         ;; ES indexing is deliberately outside the transaction so that
         ;; a failure in indexing cannot roll back committed DB data.
         ;; Worst case: data in DB but not in ES, fixable by reindexing.
         {:keys [prev resp]}
         (jdbc/with-db-transaction [tx db]
           (let [;; Saves of the same site take turns, so that of two made
                 ;; from the same version the later one sees the earlier.
                 _ (some->> (:lipas-id sports-site) (db/lock-sports-site! tx))
                 ;; The revision this save replaces, read in the same tx,
                 ;; for diffing which background jobs the edit requires
                 prev (when-let [lipas-id (:lipas-id sports-site)]
                        (get-sports-site tx lipas-id))
                 ;; Before the other checks: they compare what was sent to
                 ;; the current version, and would blame the user for what
                 ;; someone else has changed.
                 sports-site (if based-on
                               (do (check-based-on! tx search user (val based-on)
                                                    sports-site prev draft?)
                                   (date-after-current tx prev sports-site))
                               sports-site)
                 sports-site (check-ptv-save! tx user prev sports-site draft?)
                 resp (upsert-sports-site! tx user sports-site draft?)]

             ;; Sync the site to PTV if
             ;; - it was previously sent to PTV (we might archive it now if it no longer looks like PTV candidate)
             ;; - it is PTV candidate now
             ;; - do nothing (keep the previous data in PTV if site was previously sent there) if sync-enabled is false
             ;; Note: if site status or something is updated in Lipas, so that the site is no longer candidate,
             ;; that doesn't trigger update if sync-enabled is false.
             {:prev (not-empty prev)
              :resp
              (if (and (not draft?)
                       ;; only a PTV manager's save reaches PTV (D2)
                       (ptv-sync-by? user resp))
                ;; NOTE:  this will create a new sports-site rev.
                ;; Make it instead update the sports-site already created in the tx?
                ;; Otherwise each save-sports-site! will create two sports-site revs.
                (let [{new-ptv :ptv new-event-date :event-date}
                      (sync-ptv! tx search ptv user
                                 {:sports-site resp
                                  :org-id (:org-id (:ptv resp))
                                  :lipas-id (:lipas-id resp)
                                  :ptv (:ptv resp)
                                  :reviewed reviewed
                                  ;; as stored before: a sync without a
                                  ;; review checks PTV holds nothing undecided
                                  :saved prev})]
                  (log/infof "Sports site updated and PTV integration enabled")
                  ;; sync-ptv! wrote a new revision (success or failure)
                  ;; and returned the event-date it used. Adopt both so
                  ;; the outer index! below reindexes that exact
                  ;; revision rather than the pre-sync resp.
                  (-> resp
                      (assoc :event-date new-event-date)
                      (assoc :ptv new-ptv)))
                resp)}))]

     ;; Phase 2: background jobs after the transaction has committed
     ;; (before ES indexing so an indexing failure cannot swallow them).
     (when-not draft?
       (log/info "Saving sports site with background jobs"
                 {:lipas-id (:lipas-id resp)
                  :user (:email user)})
       (enqueue-sports-site-jobs! db user prev resp))

     ;; Phase 3: ES indexing after transaction has committed.
     (when-not draft?
       (index! search resp :sync (index-context db))
       (if (in-legacy-index? resp)
         (index-legacy-sports-place! search resp :sync)
         (delete-from-legacy-index! search (:lipas-id resp))))

     resp)))

;;; Cities ;;;

(defn get-cities
  ([db]
   (get-cities db false))
  ([db no-cache]
   (or
     (and (not no-cache) (:all-cities @cache))
     (->> (db/get-cities db)
          (swap! cache assoc :all-cities)
          :all-cities))))

(defn get-populations
  [{:keys [indices client]} year]
  (let [idx (get-in indices [:report :city-stats])]
    (-> (search/search client idx {:size 500 ;; Finland has ~300 cities
                                   :_source {:includes ["city-code" "population" "year"]}
                                   :query
                                   {:terms {:year [year]}}})
        (get-in [:body :hits :hits])
        (->> (map :_source)
             (utils/index-by :city-code))
        (update-vals :population))))

;;; Subsidies ;;;

(defn get-subsidies [db]
  (db/get-subsidies db))

(defn query-subsidies
  [{:keys [indices client]} params]
  (let [idx-name (get-in indices [:report :subsidies])]
    (:body (search/search client idx-name params))))

;;; Reports ;;;

(defn energy-report [db type-code year]
  (let [data (get-sports-sites-by-type-code db type-code {:revs year})]
    (reports/energy-report data)))

(defn- localize-for-report [locale m]
  (->> m (i18n/localize locale) (reports/localize-status locale)))

(defn sports-sites-report-excel
  [{:keys [indices client]} params fields locale out]
  (let [idx-name (get-in indices [:sports-site :search])
        in-chan (search/scroll client idx-name params)
        locale (or locale :fi)
        headers (mapv #(get-in reports/fields [% locale]) fields)
        data-chan (async/go
                    (loop [res [headers]]
                      (if-let [page (async/<! in-chan)]
                        (recur (-> page :body :hits :hits
                                   (->>
                                     (map (comp (partial reports/->row fields)
                                                (partial localize-for-report locale)
                                                :_source))
                                     (into res))))
                        res)))]
    (->> (async/<!! data-chan)
         (excel/create-workbook "lipas")
         (excel/save-workbook-into-stream! out))))

(defn sports-sites-report-geojson
  [{:keys [indices client]} params fields locale out]
  (let [idx-name (get-in indices [:sports-site :search])
        in-chan (search/scroll client idx-name (update params :_source dissoc :excludes))
        locale (or locale :fi)
        headers (mapv #(get-in reports/fields [% locale]) fields)
        localize (partial localize-for-report locale)
        ->row (partial reports/->row fields)]
    (with-open [writer (OutputStreamWriter. out)]
      (.write writer "{\"type\":\"FeatureCollection\",\"features\":[")
      (loop [page-num 0]
        (when-let [page (async/<!! in-chan)]
          (let [ms (-> page :body :hits :hits)
                feats (mapcat
                        (fn [m]
                          (let [props (-> m
                                          :_source
                                          localize
                                          ->row
                                          (->> (zipmap headers)))]
                            (->> m :_source :location :geometries :features
                                 (map (fn [f] (assoc f :properties props))))))
                        ms)]
            (loop [feat-num 0
                   f (first feats)
                   fs (rest feats)]
              (.write writer (str (when-not (= 0 page-num feat-num) ",")
                                  (json/encode f)))
              (when-let [next-f (first fs)]
                (recur (inc feat-num) next-f (rest fs)))))
          (recur (inc page-num))))
      (.write writer "]}"))))

(defn sports-sites-report-csv
  [{:keys [indices client]} params fields locale out]
  (let [idx-name (get-in indices [:sports-site :search])
        in-chan (search/scroll client idx-name params)
        locale (or locale :fi)
        headers (mapv #(get-in reports/fields [% locale]) fields)
        xform (comp (partial reports/->row fields)
                    (partial localize-for-report locale)
                    :_source)]
    (with-open [writer (OutputStreamWriter. out)]
      (csv/write-csv writer [headers])
      (loop []
        (when-let [page (async/<!! in-chan)]
          (let [ms (-> page :body :hits :hits)]
            (csv/write-csv writer (map xform ms)))
          (recur))))))

(defn finance-report [db {:keys [city-codes]}]
  (let [data (get-cities db)]
    (reports/finance-report city-codes data)))

(defn query-finance-report
  [{:keys [indices client]} params]
  (let [idx-name (get-in indices [:report :city-stats])]
    (:body (search/search client idx-name params))))

(defn calculate-stats
  [_db search* {:keys [city-codes type-codes grouping year]
                :or {grouping "location.city.city-code"}}]
  (let [pop-data (get-populations search* year)
        statuses ["active" "out-of-service-temporarily"]
        query {:size 0,
               :query
               {:bool
                {:filter
                 (into [] (remove nil?)
                       [{:terms {:status statuses}}
                        (when (not-empty type-codes)
                          {:terms {:type.type-code type-codes}})
                        (when (not-empty city-codes)
                          {:terms {:location.city.city-code city-codes}})])}}
               :aggs
               {:grouping
                {:terms {:field (keyword grouping) :size 400}
                 :aggs
                 {:area_m2_stats {:stats {:field :properties.area-m2}}
                  :length_km_stats {:stats {:field :properties.route-length-km}}}}}}
        aggs-data (-> (search search* query) :body :aggregations :grouping :buckets)]
    (case grouping
      "location.city.city-code" (reports/calculate-stats-by-city aggs-data pop-data)
      "type.type-code" (reports/calculate-stats-by-type aggs-data pop-data city-codes)
      "search-meta.location.province.id"
      (reports/calculate-stats-by-region aggs-data pop-data city-codes :province-id)
      "search-meta.location.avi-area.id"
      (reports/calculate-stats-by-region aggs-data pop-data city-codes :avi-id))))

(defn get-front-page-stats
  [db search*]
  (let [cache-key :front-page-stats
        cached    (get @cache cache-key)
        now       (System/currentTimeMillis)]
    (if (and cached (< (- now (:timestamp cached)) (* 5 60 1000)))
      (:data cached)
      (let [query {:size 0
                   :track_total_hits true
                   :query {:bool {:filter [{:terms {:status ["active" "out-of-service-temporarily"]}}]}}
                   ;; The municipality count is scoped to the last 12 months
                   ;; (distinct cities with a site updated in the window) rather
                   ;; than all-time — the all-time figure is essentially every
                   ;; municipality in Finland and never moves.
                   :aggs {:updated-last-year {:filter {:range {:event-date {:gte "now-365d"}}}
                                              :aggs {:cities {:cardinality {:field :location.city.city-code}}}}}}
            result (-> (search search* query) :body)
            total  (get-in result [:hits :total :value])
            aggs   (:aggregations result)
            ;; Distinct people who edited any site in the last 12 months.
            ;; The author lives in the append-only event log (source of truth),
            ;; not in the enriched ES index, so this comes from the database.
            updaters (-> (jdbc/query db ["SELECT COUNT(DISTINCT author_id) AS n
                                          FROM sports_site
                                          WHERE event_date >= now() - interval '12 months'"])
                         first :n)
            data   {:total-count               total
                    :cities-updated-last-year  (get-in aggs [:updated-last-year :cities :value])
                    :updated-last-year         (get-in aggs [:updated-last-year :doc_count])
                    :updaters-last-year        updaters}]
        (swap! cache assoc cache-key {:data data :timestamp now})
        data))))

(defn data-model-report
  [out]
  (data-model-export/create-excel out))

;;; Accessibility register ;;;

(defn get-accessibility-statements [lipas-id]
  (accessibility/get-statements lipas-id))

(defn get-accessibility-app-url [db user lipas-id]
  (when-let [sports-site (get-sports-site db lipas-id)]
    {:url (accessibility/make-app-url user sports-site)}))

;;; Analysis ;;;

(defn search-schools
  [{:keys [indices client]} params]
  (let [idx-name (get-in indices [:analysis :schools])]
    (search/search client idx-name params)))

(defn search-population
  [{:keys [indices client]} params]
  (let [idx-name (get-in indices [:analysis :population])]
    (search/search client idx-name params)))

(defn calc-distances-and-travel-times [search params]
  (reachability/calc-distances-and-travel-times search params))

(defn create-analysis-report [data out]
  (->> data
       (reachability/create-report)
       (apply excel/create-workbook)
       (excel/save-workbook-into-stream! out)))

(defn calc-diversity-indices [search params]
  (diversity/calc-diversity-indices-2 search params))

;;; Newsletter ;;;

(defn get-newsletter [config]
  (newsletter/retrieve config))

(defn subscribe-newsletter [config user]
  (newsletter/subscribe config user))

(defn send-feedback! [emailer feedback]
  (email/send-feedback-email! emailer "lipas@lvv.fi" feedback))

(defn check-sports-site-name [search-cli {:keys [lipas-id name]}]
  (let [query {:size 1
               :_source {:includes ["lipas-id" "name" "status"]}
               :query
               {:bool
                {:must [{:match_phrase {:name.keyword name}}
                        {:terms {:status ["active" "out-of-service-temporarily"]}}]
                 :must_not {:term {:lipas-id lipas-id}}}}}
        resp (search search-cli query)]
    (merge
      {:status (if (-> resp :body :hits :total :value (>= 1))
                 :conflict
                 :ok)}
      (when-let [conflict (-> resp :body :hits :hits first :_source)]
        {:conflict conflict}))))

;;; LOI ;;;

(def lois-default-page-size 100)

(defn- ->lois-text-query
  "Free-text part of the LOI search: every word is a prefix, all must match,
  each in any of the fields. The same input handling as the sports-site
  search (`lipas.search-query/resolve-query-string`), so one search box
  behaves the same for both."
  [search-string]
  (if (str/blank? search-string)
    {:match_all {}}
    {:simple_query_string
     {:query (search-query/resolve-query-string search-string)
      :fields ["name.fi^3" "name.se^3" "name.en^3"
               "search-meta.loi-type.name.*^2"
               "search-meta.loi-category.name.*"
               "search-meta.location.city-names^2"
               "description.fi" "description.se" "description.en"]
      :default_operator "AND"
      :analyze_wildcard true}}))

(defn ->lois-es-query
  "Builds the `_search` body for /actions/search-lois
  (`lipas.schema.handler/search-lois-payload`). Every key is optional.

  Scoring multiplies the text match by a decay on the distance to
  `location` (the map centre), so without a search string the nearest LOIs
  come first, as in the sports-site search. Without a location there is no
  origin to decay around and only the text score remains.

  The distance arithmetic lives inside the branch on purpose: it used to run
  eagerly in the `let`, which meant a request without `location` NPE'd on
  `(* nil ...)` and answered 500."
  [{:keys [location loi-statuses loi-types city-codes bbox search-string
           page page-size]
    :or {page 0 page-size lois-default-page-size}}]
  (let [{:keys [lon lat distance]} location
        filters (cond-> []
                  (seq loi-statuses) (conj {:terms {:status.keyword loi-statuses}})
                  (seq loi-types) (conj {:terms {:loi-type.keyword loi-types}})
                  (seq city-codes) (conj {:terms {:search-meta.location.city-codes city-codes}})
                  bbox (conj (search-query/->geo-intersects-filter bbox)))
        query {:bool {:must (->lois-text-query search-string)
                      :filter filters}}
        base {:size page-size
              :from (* page page-size)
              :track_total_hits true
              ;; A stable order for equal scores keeps pages from overlapping.
              ;; id is mapped dynamically, so an index without LOIs lacks it.
              :sort ["_score" {:id.keyword {:order "asc" :unmapped_type "keyword"}}]
              ;; The geo_shape copy of the geometries is only for querying.
              :_source {:excludes ["search-meta.location.geometries"]}}]
    (if (and lat lon distance)
      (let [decay-factor 2
            origin (str lat "," lon)
            offset (str (* distance decay-factor 0.5) "m")
            scale (str (* distance decay-factor) "m")]
        (assoc base :query
               {:function_score
                {:score_mode "max"
                 :boost_mode "multiply"
                 :functions [{:exp
                              {:search-meta.location.wgs84-point
                               {:origin origin
                                :offset offset
                                :scale scale}}}]
                 :query query}}))
      (assoc base :query query))))

(defn search-lois*
  [{:keys [indices client]} es-query]
  (let [idx-name (get-in indices [:lois :search])]
    (search/search client idx-name es-query)))

(defn search-lois
  [search es-query]
  (-> (search-lois* search es-query)
      :body
      :hits
      :hits
      (->> (map :_source))))

(defn get-loi
  [{:keys [indices client]} loi-id]
  (let [idx-name (get-in indices [:lois :search])]
    (-> (search/fetch-document client idx-name loi-id)
        :body
        :_source
        (dissoc :search-meta))))

(defn enrich-loi
  "Adds what the LOI search needs and the LOI itself doesn't carry: the
  geometry as a geo_shape, a point to measure distance from, the
  municipalities it lies in (`lipas.backend.municipalities`) and the
  localized names of its type, category and municipalities, which the free
  text is matched against."
  [{:keys [geometries loi-category loi-type] :as loi}]
  (let [geom-coll (feature-coll->geom-coll geometries)
        category (get loi-data/categories loi-category)
        city-codes (municipalities/city-codes geometries)]
    (-> loi
        (assoc-in [:search-meta :location :geometries] geom-coll)
        (assoc-in [:search-meta :location :wgs84-point] (-> (gis/->flat-coords geometries)
                                                            first))
        (assoc-in [:search-meta :location :city-codes] city-codes)
        (assoc-in [:search-meta :location :city-names]
                  (->> city-codes
                       (mapcat #(vals (get-in cities [% :name])))
                       distinct
                       vec))
        (assoc-in [:search-meta :loi-type :name]
                  (get-in category [:types (keyword loi-type) :label]))
        (assoc-in [:search-meta :loi-category :name] (:label category)))))

(defn search-lois-with-params
  "The page of LOIs matching `params` (`->lois-es-query`), best match first,
  and how many match in all. Each LOI keeps only the municipalities of its
  `:search-meta`, for showing in results."
  [{:keys [indices client]} params]
  (let [idx-name (get-in indices [:lois :search])
        es-query (->lois-es-query params)
        hits (-> (search/search client idx-name es-query) :body :hits)]
    {:total (-> hits :total :value)
     :results (mapv (fn [{:keys [_source]}]
                      (update _source :search-meta
                              (fn [sm]
                                {:location {:city-codes (-> sm :location :city-codes)}})))
                    (:hits hits))}))

(defn index-loi!
  ([search loi]
   (index-loi! search loi false))
  ([{:keys [indices client]} loi sync?]
   (let [idx-name (get-in indices [:lois :search])
         loi (enrich-loi loi)]
     (search/index! client idx-name :id loi sync?))))

(defn upsert-loi!
  [db search user loi]
  (jdbc/with-db-transaction [tx db]
    (let [loi (check-decommission-year loi)
          result (db/upsert-loi! tx user loi)
          ;; A backdated closure makes a closed copy of a later revision the
          ;; current one (db/upsert-loi!): index that, not the submitted loi.
          current (or (first (db/get-lois-by-ids tx [(str (:id loi))])) loi)]
      (log/info "Saving LOI with background jobs"
                {:loi-id (:id loi)
                 :user (:email user)})

      ;; Disabled due to webhooks not being used atm
      #_(jobs/enqueue-job! tx "webhook"
                           {:loi-ids [(:id loi)]
                            :operation-type (if (nil? (:id loi)) "create" "update")
                            :initiated-by (:id user)})
      (index-loi! search current :sync)
      result)))

;; Leading-byte signatures of the image formats the UTP image upload accepts.
;; They mirror the `accept` list of both file pickers that feed this endpoint
;; (activities and LOI content editors): PNG, JPEG and WebP.
;;
;; Each value is a collection of [offset bytes] pairs; a file matches the format
;; when EVERY pair matches. WebP needs two, because its container is RIFF: the
;; format name sits at offset 8, after the 4-byte little-endian chunk size.
(def ^:private image-signatures
  {:png [[0 [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A]]]
   :jpeg [[0 [0xFF 0xD8 0xFF]]]
   :webp [[0 [0x52 0x49 0x46 0x46]] ; "RIFF"
          [8 [0x57 0x45 0x42 0x50]]]}) ; "WEBP"

;; Longest offset+length across `image-signatures` (WebP: 8 + 4).
(def ^:private image-header-length 12)

(defn- read-header
  "Reads at most `n` leading bytes of `file` into a fresh byte-array.

  Opens its own stream and closes it again, so the caller's `File` stays
  untouched and fully readable afterwards (the upload itself streams the same
  file to the CMS)."
  ^bytes [^File file n]
  (with-open [in (FileInputStream. file)]
    (.readNBytes in n)))

(defn- header-part-matches?
  [^bytes header [offset expected]]
  (and (>= (alength header) (+ offset (count expected)))
       (every? (fn [[i b]] (= (unchecked-byte b) (aget header (+ offset i))))
               (map-indexed vector expected))))

(defn- image-file?
  "True when the leading bytes of `file` identify it as PNG, JPEG or WebP."
  [^File file]
  (let [header (read-header file image-header-length)]
    (boolean
      (some (fn [[_format parts]]
              (every? (partial header-part-matches? header) parts))
            image-signatures))))

(defn upload-utp-image!
  "Uploads an image to the UTP CMS media library.

  `:data` must be a `java.io.File` (the multipart tempfile). The route schema
  already restricts the client-declared `:content-type` and `:size`, but a
  content-type header is trivially spoofed, so the magic bytes are verified here
  — in the single funnel every caller goes through — before anything is pushed
  to the CMS."
  [{:keys [filename data] :as params}]
  (when-not (instance? File data)
    ;; Programming error, not a client error: no :type, so it surfaces as a 500.
    (throw (ex-info "upload-utp-image! requires :data to be a java.io.File"
                    {:data-class (some-> data class .getName)})))
  (when-not (image-file? data)
    (throw (ex-info "Uploaded file is not a PNG, JPEG or WebP image"
                    {:type :invalid-image
                     :filename filename})))
  (utp-cms/upload-image! params))

;;; Types ;;;

(defn get-categories
  []
  (map types/->type (vals types/active)))

(defn get-category
  [type-code]
  (types/->type (types/active type-code)))

;; Help content lives in lipas.backend.help (v2: one versioned_data
;; document per locale).

(comment
  (get-categories)
  (require '[lipas.backend.config :as config])
  (def db-spec (:db config/default-config))
  (def admin (get-user db-spec "admin@lipas.fi"))
  (def search2 {:client (search/create-cli (:search config/default-config))
                :indices (-> config/default-config :search :indices)})
  (def fields ["lipas-id" "name" "admin" "owner" "properties.surface-material"
               "location.city.city-code"])
  (reset! cache {})
  (:all-cities @cache)

  (check-sports-site-name search2 {:lipas-id 89212 :name "Tapanilan Urheilukeskus / Salibandyhalli"})

  (check-sports-site-name search2 {:lipas-id 89211 :name "Tapanilan Urheilukeskus / "})
  (check-sports-site-name search2 {:lipas-id 0 :name "Kirkonkylän kaukalo"})

  (search-fields search2 {:field-types ["floorball-field"]})

  (def results (atom []))

  (async/go
    (let [ch (search/scroll search2 "sports_sites_current" {:query
                                                            {:term {:type.type-code 1170}}})]
      (loop []
        (when-let [page (async/<! ch)]
          ;; todo GeoJSON writing to stream
          (swap! results conj page)
          (recur)))))

  @results
  (count @results)

  (let [statuses ["active" "out-of-service-temporarily"]
        grouping "location.city.city-code"
        type-codes [1340]
        city-codes [992]
        query {:size 0,
               :query
               {:bool
                {:filter
                 (into [] (remove nil?)
                       [{:terms {:status statuses}}
                        (when (not-empty type-codes)
                          {:terms {:type.type-code type-codes}})
                        (when (not-empty city-codes)
                          {:terms {:location.city.city-code city-codes}})])}}
               :aggs
               {:grouping
                {:terms {:field (keyword grouping) :size 400}
                 :aggs {:area_m2_stats {:stats {:field "properties.area-m2"}}}}}}]
    (search search2 query))

  #_(flat-finance-report db-spec [992 175])

  (process-elevation-queue! db-spec search2)
  search2
  (first (get-cities db-spec))
  (time (get-populations db-spec 2017))
  (time (:all-cities @cache))
  (time (cities-report db-spec [992]))
  (time (m2-per-capita-report db-spec search2 [] [])))
