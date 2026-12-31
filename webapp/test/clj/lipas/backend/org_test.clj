(ns lipas.backend.org-test
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [lipas.backend.core :as core]
            [lipas.backend.jwt :as jwt]
            [lipas.backend.org :as backend-org]
            [lipas.backend.org-takeover :as org-takeover]
            [lipas.migrations.org-type-association :as org-type-association]
            [lipas.roles :as roles]
            [lipas.schema.org :as org-schema]
            [lipas.test-utils :as test-utils]
            [lipas.utils :as utils]
            [malli.core :as m]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [ring.mock.request :as mock]))

;;; Test system setup ;;;

(defonce test-system (atom nil))

;;; Fixtures ;;;

(let [{:keys [once each]} (test-utils/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each))

;;; Helper Functions ;;;

(defn test-db [] (:lipas/db @test-system))
(defn test-search [] (:lipas/search @test-system))
(defn test-app [req] ((:lipas/app @test-system) req))

(defn- create-test-orgs
  "Creates multiple test orgs for testing"
  []
  (let [timestamp (System/currentTimeMillis)
        org1 {:id (java.util.UUID/randomUUID)
              :name (str "Helsinki Sports " timestamp)
              :access-level "org-management"
              :data {:primary-contact {:phone "+358401234567"
                                       :email "helsinki@sports.fi"
                                       :website "https://helsinkisports.fi"
                                       :reservations-link "https://booking.helsinkisports.fi"}}
              :ptv-data {:org-id nil
                         :city-codes [91]
                         :owners ["city"]
                         :supported-languages ["fi" "se"]}}

        org2 {:id (java.util.UUID/randomUUID)
              :name (str "Espoo Athletics " timestamp)
              :access-level "org-management"
              :data {:primary-contact {:phone "+358509876543"
                                       :email "info@espooathletics.fi"
                                       :website nil
                                       :reservations-link nil}}
              :ptv-data {:org-id nil
                         :city-codes [49]
                         :owners ["city-main-owner"]
                         :supported-languages ["fi"]}}

        orgs [org1 org2]]

    ;; Save all orgs to database
    (doseq [org orgs]
      (backend-org/create-org (test-db) org))

    orgs))

;;; Tests ;;;

(deftest create-org-success-test
  (testing "Successfully creates organization with valid data"
    (let [admin-user (test-utils/gen-admin-user :db-component (test-db))
          token (jwt/create-token admin-user)
          timestamp (System/currentTimeMillis)
          org-data {:name (str "Test Organization " timestamp)
                    :access-level "ptv-only"
                    :data {:primary-contact {:phone "+358401234567"
                                             :email "test@example.com"
                                             :website "https://test.org"
                                             :reservations-link "https://booking.test.org"}}
                    :ptv-data {:org-id nil
                               :city-codes [91]
                               :owners ["city"]
                               :supported-languages ["fi"]}}
          resp (test-app (-> (mock/request :post "/api/actions/create-org")
                             (mock/content-type "application/json")
                             (mock/body (test-utils/->json org-data))
                             (test-utils/token-header token)))
          body (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (some? body))
      (is (some? (:id body)))
      (is (= (str "Test Organization " timestamp) (:name body)))
      (is (= "test@example.com" (get-in body [:data :primary-contact :email])))
      (is (= [91] (get-in body [:ptv-data :city-codes]))))))

(deftest create-org-invalid-data-test
  (testing "Fails gracefully when creating organization with invalid data"
    (let [admin-user (test-utils/gen-admin-user :db-component (test-db))
          token (jwt/create-token admin-user)
          invalid-org {:name "" ; Invalid: empty name
                       :data {:primary-contact {:email "invalid-email"}}} ; Invalid: bad email
          resp (test-app (-> (mock/request :post "/api/actions/create-org")
                             (mock/content-type "application/json")
                             (mock/body (test-utils/->json invalid-org))
                             (test-utils/token-header token)))]
      (is (= 400 (:status resp))))))

(deftest lipas-admin-can-view-org-users-test
  (testing "LIPAS admin can view users of any organization"
    (let [[org1 _] (create-test-orgs)
          org-id (:id org1)
          ;; LIPAS admin - not a member of this org
          admin-user (test-utils/gen-admin-user :db-component (test-db))
          token (jwt/create-token admin-user)
          resp (test-app (-> (mock/request :post "/api/actions/get-org-members")
                             (mock/content-type "application/json")
                             (mock/body (test-utils/->json {:org-id org-id}))
                             (test-utils/token-header token)))]
      (is (= 200 (:status resp)) "LIPAS admin should be able to view org users"))))

(deftest access-level-gate-test
  (let [db       (test-db)
        org-id   (java.util.UUID/randomUUID)
        _        (backend-org/create-org db {:id org-id :name (str "PTV Only " org-id)})
        member   (test-utils/gen-org-admin-user org-id :db-component db)
        admin    (test-utils/gen-admin-user :db-component db)
        post     (fn [user path body]
                   (test-app (-> (mock/request :post (str "/api/actions/" path))
                                 (mock/content-type "application/json")
                                 (mock/body (test-utils/->json body))
                                 (test-utils/token-header (jwt/create-token user)))))
        org-body (fn [level]
                   {:id org-id :name (str "PTV Only " org-id) :access-level level})]

    (testing "orgs default to PTV-only"
      (is (= "ptv-only" (:access-level (backend-org/get-org db org-id)))))

    (testing "a PTV-only org's own admin gets none of the org-management endpoints"
      (is (= 403 (:status (post member "get-org-members" {:org-id org-id}))))
      (is (= 403 (:status (post member "get-org-sites" {:org-id org-id}))))
      (is (= 403 (:status (post member "update-org" (org-body "org-management")))))
      (is (= "ptv-only" (:access-level (backend-org/get-org db org-id)))
          "...so they can't switch it on themselves either"))

    (testing "only a LIPAS admin may use the rollout switch"
      (is (= 403 (:status (post member "set-org-access-level"
                                {:org-id org-id :access-level "org-management"}))))
      (is (= 404 (:status (post admin "set-org-access-level"
                                {:org-id (random-uuid) :access-level "org-management"})))))

    (testing "the general org save never changes it, even for a LIPAS admin"
      (is (= 200 (:status (post admin "update-org" (org-body "org-management")))))
      (is (= "ptv-only" (:access-level (backend-org/get-org db org-id)))))

    (testing "a LIPAS admin sees PTV-only orgs and switches org management on"
      (is (= 200 (:status (post admin "get-org-members" {:org-id org-id}))))
      (is (= 200 (:status (post admin "set-org-access-level"
                                {:org-id org-id :access-level "org-management"}))))
      (is (= "org-management" (:access-level (backend-org/get-org db org-id)))))

    (testing "the switch shows in the org's history"
      (is (some #{{:change "access-level" :from "ptv-only" :to "org-management"}}
                (mapcat :changes (backend-org/get-history db org-id true)))))

    (testing "the switch applies at once, with the member's existing token"
      (is (= 200 (:status (post member "get-org-members" {:org-id org-id})))))

    (testing "an org admin's details save leaves the access level alone"
      (is (= 200 (:status (post member "update-org" (org-body "ptv-only")))))
      (is (= "org-management" (:access-level (backend-org/get-org db org-id)))))

    (testing "the level can be chosen when a LIPAS admin creates an org"
      (let [resp (post admin "create-org" {:name (str "Created " org-id)
                                           :access-level "org-management"})]
        (is (= 200 (:status resp)))
        (is (= "org-management"
               (:access-level (backend-org/get-org db (parse-uuid (str (:id (test-utils/safe-parse-json resp))))))))))

    (testing "get-current-user-orgs exposes the level for the UI gate"
      (let [orgs (test-utils/safe-parse-json (post member "get-current-user-orgs" {}))]
        (is (= "org-management"
               (:access-level (first (filter #(= (str org-id) (str (:id %))) orgs)))))))))

(deftest access-level-backfill-migration-test
  ;; Runs the migration's SQL against revisions written before the setting
  ;; existed (no key), plus an org an admin already switched on.
  (let [db       (test-db)
        legacy   (random-uuid)
        switched (random-uuid)
        insert!  (fn [org-id doc]
                   (jdbc/execute! db ["INSERT INTO org (org_id, status, document) VALUES (?, 'active', ?)"
                                      org-id doc]))
        levels   (fn [org-id]
                   (->> (jdbc/execute! db ["SELECT document->>'access-level' AS level FROM org
                                            WHERE org_id = ? ORDER BY event_date, created_at"
                                           org-id]
                                       {:builder-fn rs/as-unqualified-maps})
                        (mapv :level)))
        backfill (slurp "resources/migrations/20261014120000-org-access-level-backfill.up.sql")]
    (insert! legacy {:name (str "Legacy " legacy) :type "city"})
    (insert! legacy {:name (str "Legacy renamed " legacy) :type "city"})
    (insert! switched {:name (str "Switched " switched) :type "city"})
    (insert! switched {:name (str "Switched " switched) :type "city" :access-level "org-management"})

    (jdbc/execute! db [backfill])

    (testing "every revision without a level gets ptv-only, history included"
      (is (= ["ptv-only" "ptv-only"] (levels legacy)))
      (is (= "ptv-only" (:access-level (backend-org/get-org db legacy)))))

    (testing "a level an admin already set is never overwritten"
      (is (= ["ptv-only" "org-management"] (levels switched)))
      (is (= "org-management" (:access-level (backend-org/get-org db switched)))))

    (testing "re-running is a no-op"
      (jdbc/execute! db [backfill])
      (is (= ["ptv-only" "org-management"] (levels switched))))))

(deftest get-org-users-test
  (testing "Successfully retrieves organization users"
    (let [target-user (test-utils/gen-regular-user :db-component (test-db))
          [org1 _] (create-test-orgs)
          org-id (:id org1)
          admin-user (test-utils/gen-org-admin-user org-id :db-component (test-db))
          token (jwt/create-token admin-user)

          ;; First add a user to the org as a plain member (empty role list)
          _ (backend-org/add-member! (test-db) org-id (:id target-user) {:roles []} nil)

          resp (test-app (-> (mock/request :post "/api/actions/get-org-members")
                             (mock/content-type "application/json")
                             (mock/body (test-utils/->json {:org-id org-id}))
                             (test-utils/token-header token)))
          body (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (coll? body))

      ;; Membership now lives in the org document: get-org-users returns member
      ;; accounts augmented with their :roles (not account roles). A member
      ;; added with an empty role list is a plain member (:roles []).
      (is (some (fn [user]
                  (and (= (str (:id target-user)) (str (:id user)))
                       (= [] (:roles user))))
                body)
          "The added user should be returned as a plain member of this organization"))))

(deftest remove-user-from-org-test
  (testing "remove-member! actually drops the matching member entry"
    (let [target-user (test-utils/gen-regular-user :db-component (test-db))
          [org1 _] (create-test-orgs)
          org-id (:id org1)
          db (test-db)

          _ (backend-org/add-member! db org-id (:id target-user) {:roles []} nil)
          users-after-add (backend-org/get-org-users db org-id)

          _ (backend-org/remove-member! db org-id (:id target-user) nil)
          users-after-remove (backend-org/get-org-users db org-id)

          target-id (:id target-user)
          present? (fn [users]
                     (some #(= target-id (:id %)) users))]
      (is (present? users-after-add)
          "Target user should appear in org members after add")
      (is (not (present? users-after-remove))
          "Target user should be gone from org members after remove"))))

(deftest cross-org-update-org-data-test
  (testing "Org admin of org A cannot update org B's information"
    ;; Setup: Create two organizations
    (let [[org-a org-b] (create-test-orgs)
          org-a-id (:id org-a)
          org-b-id (:id org-b)

          ;; Create org admin for org A only
          org-a-admin (test-utils/gen-org-admin-user org-a-id :db-component (test-db))
          org-a-admin-token (jwt/create-token org-a-admin)

          ;; Updated org data with all required fields
          updated-data {:id org-b-id
                        :name "Updated Organization Name"
                        :data {:primary-contact {:phone "+358401234567"
                                                 :email "updated@example.com"
                                                 :website "https://updated.com"
                                                 :reservations-link "https://booking.updated.com"}}
                        :ptv-data {:city-codes [49]
                                   :owners ["city"]
                                   :supported-languages ["fi"]}}

          ;; Try to update org B (should fail) — org identity travels in :id
          resp-org-b (test-app (-> (mock/request :post "/api/actions/update-org")
                                   (mock/content-type "application/json")
                                   (mock/body (test-utils/->json updated-data))
                                   (test-utils/token-header org-a-admin-token)))

          ;; Try to update org A (should succeed)
          resp-org-a (test-app (-> (mock/request :post "/api/actions/update-org")
                                   (mock/content-type "application/json")
                                   (mock/body (test-utils/->json (assoc updated-data :id org-a-id)))
                                   (test-utils/token-header org-a-admin-token)))]

      ;; Assert org admin cannot update org B
      (is (= 403 (:status resp-org-b)) "Org admin should not be able to update another org's data")

      ;; Assert org admin can update org A
      (is (= 200 (:status resp-org-a)) "Org admin should be able to update their own org's data"))))

(deftest cross-org-view-users-test
  (testing "Org admin of org A cannot view users of org B"
    ;; Setup: Create two organizations
    (let [[org-a org-b] (create-test-orgs)
          org-a-id (:id org-a)
          org-b-id (:id org-b)

          ;; Create org admin for org A only
          org-a-admin (test-utils/gen-org-admin-user org-a-id :db-component (test-db))
          org-a-admin-token (jwt/create-token org-a-admin)

          ;; Try to view users in org B (should fail)
          resp-org-b (test-app (-> (mock/request :post "/api/actions/get-org-members")
                                   (mock/content-type "application/json")
                                   (mock/body (test-utils/->json {:org-id org-b-id}))
                                   (test-utils/token-header org-a-admin-token)))

          ;; Try to view users in org A (should succeed)
          resp-org-a (test-app (-> (mock/request :post "/api/actions/get-org-members")
                                   (mock/content-type "application/json")
                                   (mock/body (test-utils/->json {:org-id org-a-id}))
                                   (test-utils/token-header org-a-admin-token)))]

      ;; Assert org admin cannot view users in org B
      (is (= 403 (:status resp-org-b)) "Org admin should not be able to view users in another org")

      ;; Assert org admin can view users in org A
      (is (= 200 (:status resp-org-a)) "Org admin should be able to view users in their own org"))))

(deftest update-org-ptv-config-test
  (testing "LIPAS admin can update organization PTV configuration"
    (let [[org-a _org-b] (create-test-orgs)
          org-id (:id org-a)
          admin-user (test-utils/gen-admin-user :db-component (test-db))
          admin-token (jwt/create-token admin-user)

          ptv-config {:org-id #uuid "92374b0f-7d3c-4017-858e-666ee3ca2761"
                      :prod-org-id #uuid "d0a60c4c-89ff-4c09-a948-a2ecca780105"
                      :test-credentials {:username "API15@testi.fi"
                                         :password "APIinterfaceUser15-1015*"}
                      :city-codes [564]
                      :owners ["city" "city-main-owner"]
                      :supported-languages ["fi" "se" "en"]
                      :sync-enabled true}

          resp (test-app (-> (mock/request :post "/api/actions/update-org-ptv-config")
                             (mock/content-type "application/json")
                             (mock/body (test-utils/->json {:org-id org-id :ptv-config ptv-config}))
                             (test-utils/token-header admin-token)))]

      (is (= 200 (:status resp)) "Admin should be able to update PTV config")
      ;; Verify the config was saved
      (let [all-orgs (backend-org/all-orgs (test-db))
            updated-org (->> all-orgs
                             (filter (fn [org] (= org-id (:id org))))
                             first)
            saved-config (:ptv-data updated-org)]
        (is (= (str (:org-id ptv-config)) (:org-id saved-config)))
        (is (= (str (:prod-org-id ptv-config)) (:prod-org-id saved-config)))
        (is (= (:test-credentials ptv-config) (:test-credentials saved-config)))
        (is (= (:city-codes ptv-config) (:city-codes saved-config)))
        (is (= (:owners ptv-config) (:owners saved-config)))
        (is (= (:supported-languages ptv-config) (:supported-languages saved-config)))
        (is (= (:sync-enabled ptv-config) (:sync-enabled saved-config))))))

  (testing "Non-admin cannot update organization PTV configuration"
    (let [[org-a _org-b] (create-test-orgs)
          org-id (:id org-a)
          org-admin (test-utils/gen-org-admin-user org-id :db-component (test-db))
          org-admin-token (jwt/create-token org-admin)
          regular-user (test-utils/gen-regular-user :db-component (test-db))
          regular-token (jwt/create-token regular-user)

          ptv-config {:org-id #uuid "7b83257d-06ad-4e3b-985d-16a5c9d3fced"
                      :city-codes [91]
                      :owners ["city"]
                      :supported-languages ["fi"]
                      :sync-enabled false}

          ;; Try with org admin
          resp-org-admin (test-app (-> (mock/request :post "/api/actions/update-org-ptv-config")
                                       (mock/content-type "application/json")
                                       (mock/body (test-utils/->json {:org-id org-id :ptv-config ptv-config}))
                                       (test-utils/token-header org-admin-token)))

          ;; Try with regular user
          resp-regular (test-app (-> (mock/request :post "/api/actions/update-org-ptv-config")
                                     (mock/content-type "application/json")
                                     (mock/body (test-utils/->json {:org-id org-id :ptv-config ptv-config}))
                                     (test-utils/token-header regular-token)))]

      (is (= 403 (:status resp-org-admin)) "Org admin should not be able to update PTV config")
      (is (= 403 (:status resp-regular)) "Regular user should not be able to update PTV config")))

  (testing "Invalid PTV config data is rejected"
    (let [[org-a _org-b] (create-test-orgs)
          org-id (:id org-a)
          admin-user (test-utils/gen-admin-user :db-component (test-db))
          admin-token (jwt/create-token admin-user)

          ;; Invalid config - missing required fields
          invalid-config {:org-id "not-a-uuid" ; Should be UUID
                          :city-codes ["not-a-number"] ; Should be numbers
                          :owners ["invalid-owner-type"] ; Invalid enum value
                          :supported-languages ["xx"] ; Invalid language code
                          :sync-enabled "not-a-boolean"} ; Should be boolean

          resp (test-app (-> (mock/request :post "/api/actions/update-org-ptv-config")
                             (mock/content-type "application/json")
                             (mock/body (test-utils/->json {:org-id org-id :ptv-config invalid-config}))
                             (test-utils/token-header admin-token)))]

      (is (= 400 (:status resp)) "Invalid config should be rejected"))))

(deftest current-user-orgs-test
  (testing "Admin users see all organizations"
    (let [[org-a org-b] (create-test-orgs)
          admin-user (test-utils/gen-admin-user :db-component (test-db))
          admin-token (jwt/create-token admin-user)
          resp (test-app (-> (mock/request :post "/api/actions/get-current-user-orgs")
                             (test-utils/token-header admin-token)))
          body (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (coll? body))
      (is (>= (count body) 2) "Admin should see all organizations")
      ;; Verify both test orgs are in the response (compare string UUIDs)
      (is (some #(= (str (:id org-a)) (str (:id %))) body))
      (is (some #(= (str (:id org-b)) (str (:id %))) body))))

  (testing "PTV auditors see all organizations"
    (let [[org-a org-b] (create-test-orgs)
          ;; Create user with ptv-auditor role (not namespaced keyword)
          auditor-user (test-utils/gen-user {:db? true
                                             :db-component (test-db)
                                             :admin? false
                                             :permissions {:roles [{:role :ptv-auditor}]}})
          auditor-token (jwt/create-token auditor-user)
          resp (test-app (-> (mock/request :post "/api/actions/get-current-user-orgs")
                             (test-utils/token-header auditor-token)))
          body (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (coll? body))
      (is (>= (count body) 2) "Auditor should see all organizations")
      ;; Verify both test orgs are in the response (compare string UUIDs)
      (is (some #(= (str (:id org-a)) (str (:id %))) body))
      (is (some #(= (str (:id org-b)) (str (:id %))) body))))

  (testing "Regular users see only their assigned organizations"
    (let [[org-a org-b] (create-test-orgs)
          org-a-id (:id org-a)
          ;; Create user that's a member of org-a only
          org-member (test-utils/gen-org-admin-user org-a-id :db-component (test-db))
          member-token (jwt/create-token org-member)
          resp (test-app (-> (mock/request :post "/api/actions/get-current-user-orgs")
                             (test-utils/token-header member-token)))
          body (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (coll? body))
      ;; Should only see org-a, not org-b (compare string UUIDs)
      (is (some #(= (str org-a-id) (str (:id %))) body) "Should see org-a")
      (is (not (some #(= (str (:id org-b)) (str (:id %))) body)) "Should NOT see org-b")))

  (testing "Users with no org memberships see empty list"
    (let [_orgs (create-test-orgs)
          regular-user (test-utils/gen-regular-user :db-component (test-db))
          regular-token (jwt/create-token regular-user)
          resp (test-app (-> (mock/request :post "/api/actions/get-current-user-orgs")
                             (test-utils/token-header regular-token)))
          body (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (coll? body))
      (is (empty? body) "Regular user with no org memberships should see empty list"))))

;;; Org-admin invite: permission-bound safety tests (org-management §3.5/§10) ;;;
;;; These guarantee an org-admin can only ever hand out authority the
;;; lipas-admin defined in the catalog, scoped to their own org.

(defn- catalog-org!
  "Create an org with a role-template catalog and return its id."
  [catalog]
  (let [org (first (create-test-orgs))]
    (backend-org/update-catalog! (test-db) (:id org) catalog nil)
    (:id org)))

(def ^:private editor+ptv-catalog
  {:editor {:label "Muokkaaja" :roles [{:role "org-editor"}]}
   :ptv    {:label "PTV"       :roles [{:role "ptv-manager" :city-code [91]}]}})

(deftest catalog-validation-test
  (testing "A valid catalog is stored"
    (let [org-id (catalog-org! editor+ptv-catalog)]
      (is (contains? (:role-templates (backend-org/get-org (test-db) org-id)) :editor))))

  (testing "An unknown role name is rejected (no revision written)"
    (let [org (first (create-test-orgs))
          ex  (try (backend-org/update-catalog! (test-db) (:id org)
                                                {:bad {:roles [{:role "super-admin"}]}} nil)
                   :no-throw
                   (catch Exception e (:type (ex-data e))))]
      (is (= :invalid-catalog ex))
      (is (not (contains? (:role-templates (backend-org/get-org (test-db) (:id org))) :bad))
          "The bogus catalog must not have been persisted")))

  (testing "A structurally malformed catalog is rejected"
    (let [org (first (create-test-orgs))
          ex  (try (backend-org/update-catalog! (test-db) (:id org)
                                                {:bad {:roles 5}} nil)
                   :no-throw
                   (catch Exception e (:type (ex-data e))))]
      (is (= :invalid-catalog ex))))

  (testing "A context-scoped role missing its required key is rejected (would project org-wide)"
    (let [org (first (create-test-orgs))
          ex  (try (backend-org/update-catalog! (test-db) (:id org)
                                                ;; ptv-manager requires :city-code; omitting it
                                                ;; would grant PTV management everywhere
                                                {:ptv {:roles [{:role "ptv-manager"}]}} nil)
                   :no-throw
                   (catch Exception e (:type (ex-data e))))]
      (is (= :invalid-catalog ex))))

  (testing "An org-scoped role needs no :city-code (the org bounds it)"
    (let [org-id (catalog-org! {:images {:roles [{:role "images-manager"}]}})]
      (is (contains? (:role-templates (backend-org/get-org (test-db) org-id)) :images))))

  (testing "A present-but-empty context key is allowed (matches nothing; admin fills it later)"
    (let [org-id (catalog-org! {:ptv {:roles [{:role "ptv-manager" :city-code []}]}})]
      (is (contains? (:role-templates (backend-org/get-org (test-db) org-id)) :ptv)))))

(deftest catalog-normalized-on-save-test
  ;; F31: the backend mirrors the FE's sanitize-catalog on save, so a direct
  ;; API caller can't reintroduce the gunk the FE strips. Fails on the old
  ;; impl two ways: duplicates were stored verbatim, and the role-less {}
  ;; spec was rejected with :invalid-catalog instead of dropped.
  (testing "Duplicate role-specs are collapsed and role-less specs dropped on save"
    (let [org-id (:id (first (create-test-orgs)))
          _      (backend-org/update-catalog!
                   (test-db) org-id
                   {:editor {:label "Muokkaaja"
                             :roles [{:role "org-editor"}
                                     {:role "org-editor"} ;; exact duplicate
                                     {}]}}                ;; half-filled editor row
                   nil)
          stored (:role-templates (backend-org/get-org (test-db) org-id))]
      (is (= [{:role "org-editor"}] (get-in stored [:editor :roles]))
          "Stored catalog carries the spec exactly once; role-less spec dropped")
      (is (= "Muokkaaja" (get-in stored [:editor :label]))
          "Normalization touches only :roles — the label survives")))

  (testing "Normalization does not mask validation: a malformed :roles still 400s"
    (let [org (first (create-test-orgs))
          ex  (try (backend-org/update-catalog! (test-db) (:id org)
                                                {:bad {:roles "not-a-vector"}} nil)
                   :no-throw
                   (catch Exception e (:type (ex-data e))))]
      (is (= :invalid-catalog ex)))))

;;; --- The ceiling is lipas-admin-only (authorization, HTTP edge) -------------
;;; These guard against accidentally opening a path for an org to elevate its
;;; own permission ceiling (the role-template catalog) or take-over ceiling
;;; (`:type`/`:ownership`). They hit the real routes through `test-app`, unlike
;;; the function-level catalog tests above which call `update-catalog!` directly.

(deftest only-lipas-admin-can-set-catalog-test
  (let [[org-a _]       (create-test-orgs)
        org-id          (:id org-a)
        admin-token     (jwt/create-token (test-utils/gen-admin-user :db-component (test-db)))
        org-admin-token (jwt/create-token (test-utils/gen-org-admin-user org-id :db-component (test-db)))
        regular-token   (jwt/create-token (test-utils/gen-regular-user :db-component (test-db)))
        catalog         {:editor {:label "Muokkaaja" :roles [{:role "org-editor"}]}}
        post            (fn [token]
                          ;; transit, like the FE — the catalog is a :map-of :keyword body
                          (test-app (-> (mock/request :post "/api/actions/update-org-role-templates")
                                        (mock/content-type "application/transit+json")
                                        (mock/header "Accept" "application/transit+json")
                                        (mock/body (test-utils/->transit {:org-id org-id :role-templates catalog}))
                                        (test-utils/token-header token))))]
    (testing "LIPAS admin can set the catalog (the ceiling)"
      (is (= 200 (:status (post admin-token))))
      (is (contains? (:role-templates (backend-org/get-org (test-db) org-id)) :editor)
          "Catalog set by the lipas-admin must persist"))

    (testing "Org admin cannot set the catalog"
      (is (= 403 (:status (post org-admin-token)))))

    (testing "Regular user cannot set the catalog"
      (is (= 403 (:status (post regular-token)))))))

(deftest check-is-existing-user-endpoint-test
  ;; The invite-form existence probe is org-scoped on purpose: you may only ask
  ;; within an org you administer, so it can't be used to harvest valid emails
  ;; or enumerate the user directory. It returns ONLY a boolean.
  (let [[org-a org-b]   (create-test-orgs)
        org-id          (:id org-a)
        target          (test-utils/gen-regular-user :db-component (test-db)) ; a known account
        known-email     (:email target)
        unknown-email   "nobody-zz@example.invalid"
        admin-token     (jwt/create-token (test-utils/gen-admin-user :db-component (test-db)))
        org-admin-token (jwt/create-token (test-utils/gen-org-admin-user org-id :db-component (test-db)))
        other-org-admin (jwt/create-token (test-utils/gen-org-admin-user (:id org-b) :db-component (test-db)))
        regular-token   (jwt/create-token (test-utils/gen-regular-user :db-component (test-db)))
        check           (fn [token email]
                          (test-app (-> (mock/request :post "/api/actions/check-is-existing-user")
                                        (mock/content-type "application/json")
                                        (mock/header "Accept" "application/json")
                                        (mock/body (test-utils/->json {:org-id org-id :email email}))
                                        (test-utils/token-header token))))]
    (testing "LIPAS admin gets an accurate boolean"
      (let [hit       (check admin-token known-email)
            hit-body  (test-utils/<-json (:body hit)) ; body is a single-use stream — decode once
            miss      (check admin-token unknown-email)
            miss-body (test-utils/<-json (:body miss))]
        (is (= 200 (:status hit)))
        (is (true? (:exists hit-body)))
        (is (= 200 (:status miss)))
        (is (false? (:exists miss-body)) "Unknown email must report not-existing")
        (is (= #{:exists} (set (keys hit-body)))
            "Response must leak nothing beyond the boolean")))

    (testing "Org admin may probe within their own org"
      (let [resp (check org-admin-token known-email)]
        (is (= 200 (:status resp)))
        (is (true? (:exists (test-utils/<-json (:body resp)))))))

    (testing "An admin of a DIFFERENT org cannot probe this org (no cross-org harvesting)"
      (is (= 403 (:status (check other-org-admin known-email)))))

    (testing "A non-member cannot probe at all"
      (is (= 403 (:status (check regular-token known-email)))))))

(deftest org-admin-cannot-change-type-or-ownership-test
  (testing "Org admin's :type/:ownership edits are ignored; lipas-admin's persist"
    (let [[org-a _]       (create-test-orgs)
          org-id          (:id org-a)
          ;; A lipas-admin first sets a real ownership rule + type — the ceiling.
          admin-token     (jwt/create-token (test-utils/gen-admin-user :db-component (test-db)))
          org-admin-token (jwt/create-token (test-utils/gen-org-admin-user org-id :db-component (test-db)))
          update-org      (fn [token body]
                            (test-app (-> (mock/request :post "/api/actions/update-org")
                                          (mock/content-type "application/json")
                                          (mock/body (test-utils/->json body))
                                          (test-utils/token-header token))))
          base            {:id org-id :name "Helsinki"}
          _               (update-org admin-token (assoc base
                                                         :type "city"
                                                         :ownership {:city-codes [91] :owners ["city"]}))
          before          (backend-org/get-org (test-db) org-id)

          ;; Org admin now tries to widen the ceiling while renaming the org.
          resp-org-admin  (update-org org-admin-token
                                      {:id org-id
                                       :name "Org-admin renamed this"
                                       :type "state"
                                       :ownership {:city-codes [999] :owners ["state"]}})
          after-org-admin (backend-org/get-org (test-db) org-id)]

      ;; The request succeeds and the allowed field (name) is written...
      (is (= 200 (:status resp-org-admin)))
      (is (= "Org-admin renamed this" (:name after-org-admin)))
      ;; ...but the ceiling fields are unchanged — the attempted values did NOT take.
      (is (= (:type before) (:type after-org-admin))
          "Org admin must not be able to change the org type")
      (is (not= "state" (:type after-org-admin)))
      (is (= (:ownership before) (:ownership after-org-admin))
          "Org admin must not be able to widen the ownership rule")
      (is (not= [999] (:city-codes (:ownership after-org-admin))))

      ;; A lipas-admin, by contrast, may change them.
      (let [resp-admin  (update-org admin-token {:id org-id
                                                 :name "Helsinki"
                                                 :type "state"
                                                 :ownership {:city-codes [49] :owners ["state"]}})
            after-admin (backend-org/get-org (test-db) org-id)]
        (is (= 200 (:status resp-admin)))
        (is (= "state" (:type after-admin)))
        (is (= [49] (:city-codes (:ownership after-admin))))
        (is (= ["state"] (:owners (:ownership after-admin))))))))

(deftest org-admin-invite-catalog-bound-test
  (testing "An assignment within the catalog is accepted"
    (let [org-id (catalog-org! editor+ptv-catalog)
          user   (test-utils/gen-regular-user :db-component (test-db))
          _      (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                          {:email (:email user) :roles ["editor"]}
                                          nil "http://login")
          member (->> (backend-org/get-org-users (test-db) org-id)
                      (filter #(= (str (:id user)) (str (:id %)))) first)]
      (is (= ["editor"] (:roles member)))))

  (testing "An out-of-catalog template is rejected"
    (let [org-id (catalog-org! editor+ptv-catalog)
          user   (test-utils/gen-regular-user :db-component (test-db))
          ex     (try (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                               {:email (:email user) :roles ["editor" "not-in-catalog"]}
                                               nil "http://login")
                      :no-throw
                      (catch Exception e (:type (ex-data e))))]
      (is (= :roles-outside-catalog ex))
      (is (empty? (backend-org/get-org-users (test-db) org-id))
          "No member should have been added when the assignment is rejected")))

  (testing "Even a forged out-of-catalog assignment yields no derived role (structural ceiling)"
    (let [org-id (catalog-org! editor+ptv-catalog)
          ;; Project an assignment that names a template NOT in the catalog.
          roles  (backend-org/derive-org-roles
                   "u1"
                   [{:id org-id
                     :role-templates editor+ptv-catalog
                     :members [{:user-id "u1" :roles ["forged" "editor"]}]}])
          role-ks (set (map :role roles))]
      ;; "editor" expands; "forged" vanishes. No :users/manage or other escalation.
      (is (contains? role-ks "org-editor"))
      (is (contains? role-ks "org-user"))
      (is (not-any? #{"admin" "users-manage" "forged"} role-ks)))))

(deftest org-admin-cannot-invite-into-other-org-test
  (testing "An org-admin of org A cannot invite into org B (endpoint authz)"
    (let [org-a   (catalog-org! editor+ptv-catalog)
          org-b   (catalog-org! editor+ptv-catalog)
          a-admin (test-utils/gen-org-admin-user org-a :db-component (test-db))
          token   (jwt/create-token a-admin)
          invitee (test-utils/gen-regular-user :db-component (test-db))
          resp    (test-app (-> (mock/request :post "/api/actions/invite-org-member")
                                (mock/json-body {:org-id org-b
                                                 :email (:email invitee)
                                                 :roles ["editor"]
                                                 :login-url "https://localhost/login"})
                                (test-utils/token-header token)))]
      (is (= 403 (:status resp)) "Cross-org invite must be forbidden")
      (is (empty? (backend-org/get-org-users (test-db) org-b))
          "No member added to the foreign org"))))

(deftest invited-member-derived-roles-exact-test
  (testing "A member's derived roles are exactly their catalog templates — no escalation, no foreign org"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          other   (catalog-org! editor+ptv-catalog)
          user    (test-utils/gen-regular-user :db-component (test-db))
          _       (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                           {:email (:email user) :roles ["editor"]}
                                           nil "http://login")
          derived (backend-org/derive-user-org-roles (test-db) (:id user))
          role-ks (set (map :role derived))
          org-ids (set (mapcat #(map str (:org-id %)) (filter :org-id derived)))]
      (is (= #{"org-user" "org-editor"} role-ks)
          "Exactly the membership role + the editor template role")
      (is (not (contains? role-ks "users-manage")))
      (is (= #{(str org-id)} org-ids) "All org-scoped roles are scoped to this org only")
      (is (not (contains? org-ids (str other))) "No roles leak to a foreign org"))))

(deftest org-admin-invite-new-account-test
  (testing "Inviting an unknown email creates an active account and sends the invitation email"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          emailer (test-utils/create-test-emailer)
          email   (str "invitee-" (System/currentTimeMillis) "@example.com")
          result  (core/invite-org-member! (test-db) emailer org-id
                                           {:email email :roles ["editor"]}
                                           nil "http://localhost/login")
          account (core/get-user (test-db) email)
          sent    @(:sent-emails emailer)]
      (is (:new-account? result))
      (is (some? account) "A new account is created for the invitee")
      (is (= "active" (:status account)))
      (is (= 1 (count sent)) "Exactly one invitation email is sent")
      (is (= email (:to (first sent))))
      ;; the new account is a member with the assigned template
      (is (= ["editor"] (->> (backend-org/get-org-users (test-db) org-id)
                             (filter #(= (str (:id account)) (str (:id %)))) first :roles))))))

(deftest org-admin-invite-guesses-name-test
  ;; Fictional addresses only (GDPR).
  (let [org-id (catalog-org! editor+ptv-catalog)
        ts     (System/currentTimeMillis)
        invite (fn [email]
                 (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                          {:email email :roles []}
                                          nil "http://localhost/login")
                 (:user-data (core/get-user (test-db) email)))]
    (testing "A new firstname.lastname@ account gets a name guessed from the email"
      (is (= {:firstname "Maija" :lastname "Esimerkki"}
             (-> (invite (str "maija.esimerkki" ts "@kunta.example"))
                 (select-keys [:firstname :lastname])))))
    (testing "A one-word address gets no name"
      (is (empty? (select-keys (invite (str "kirjaamo" ts "@kunta.example"))
                               [:firstname :lastname]))))
    (testing "An existing account's name is never overwritten"
      (let [user (test-utils/gen-regular-user :db-component (test-db))]
        (invite (:email user))
        (is (= (:user-data user) (:user-data (core/get-user (test-db) (:email user)))))))))

(deftest org-admin-invite-existing-account-magic-link-test
  (testing "Inviting an EXISTING account sends a one-click magic login link (token in URL)"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          emailer (test-utils/create-test-emailer)
          user    (test-utils/gen-regular-user :db-component (test-db))
          result  (core/invite-org-member! (test-db) emailer org-id
                                           {:email (:email user) :roles ["editor"]}
                                           nil "https://localhost/login")
          sent    @(:sent-emails emailer)
          email   (first sent)]
      (is (false? (:new-account? result)) "Existing account, not newly created")
      (is (= 1 (count sent)) "Exactly one email is sent")
      (is (= (:email user) (:to email)))
      (is (re-find #"https://localhost/login\?token=" (:plain email))
          "Plain body carries a magic login link with a token")
      (is (re-find #"token=" (:html email))
          "HTML body carries the magic login link too"))))

;;; --- Unified :roles model: baseline, reserved admin, ceiling, endpoint -------

(defn- privileged?
  "Does a member with `member-roles` (the document `:roles` list) hold
  `privilege` in `org-id`'s context once their roles are projected & conformed?"
  [org-id catalog member-roles privilege]
  (let [derived (backend-org/derive-org-roles
                  "u1" [{:id org-id :role-templates catalog
                         :members [{:user-id "u1" :roles member-roles}]}])
        user    {:permissions {:roles (roles/conform-roles derived)}}]
    (roles/check-privilege user {:org-id #{(str org-id)}} privilege)))

(deftest membership-baseline-test
  (testing "Any member — even with :roles [] — gets the :org/member baseline, not :org/manage"
    (let [org-id (catalog-org! editor+ptv-catalog)]
      (is (privileged? org-id editor+ptv-catalog [] :org/member)
          "An empty role list still views the org (membership ⟺ :org/member)")
      (is (not (privileged? org-id editor+ptv-catalog [] :org/manage))
          "A plain member cannot manage the org"))))

(deftest reserved-admin-grants-manage-test
  (testing "The reserved \"admin\" role projects org-admin (:org/manage + :org/member)"
    (let [org-id (catalog-org! editor+ptv-catalog)]
      (is (privileged? org-id editor+ptv-catalog ["admin"] :org/manage))
      (is (privileged? org-id editor+ptv-catalog ["admin"] :org/member)))))

(deftest roles-ceiling-test
  (testing "A role key in neither the reserved set nor the catalog expands to nothing"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          derived (backend-org/derive-org-roles
                    "u1" [{:id org-id :role-templates editor+ptv-catalog
                           :members [{:user-id "u1" :roles ["bogus"]}]}])
          role-ks (set (map :role derived))]
      ;; only the baseline survives; "bogus" vanishes
      (is (= #{"org-user"} role-ks)))))

(deftest catalog-edit-cannot-strip-admin-test
  (testing "Wiping every data role from the catalog never removes a member's reserved :admin"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          member  (test-utils/gen-regular-user :db-component (test-db))
          _       (backend-org/add-member! (test-db) org-id (:id member)
                                           {:roles ["admin" "editor"]} nil)
          ;; lipas-admin wholesale-replaces the catalog with an empty one
          _       (backend-org/update-catalog! (test-db) org-id {} nil)
          derived (backend-org/derive-user-org-roles (test-db) (:id member))
          role-ks (set (map :role derived))]
      (is (contains? role-ks "org-admin") "admin survives a catalog wipe")
      (is (not (contains? role-ks "org-editor")) "the data role (editor) is gone with the catalog")
      (is (contains? role-ks "org-user") "baseline still present"))))

(deftest set-org-member-roles-endpoint-test
  (testing "set-org-member-roles replaces a member's whole role list (org-admin only)"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          admin   (test-utils/gen-org-admin-user org-id :db-component (test-db))
          token   (jwt/create-token admin)
          member  (test-utils/gen-regular-user :db-component (test-db))
          _       (backend-org/add-member! (test-db) org-id (:id member) {:roles ["editor"]} nil)
          call    (fn [roles]
                    (test-app (-> (mock/request :post "/api/actions/set-org-member-roles")
                                  (mock/json-body {:org-id org-id :user-id (:id member) :roles roles})
                                  (test-utils/token-header token))))
          roles-of (fn [] (->> (backend-org/get-org-users (test-db) org-id)
                               (filter #(= (str (:id member)) (str (:id %)))) first :roles))]
      (is (= 200 (:status (call ["admin" "ptv"]))))
      (is (= #{"admin" "ptv"} (set (roles-of))) "roles replaced wholesale")
      (testing "an out-of-catalog role is rejected (400) and leaves roles untouched"
        (is (= 400 (:status (call ["editor" "not-in-catalog"]))))
        (is (= #{"admin" "ptv"} (set (roles-of))))))))

(deftest invite-plain-member-and-first-admin-test
  (testing "Invite with :roles [] makes a plain member (only :org/member)"
    (let [org-id (catalog-org! editor+ptv-catalog)
          user   (test-utils/gen-regular-user :db-component (test-db))
          _      (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                          {:email (:email user) :roles []}
                                          nil "http://login")
          derived (backend-org/derive-user-org-roles (test-db) (:id user))]
      (is (= #{"org-user"} (set (map :role derived))))))
  (testing "Invite with :roles [\"admin\"] creates a first admin in one step"
    (let [org-id (catalog-org! editor+ptv-catalog)
          user   (test-utils/gen-regular-user :db-component (test-db))
          _      (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                          {:email (:email user) :roles ["admin"]}
                                          nil "http://login")
          derived (backend-org/derive-user-org-roles (test-db) (:id user))]
      (is (contains? (set (map :role derived)) "org-admin")))))

(deftest org-takeover-approve-test
  (testing "Approving a take-over claims the matching sites via append-only revisions"
    (let [admin   (test-utils/gen-admin-user :db-component (test-db))
          org     (first (create-test-orgs))
          org-id  (:id org)
          ;; org owns city 91, ownertype "city"
          _       (backend-org/update-org! (test-db) org-id
                                           (assoc (backend-org/get-org (test-db) org-id)
                                                  :type "city"
                                                  :ownership {:city-codes [91] :owners ["city"]})
                                           nil)
          ;; a matching site (city 91, owner "city") and a non-matching one (owner "state")
          match-id    9990001
          nomatch-id  9990002
          mk-site (fn [lid owner]
                    (-> (test-utils/gen-sports-site)
                        (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid :owner owner)
                        (assoc-in [:location :city :city-code] 91)))
          _ (core/upsert-sports-site!* (test-db) admin (mk-site match-id "city"))
          _ (core/upsert-sports-site!* (test-db) admin (mk-site nomatch-id "state"))
          ;; request + approve
          req     (org-takeover/create-request! (test-db) org-id (:id admin))
          result  (org-takeover/approve! (test-db) (test-search) (:id req) admin)
          claimed (core/get-sports-site (test-db) match-id)
          untouched (core/get-sports-site (test-db) nomatch-id)]
      (is (= "approved" (:status result)))
      (is (pos? (:sites-claimed result)))
      (is (= (str org-id) (str (:owner-org-id claimed))) "Matching site is now owned by the org")
      (is (= "city" (:owner claimed)) "Owner enum locked to the org type's owner")
      ;; acting_org_id is persisted on the revision (audit), read from the table
      ;; directly (it is intentionally not surfaced via the current-snapshot view)
      (is (= (str org-id)
             (str (:acting-org-id
                    (jdbc/execute-one! (test-db)
                                       ["SELECT acting_org_id FROM sports_site
                                        WHERE lipas_id=? ORDER BY event_date DESC, created_at DESC LIMIT 1"
                                        match-id]
                                       {:builder-fn rs/as-unqualified-kebab-maps}))))
          "Revision records the acting org on behalf of which the edit was made")
      (is (nil? (:owner-org-id untouched)) "Non-matching site (owner 'state') is untouched")
      ;; request is marked decided
      (is (= "approved" (:status (org-takeover/get-request (test-db) (:id req)))))
      ;; re-approving the same (already-approved) request is rejected, not re-run
      (is (= :invalid-takeover-state
             (try (org-takeover/approve! (test-db) (test-search) (:id req) admin)
                  :no-throw
                  (catch Exception e (:type (ex-data e)))))
          "A decided request cannot be approved again")
      ;; ...and denying a decided request is likewise rejected
      (is (= :invalid-takeover-state
             (try (org-takeover/deny! (test-db) (:id req) admin)
                  :no-throw
                  (catch Exception e (:type (ex-data e)))))))))

(deftest reclaim-org-sites-endpoint-test
  (testing "LIPAS admin reclaims matching sites in one step (no approval queue)"
    (let [admin   (test-utils/gen-admin-user :db-component (test-db))
          token   (jwt/create-token admin)
          org     (first (create-test-orgs))
          org-id  (:id org)
          _       (backend-org/update-org! (test-db) org-id
                                           (assoc (backend-org/get-org (test-db) org-id)
                                                  :type "city"
                                                  :ownership {:city-codes [91] :owners ["city"]})
                                           nil)
          match-id 9995001
          mk-site (fn [lid owner]
                    (-> (test-utils/gen-sports-site)
                        (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid :owner owner)
                        (assoc-in [:location :city :city-code] 91)))
          _       (core/upsert-sports-site!* (test-db) admin (mk-site match-id "city"))
          resp    (test-app (-> (mock/request :post "/api/actions/reclaim-org-sites")
                                (mock/json-body {:org-id org-id})
                                (test-utils/token-header token)))
          body    (test-utils/safe-parse-json resp)
          claimed (core/get-sports-site (test-db) match-id)]
      (is (= 200 (:status resp)))
      (is (= "approved" (:status body)))
      (is (pos? (:sites-claimed body)) "At least the matching site is claimed")
      (is (= (str org-id) (str (:owner-org-id claimed))) "Matching site is owned by the org")))

  (testing "A non-lipas-admin cannot reclaim (403)"
    (let [org     (first (create-test-orgs))
          org-id  (:id org)
          ;; org-admin has :org/manage but not :org/admin (lipas-admin)
          oa      (test-utils/gen-org-admin-user org-id :db-component (test-db))
          token   (jwt/create-token oa)
          resp    (test-app (-> (mock/request :post "/api/actions/reclaim-org-sites")
                                (mock/json-body {:org-id org-id})
                                (test-utils/token-header token)))]
      (is (= 403 (:status resp)) "Direct reclaim is lipas-admin only"))))

(deftest reclaim-idempotent-test
  (testing "Re-running a reclaim only claims not-yet-owned sites (no redundant revisions)"
    (let [admin    (test-utils/gen-admin-user :db-component (test-db))
          org      (first (create-test-orgs))
          org-id   (:id org)
          _        (backend-org/update-org! (test-db) org-id
                                            (assoc (backend-org/get-org (test-db) org-id)
                                                   :type "city"
                                                   :ownership {:city-codes [91] :owners ["city"]})
                                            nil)
          lid      9996001
          _        (core/upsert-sports-site!* (test-db) admin
                                              (-> (test-utils/gen-sports-site)
                                                  (assoc :event-date (utils/timestamp) :status "active"
                                                         :lipas-id lid :owner "city")
                                                  (assoc-in [:location :city :city-code] 91)))
          rev-count (fn [] (:n (jdbc/execute-one! (test-db)
                                                  ["SELECT count(*) AS n FROM sports_site WHERE lipas_id=?" lid]
                                                  {:builder-fn rs/as-unqualified-kebab-maps})))
          ;; first reclaim
          r1       (org-takeover/reclaim-now! (test-db) (test-search) org-id admin)
          revs-after-1 (rev-count)
          ;; second reclaim — nothing left to claim
          preview2 (org-takeover/preview (test-db) org-id)
          r2       (org-takeover/reclaim-now! (test-db) (test-search) org-id admin)
          revs-after-2 (rev-count)]
      (is (pos? (:sites-claimed r1)) "First run claims the matching site")
      (is (zero? (:count preview2)) "Preview shows nothing left to claim after a full claim")
      (is (empty? (:sites preview2)))
      (is (zero? (:sites-claimed r2)) "Second run claims nothing (already owned)")
      (is (= revs-after-1 revs-after-2)
          "No new revision is written for the already-claimed site on re-run")
      (is (= (str org-id) (str (:owner-org-id (core/get-sports-site (test-db) lid))))
          "Site remains owned by the org"))))

;;; Curated subset take-over (F39, Uuvi case) — the request stores the
;;; explicitly selected lipas-ids (validated ⊆ rule matches) and approval
;;; applies EXACTLY that snapshot, never a rule re-run. ;;;

(defn- takeover-org!
  "Test org with type 'city' and ownership rule {city 91, owner 'city'}."
  []
  (let [org-id (:id (first (create-test-orgs)))]
    (backend-org/update-org! (test-db) org-id
                             (assoc (backend-org/get-org (test-db) org-id)
                                    :type "city"
                                    :ownership {:city-codes [91] :owners ["city"]})
                             nil)
    org-id))

(defn- rule-matching-site!
  "Site matching takeover-org!'s rule (city 91, owner enum). Returns lipas-id."
  [admin lipas-id & {:keys [owner] :or {owner "city"}}]
  (core/upsert-sports-site!* (test-db) admin
                             (-> (test-utils/gen-sports-site)
                                 (assoc :event-date (utils/timestamp) :status "active"
                                        :lipas-id lipas-id :owner owner)
                                 (assoc-in [:location :city :city-code] 91)))
  lipas-id)

(deftest takeover-subset-claim-test
  (testing "Approval claims exactly the curated subset; deselected matches stay untouched"
    (let [admin   (test-utils/gen-admin-user :db-component (test-db))
          org-id  (takeover-org!)
          [a b c] (mapv #(rule-matching-site! admin %) [9997001 9997002 9997003])
          req     (org-takeover/create-request! (test-db) org-id (:id admin) :lipas-ids [a b])
          ;; the approver's preview resolves the STORED selection, not the rule
          pre     (org-takeover/request-preview (test-db) (:id req))
          result  (org-takeover/approve! (test-db) (test-search) (:id req) admin)]
      (is (= [a b] (:lipas-ids req)) "The request stores the explicit selection")
      (is (= 2 (:count pre) (:requested-count pre)))
      (is (= #{a b} (set (map :lipas-id (:sites pre))))
          "Approver's preview shows the stored selection only")
      (is (= 2 (:sites-claimed result)))
      (is (zero? (:sites-skipped result)))
      (doseq [lid [a b]]
        (is (= (str org-id) (str (:owner-org-id (core/get-sports-site (test-db) lid))))
            "Selected site is owned by the org")
        (is (= "city" (:owner (core/get-sports-site (test-db) lid)))
            "Owner enum locked to the org type's owner"))
      (is (nil? (:owner-org-id (core/get-sports-site (test-db) c)))
          "Deselected matching site is untouched")
      ;; a deselected site is not a remembered exclusion — it simply reappears
      ;; as claimable in the next preview
      (is (= [c] (mapv :lipas-id (:sites (org-takeover/preview (test-db) org-id))))))))

(deftest takeover-subset-validation-test
  (testing "A selection containing an id outside the rule's matches is rejected whole"
    (let [admin    (test-utils/gen-admin-user :db-component (test-db))
          org-id   (takeover-org!)
          a        (rule-matching-site! admin 9997101)
          ;; same city but owner 'state' → not a rule match
          outsider (rule-matching-site! admin 9997102 :owner "state")
          req-count (fn [] (:n (jdbc/execute-one! (test-db)
                                                  ["SELECT count(*) AS n FROM org_takeover_request WHERE org_id=?" org-id]
                                                  {:builder-fn rs/as-unqualified-kebab-maps})))
          before   (req-count)
          ex-data* (try (org-takeover/create-request! (test-db) org-id (:id admin)
                                                      :lipas-ids [a outsider])
                        nil
                        (catch Exception e (ex-data e)))]
      (is (= :invalid-selection (:type ex-data*)))
      (is (= [outsider] (:invalid-lipas-ids ex-data*)) "The offending ids are reported")
      (is (= before (req-count)) "No request row is stored")))
  (testing "The endpoint maps :invalid-selection to 400"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          token  (jwt/create-token admin)
          org-id (takeover-org!)
          resp   (test-app (-> (mock/request :post "/api/actions/request-org-takeover")
                               (mock/json-body {:org-id org-id :lipas-ids [123456789]})
                               (test-utils/token-header token)))]
      (is (= 400 (:status resp)))
      (is (= "invalid-selection" (:type (test-utils/safe-parse-json resp)))))))

(deftest takeover-snapshot-closes-drift-test
  (testing "Approval applies the request-time snapshot — a site that started matching after the request is NOT claimed"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          org-id (takeover-org!)
          a      (rule-matching-site! admin 9997201)
          ;; full-rule request (no explicit selection) snapshots the matches
          req    (org-takeover/create-request! (test-db) org-id (:id admin))
          ;; d starts matching only AFTER the request was made
          d      (rule-matching-site! admin 9997202)
          result (org-takeover/approve! (test-db) (test-search) (:id req) admin)]
      (is (= [a] (:lipas-ids req)) "Full-rule request snapshots the request-time matches")
      (is (= 1 (:sites-claimed result)))
      (is (= (str org-id) (str (:owner-org-id (core/get-sports-site (test-db) a)))))
      (is (nil? (:owner-org-id (core/get-sports-site (test-db) d)))
          "The post-request site is not silently claimed (drift closed)")
      (is (= [d] (mapv :lipas-id (:sites (org-takeover/preview (test-db) org-id))))
          "…but it shows up as claimable in the next preview"))))

(deftest takeover-subset-idempotent-test
  (testing "A selected site already owned by the org at approval time is skipped (no duplicate revision)"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          org-id (takeover-org!)
          a      (rule-matching-site! admin 9997301)
          b      (rule-matching-site! admin 9997302)
          req    (org-takeover/create-request! (test-db) org-id (:id admin) :lipas-ids [a b])
          ;; a gets claimed between request and approval (e.g. by a direct edit)
          _      (core/upsert-sports-site!* (test-db) admin
                                            (assoc (core/get-sports-site (test-db) a)
                                                   :event-date (utils/timestamp)
                                                   :owner-org-id (str org-id)))
          rev-count (fn [lid] (:n (jdbc/execute-one! (test-db)
                                                     ["SELECT count(*) AS n FROM sports_site WHERE lipas_id=?" lid]
                                                     {:builder-fn rs/as-unqualified-kebab-maps})))
          a-revs (rev-count a)
          result (org-takeover/approve! (test-db) (test-search) (:id req) admin)]
      (is (= 1 (:sites-claimed result)) "Only the not-yet-owned site is claimed")
      (is (= 1 (:sites-skipped result)) "The already-owned site is reported as skipped")
      (is (= a-revs (rev-count a)) "No redundant revision for the already-owned site")
      (is (= (str org-id) (str (:owner-org-id (core/get-sports-site (test-db) b))))))))

(deftest takeover-missing-site-skipped-test
  (testing "A selected site deleted between request and approval is skipped; the rest are claimed"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          org-id (takeover-org!)
          a      (rule-matching-site! admin 9997401)
          b      (rule-matching-site! admin 9997402)
          req    (org-takeover/create-request! (test-db) org-id (:id admin) :lipas-ids [a b])
          ;; b vanishes before the decision
          _      (jdbc/execute! (test-db) ["DELETE FROM sports_site WHERE lipas_id=?" b])
          result (org-takeover/approve! (test-db) (test-search) (:id req) admin)]
      (is (= "approved" (:status result)) "Approval succeeds for the remaining sites")
      (is (= 1 (:sites-claimed result)))
      (is (= 1 (:sites-skipped result)) "The missing site is reported as skipped")
      (is (= (str org-id) (str (:owner-org-id (core/get-sports-site (test-db) a))))))))

(deftest takeover-request-preview-endpoint-test
  (testing "The approver's preview endpoint returns the stored selection (count + lightweight rows)"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          token  (jwt/create-token admin)
          org-id (takeover-org!)
          [a b]  (mapv #(rule-matching-site! admin %) [9997501 9997502])
          _      (rule-matching-site! admin 9997503) ;; matches but not selected
          req    (org-takeover/create-request! (test-db) org-id (:id admin) :lipas-ids [a b])
          resp   (test-app (-> (mock/request :post "/api/actions/preview-org-takeover-request")
                               (mock/json-body {:request-id (:id req)})
                               (test-utils/token-header token)))
          body   (test-utils/safe-parse-json resp)]
      (is (= 200 (:status resp)))
      (is (= 2 (:count body) (:requested-count body)))
      (is (= #{a b} (set (map :lipas-id (:sites body)))))
      (is (every? #(and (:name %) (:current-owner %)) (:sites body))
          "Rows carry the lightweight name + current owner shape"))))

(deftest takeover-contested-preview-test
  (testing "A rule match owned by ANOTHER org is flagged with the current owner org in previews"
    (let [admin    (test-utils/gen-admin-user :db-component (test-db))
          org-id   (takeover-org!)                     ;; the claimer
          other    (first (create-test-orgs))          ;; the current owner
          other-id (:id other)
          a        (rule-matching-site! admin 9997601) ;; un-owned legacy match
          b        (rule-matching-site! admin 9997602) ;; owned by `other`
          _        (core/upsert-sports-site!* (test-db) admin
                                              (assoc (core/get-sports-site (test-db) b)
                                                     :event-date (utils/timestamp)
                                                     :owner-org-id (str other-id)))
          pre      (org-takeover/preview (test-db) org-id)
          by-id    (into {} (map (juxt :lipas-id identity)) (:sites pre))]
      (is (nil? (:current-owner-org-id (get by-id a)))
          "An un-owned legacy site carries no current-owner-org")
      (is (= (str other-id) (:current-owner-org-id (get by-id b)))
          "A contested site carries the current owner's org id")
      (is (= (:name other) (:current-owner-org-name (get by-id b)))
          "…resolved to the org's name, so the claim is visibly a transfer away")
      ;; the approver's stored-request preview carries the same flags
      (let [req  (org-takeover/create-request! (test-db) org-id (:id admin) :lipas-ids [a b])
            rpre (org-takeover/request-preview (test-db) (:id req))
            rby  (into {} (map (juxt :lipas-id identity)) (:sites rpre))]
        (is (= (str other-id) (:current-owner-org-id (get rby b))))
        (is (= (:name other) (:current-owner-org-name (get rby b))))))))

;;; Release — an org gives up ownership of its sites (the inverse of a
;;; take-over; authority-shedding, so self-service for the org admin) ;;;

(deftest release-org-sites-test
  (testing "Org admin releases owned sites: ownership + edit-grants cleared, owner relabeled when given"
    (let [admin    (test-utils/gen-admin-user :db-component (test-db))
          org-id   (takeover-org!)
          other-id (:id (first (create-test-orgs)))
          oa       (test-utils/gen-org-admin-user org-id :db-component (test-db))
          token    (jwt/create-token oa)
          [a b]    (mapv #(rule-matching-site! admin %) [9998001 9998002])
          foreign  (rule-matching-site! admin 9998003)
          ;; the org owns a (with a cross-org grant) and b; `foreign` belongs to another org
          _        (org-takeover/reclaim-now! (test-db) (test-search) org-id admin :lipas-ids [a b])
          _        (core/upsert-sports-site!* (test-db) admin
                                              (assoc (core/get-sports-site (test-db) a)
                                                     :event-date (utils/timestamp)
                                                     :edit-grants [(str other-id)]))
          _        (core/upsert-sports-site!* (test-db) admin
                                              (assoc (core/get-sports-site (test-db) foreign)
                                                     :event-date (utils/timestamp)
                                                     :owner-org-id (str other-id)))
          pre-resp (test-app (-> (mock/request :post "/api/actions/preview-org-release")
                                 (mock/json-body {:org-id org-id :lipas-ids [a b foreign]})
                                 (test-utils/token-header token)))
          pre      (test-utils/safe-parse-json pre-resp)
          resp     (test-app (-> (mock/request :post "/api/actions/release-org-sites")
                                 (mock/json-body {:org-id org-id :lipas-ids [a b foreign]
                                                  :owner "registered-association"})
                                 (test-utils/token-header token)))
          body     (test-utils/safe-parse-json resp)
          a'       (core/get-sports-site (test-db) a)
          b'       (core/get-sports-site (test-db) b)
          f'       (core/get-sports-site (test-db) foreign)]
      (is (= 200 (:status pre-resp)))
      (is (= 2 (:count pre)) "Preview includes only the sites the org owns")
      (is (= 3 (:requested-count pre)) "…and reports the stale selection rows")
      (is (= 1 (:edit-grants-dropped pre)) "Grants to be dropped are counted")
      (is (= 200 (:status resp)))
      (is (= 2 (:sites-released body)))
      (is (= 1 (:sites-skipped body)) "The foreign-owned site is skipped, not touched")
      (doseq [s [a' b']]
        (is (nil? (:owner-org-id s)) "Ownership cleared")
        (is (nil? (:edit-grants s)) "The owner's grants go with the owner")
        (is (= "registered-association" (:owner s)) "Owner enum relabeled as chosen"))
      (is (= (str other-id) (str (:owner-org-id f'))) "Another org's site is untouched")
      ;; the release revision records the acting org (audit)
      (is (= (str org-id)
             (str (:acting-org-id
                    (jdbc/execute-one! (test-db)
                                       ["SELECT acting_org_id FROM sports_site
                                        WHERE lipas_id=? ORDER BY event_date DESC, created_at DESC LIMIT 1" a]
                                       {:builder-fn rs/as-unqualified-kebab-maps}))))))))

(deftest release-keeps-owner-enum-test
  (testing "Without :owner the released site keeps its current owner enum"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          org-id (takeover-org!)
          a      (rule-matching-site! admin 9998101)
          _      (org-takeover/reclaim-now! (test-db) (test-search) org-id admin :lipas-ids [a])
          result (org-takeover/release! (test-db) (test-search) org-id admin :lipas-ids [a])
          a'     (core/get-sports-site (test-db) a)]
      (is (= 1 (:sites-released result)))
      (is (nil? (:owner-org-id a')))
      (is (= "city" (:owner a')) "The org-type-implied enum stays unless relabeled"))))

(deftest release-foreign-org-admin-403-test
  (testing "An admin of ANOTHER org cannot release this org's sites"
    (let [admin    (test-utils/gen-admin-user :db-component (test-db))
          org-id   (takeover-org!)
          other-id (:id (first (create-test-orgs)))
          oa-other (test-utils/gen-org-admin-user other-id :db-component (test-db))
          token    (jwt/create-token oa-other)
          a        (rule-matching-site! admin 9998201)
          _        (org-takeover/reclaim-now! (test-db) (test-search) org-id admin :lipas-ids [a])
          resp     (test-app (-> (mock/request :post "/api/actions/release-org-sites")
                                 (mock/json-body {:org-id org-id :lipas-ids [a]})
                                 (test-utils/token-header token)))]
      (is (= 403 (:status resp)))
      (is (= (str org-id) (str (:owner-org-id (core/get-sports-site (test-db) a))))
          "Ownership is untouched")))
  (testing "A plain member of the org cannot release either (:org/manage required)"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          org-id (takeover-org!)
          member (test-utils/gen-org-user org-id :db-component (test-db))
          token  (jwt/create-token member)
          a      (rule-matching-site! admin 9998301)
          _      (org-takeover/reclaim-now! (test-db) (test-search) org-id admin :lipas-ids [a])
          resp   (test-app (-> (mock/request :post "/api/actions/release-org-sites")
                               (mock/json-body {:org-id org-id :lipas-ids [a]})
                               (test-utils/token-header token)))]
      (is (= 403 (:status resp))))))

;;; Phase C — dashboard read endpoints (org-sites, site-editors, history) ;;;

(deftest org-history-test
  (testing "get-history returns append-only revisions with computed diffs"
    (let [org     (first (create-test-orgs))
          org-id  (:id org)
          _       (backend-org/update-org! (test-db) org-id
                                           (assoc (backend-org/get-org (test-db) org-id)
                                                  :name "Renamed Org")
                                           nil)
          history (backend-org/get-history (test-db) org-id)]
      (is (>= (count history) 2) "Create + rename ⇒ at least two revisions")
      (is (= "Renamed Org" (:name (backend-org/get-org (test-db) org-id))))
      (is (some #(= ["name" "Renamed Org"] ((juxt :change :to) %))
                (mapcat :changes history))
          "A revision records the name change")
      (is (= [{:change "created"}] (:changes (last history)))
          "The first revision is recorded as creation"))))

(deftest org-history-resolves-member-emails-test
  (testing "Member user-ids in the audit diff resolve to emails, not raw UUIDs"
    (let [org-id   (catalog-org! editor+ptv-catalog)
          member   (test-utils/gen-regular-user :db-component (test-db))
          _        (backend-org/add-member! (test-db) org-id (:id member)
                                            {:roles ["editor"]} nil)
          add-line (->> (backend-org/get-history (test-db) org-id)
                        (mapcat :changes)
                        (filter #(= "member-added" (:change %)))
                        first)]
      (is (some? add-line) "An 'added member' line exists")
      (is (= (:email member) (:member add-line))
          "The added-member line shows the email")
      (is (not (str/includes? add-line (str (:id member))))
          "The raw user-id UUID must not appear"))))

(deftest org-history-authz-test
  (testing "History endpoint is admin-only (lipas-admin or org-admin), not members"
    (let [org-id      (catalog-org! editor+ptv-catalog)
          admin-token (jwt/create-token (test-utils/gen-admin-user :db-component (test-db)))
          oadmin-tok  (jwt/create-token (test-utils/gen-org-admin-user org-id :db-component (test-db)))
          member-tok  (jwt/create-token (test-utils/gen-org-user org-id :db-component (test-db)))
          regular-tok (jwt/create-token (test-utils/gen-regular-user :db-component (test-db)))
          call        (fn [token]
                        (test-app (-> (mock/request :post "/api/actions/get-org-history")
                                      (mock/content-type "application/json")
                                      (mock/body (test-utils/->json {:org-id org-id}))
                                      (test-utils/token-header token))))]
      (is (= 200 (:status (call admin-token))) "LIPAS admin may see history")
      (is (= 200 (:status (call oadmin-tok))) "Org admin may see their org's history")
      (is (= 403 (:status (call member-tok))) "Plain member may not see history")
      (is (= 403 (:status (call regular-tok))) "Non-member may not see history"))))

(deftest org-history-author-privacy-test
  (testing "Org admins AND LIPAS admins both see revision authors by email.

            This REVERSES the earlier F38 behaviour, where an org admin saw only
            a coarse :author-role. That was the conservative placeholder taken
            \"pending data-protection guidance\" (docs/organizations.md); the PM
            rule of 2026-09-07 is that guidance — org admins are a `:full` tier
            viewer. The org history tab is already :org/manage-gated, so nobody
            below that tier can reach this endpoint at all."
    (let [org-id      (catalog-org! editor+ptv-catalog)
          lipas-admin (test-utils/gen-admin-user :db-component (test-db))
          ;; an authored revision: the lipas-admin adds a member
          member      (test-utils/gen-regular-user :db-component (test-db))
          _           (backend-org/add-member! (test-db) org-id (:id member)
                                               {:roles ["editor"]} (:id lipas-admin))
          oadmin      (test-utils/gen-org-admin-user org-id :db-component (test-db))
          call        (fn [token]
                        (-> (test-app (-> (mock/request :post "/api/actions/get-org-history")
                                          (mock/content-type "application/json")
                                          (mock/body (test-utils/->json {:org-id org-id}))
                                          (test-utils/token-header token)))
                            test-utils/safe-parse-json))
          oadmin-hist (call (jwt/create-token oadmin))
          admin-hist  (call (jwt/create-token lipas-admin))
          authored    (fn [rows k] (->> rows (keep k) set))]
      ;; org-admin mode: person view, same as lipas-admin (PM rule 2026-09-07)
      (is (contains? (authored oadmin-hist :author-name) (:email lipas-admin))
          "Org admin sees the author's email")
      (is (empty? (authored oadmin-hist :author-role))
          "Org admin response carries no :author-role any more")
      ;; member references in change summaries stay readable (own-org members)
      (is (some #(= (:email member) (:member %)) (mapcat :changes oadmin-hist))
          "Member references in change lines keep emails (visible in Jäsenet anyway)")
      ;; lipas-admin mode: unchanged person view
      (is (contains? (authored admin-hist :author-name) (:email lipas-admin))
          "LIPAS admin still sees author emails")
      (is (empty? (authored admin-hist :author-role))
          "LIPAS admin response carries no :author-role"))))

;;; --- Org instructions (org-admin writes localized member guidance) ----------

(deftest org-instructions-test
  (testing "Instructions round-trip and survive a details update without wiping members"
    (let [org-id (catalog-org! editor+ptv-catalog)
          member (test-utils/gen-regular-user :db-component (test-db))
          _      (backend-org/add-member! (test-db) org-id (:id member)
                                          {:roles ["editor"]} nil)
          pages  [{:id "p1"
                   :title {:fi "Yleisohjeet"}
                   :body {:fi "Ohje" :en "Guide" :se "Anvisning"}}]
          _      (backend-org/update-org! (test-db) org-id
                                          (assoc (backend-org/get-org (test-db) org-id)
                                                 :instructions pages)
                                          nil)
          o      (backend-org/get-org (test-db) org-id)]
      (is (= pages (:instructions o)))
      (is (= 1 (count (:members o))) "Members preserved through a details update"))))

(deftest org-admin-can-set-instructions-test
  (testing "An org-admin may set instructions via the update-org route (not pinned like type/ownership)"
    (let [org-id (catalog-org! editor+ptv-catalog)
          oadmin (jwt/create-token (test-utils/gen-org-admin-user org-id :db-component (test-db)))
          resp   (test-app (-> (mock/request :post "/api/actions/update-org")
                               (mock/content-type "application/json")
                               (mock/body (test-utils/->json
                                            (assoc (backend-org/get-org (test-db) org-id)
                                                   :instructions [{:id "p1" :title {} :body {:fi "Jäsenohje"}}])))
                               (test-utils/token-header oadmin)))]
      (is (= 200 (:status resp)))
      (is (= "Jäsenohje" (-> (backend-org/get-org (test-db) org-id) :instructions first :body :fi))))))

(deftest org-sites-test
  (testing "org-sites returns owned vs editable sites via ES term filters"
    (let [admin        (test-utils/gen-admin-user :db-component (test-db))
          org-id       (:id (first (create-test-orgs)))
          owned-id     9991001
          granted-id   9991002
          unrelated-id 9991003
          mk           (fn [lid extra]
                         (-> (test-utils/gen-sports-site)
                             (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid)
                             (merge extra)))
          sites        [(mk owned-id {:owner-org-id (str org-id)})
                        (mk granted-id {:owner-org-id (str (java.util.UUID/randomUUID))
                                        :edit-grants  [(str org-id)]})
                        (mk unrelated-id {})]]
      (doseq [s sites]
        (core/upsert-sports-site!* (test-db) admin s)
        (core/index! (test-search) s true))
      (let [owned-ids    (set (map :lipas-id (:sites (core/org-sites (test-search) org-id "owned"))))
            editable-ids (set (map :lipas-id (:sites (core/org-sites (test-search) org-id "editable"))))]
        (is (contains? owned-ids owned-id) "Owned filter returns the owned site")
        (is (not (contains? owned-ids granted-id)) "Owned filter excludes the merely-granted site")
        (is (contains? editable-ids owned-id) "Editable includes owned")
        (is (contains? editable-ids granted-id) "Editable includes granted")
        (is (not (contains? editable-ids unrelated-id)) "Unrelated site excluded from both"))

      (testing "count-only mode: same :total, no documents fetched (F18)"
        (let [full (core/org-sites (test-search) org-id "owned")
              cnt  (core/org-sites (test-search) org-id "owned" {:count-only? true})]
          (is (pos? (:total cnt)))
          (is (= (:total full) (:total cnt)) "Count-only total must match the full query's total")
          (is (= [] (:sites cnt)) ":size 0 — the FE owned-count flow needs no docs")))

      (testing "the get-org-sites route accepts :count-only (F18)"
        (let [token (jwt/create-token admin)
              resp  (test-app (-> (mock/request :post "/api/actions/get-org-sites")
                                  (mock/json-body {:org-id (str org-id)
                                                   :filter "owned"
                                                   :count-only true})
                                  (test-utils/token-header token)))
              body  (test-utils/safe-parse-json resp)]
          (is (= 200 (:status resp)))
          (is (= 1 (:total body)) "The one owned site is counted")
          (is (= [] (:sites body))))))))

(deftest org-owned-site-counts-test
  (testing "owned-site counts: one ES terms agg, keyed by org-id, granted sites excluded"
    (let [admin      (test-utils/gen-admin-user :db-component (test-db))
          [org-a org-b] (create-test-orgs)
          org-a-id   (:id org-a)
          org-b-id   (:id org-b)
          mk         (fn [lid extra]
                       (-> (test-utils/gen-sports-site)
                           (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid)
                           (merge extra)))
          sites      [(mk 9993001 {:owner-org-id (str org-a-id)})
                      (mk 9993002 {:owner-org-id (str org-a-id)})
                      ;; merely granted to org-a — NOT owned, must not be counted
                      (mk 9993003 {:owner-org-id (str (java.util.UUID/randomUUID))
                                   :edit-grants  [(str org-a-id)]})]]
      (doseq [s sites]
        (core/upsert-sports-site!* (test-db) admin s)
        (core/index! (test-search) s true))
      (let [counts (core/org-owned-site-counts (test-search))]
        (is (= 2 (get counts (str org-a-id))) "org-a owns exactly its two owned sites (grant excluded)")
        (is (nil? (get counts (str org-b-id))) "org-b owns nothing → absent from the agg buckets")
        (testing "matches org-sites :total (single source of truth)"
          (is (= (:total (core/org-sites (test-search) org-a-id "owned"))
                 (get counts (str org-a-id)))))))))

(deftest current-user-orgs-site-count-test
  (testing "get-current-user-orgs annotates each org with :site-count (0 when none owned)"
    (let [admin      (test-utils/gen-admin-user :db-component (test-db))
          admin-tok  (jwt/create-token admin)
          [org-a org-b] (create-test-orgs)
          org-a-id   (:id org-a)
          mk         (fn [lid extra]
                       (-> (test-utils/gen-sports-site)
                           (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid)
                           (merge extra)))
          sites      [(mk 9994001 {:owner-org-id (str org-a-id)})
                      (mk 9994002 {:owner-org-id (str org-a-id)})]]
      (doseq [s sites]
        (core/upsert-sports-site!* (test-db) admin s)
        (core/index! (test-search) s true))
      (let [resp (test-app (-> (mock/request :post "/api/actions/get-current-user-orgs")
                               (test-utils/token-header admin-tok)))
            body (test-utils/safe-parse-json resp)
            by-id (into {} (map (juxt #(str (:id %)) identity)) body)]
        (is (= 200 (:status resp)))
        (is (= 2 (:site-count (get by-id (str org-a-id)))) "org-a reports its two owned sites")
        (is (= 0 (:site-count (get by-id (str (:id org-b)))))
            "org-b owns nothing → :site-count defaults to 0, never nil")))))

(deftest site-editors-test
  (testing "site-editors composes owner + grantee + activity-editor orgs"
    (let [admin                (test-utils/gen-admin-user :db-component (test-db))
          [owner-org grantee-org] (create-test-orgs)
          owner-id             (:id owner-org)
          grantee-id           (:id grantee-org)
          _                    (backend-org/update-catalog!
                                 (test-db) grantee-id
                                 {:melonta {:label "Melonta"
                                            :roles [{:role "activities-manager" :activity ["melonta"]}]}}
                                 nil)
          lid                  9992001
          site                 (-> (test-utils/gen-sports-site)
                                   (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid
                                          :owner-org-id (str owner-id)
                                          :edit-grants  [(str grantee-id)]
                                          :activities   {:melonta {}}))
          _                    (core/upsert-sports-site!* (test-db) admin site)
          editors              (core/site-editors (test-db) lid admin)]
      (is (= (str owner-id) (:id (:owner-org editors))) "Owner org resolved")
      (is (contains? (set (map :id (:grantee-orgs editors))) (str grantee-id)) "Grantee org listed")
      (is (contains? (set (map :id (:activity-editor-orgs editors))) (str grantee-id))
          "Org whose catalog grants the site's activity (melonta) is listed"))))

(deftest site-editors-legacy-users-test
  (testing "Legacy direct-permission users are found; admins excluded; result == naive scan"
    (let [admin  (test-utils/gen-admin-user :db-component (test-db))
          city   837
          lid    9992050
          site   (-> (test-utils/gen-sports-site)
                     (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid)
                     (assoc-in [:location :city :city-code] city)
                     (assoc-in [:type :type-code] 1530))
          _      (core/upsert-sports-site!* (test-db) admin site)
          editor (test-utils/gen-city-manager-user city :db-component (test-db)) ; direct edit role for the city
          other  (test-utils/gen-city-manager-user 91 :db-component (test-db))   ; different city
          admin2 (test-utils/gen-admin-user :db-component (test-db))             ; admin (must be excluded)
          emails (set (map :email (:legacy-users (core/site-editors (test-db) lid admin))))
          ;; exhaustive oracle: scan every active user with the exact matcher
          rc     (roles/site-roles-context (core/get-sports-site (test-db) lid))
          naive  (->> (core/get-users (test-db))
                      (filter (fn [u] (and (= "active" (:status u))
                                           (not (roles/check-role u :admin))
                                           (roles/check-privilege u rc :site/create-edit))))
                      (map :email) set)]
      (is (contains? emails (:email editor)) "Direct city-manager for the site's city is listed")
      (is (not (contains? emails (:email other))) "User scoped to a different city is not listed")
      (is (not (contains? emails (:email admin2))) "Admins are excluded (they can edit everything)")
      (is (= emails naive) "Candidate pre-filter matches the exhaustive naive scan exactly"))))

(deftest site-editors-catalog-enforcement-test
  (testing "Catalog interpretation goes through check-privilege, matching enforcement (F16)"
    (let [admin       (test-utils/gen-admin-user :db-component (test-db))
          [org1 org2] (create-test-orgs)
          cm-org-id   (:id org1) ; catalog: city-manager scoped to the site's city
          act-org-id  (:id org2) ; catalog: activities-manager scoped to a DIFFERENT city
          city        837
          _ (backend-org/update-catalog!
              (test-db) cm-org-id
              {:muokkaajat {:label "Muokkaajat"
                            :roles [{:role "city-manager" :city-code [city]}]}}
              nil)
          _ (backend-org/update-catalog!
              (test-db) act-org-id
              {:melonta {:label "Melonta"
                         :roles [{:role "activities-manager"
                                  :activity ["melonta"]
                                  :city-code [91]}]}}
              nil)
          lid  9992071
          site (-> (test-utils/gen-sports-site)
                   (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid
                          :activities {:melonta {}})
                   (assoc-in [:location :city :city-code] city))
          _       (core/upsert-sports-site!* (test-db) admin site)
          editors (core/site-editors (test-db) lid admin)]
      (is (contains? (set (map :id (:catalog-editor-orgs editors))) (str cm-org-id))
          "Org whose catalog grants city-manager for the site's city is a (full) editor
           (old code never found catalog city/type/site-managers — fails on old)")
      (is (not (contains? (set (map :id (:activity-editor-orgs editors))) (str act-org-id)))
          "activities-manager scoped to a different city is NOT listed
           (old code string-matched only the activity — fails on old)")
      (is (not (contains? (set (map :id (:catalog-editor-orgs editors))) (str act-org-id)))
          "activities-manager grants no :site/create-edit — never a full editor"))))

(deftest site-editors-typed-utp-empty-activity-test
  (testing "Activity rights work on typed sites WITHOUT UTP data (F34): a fresh
            cycling route's :activity context is derived from the type-code, so a
            catalog activities-manager org is listed as an activity editor and its
            member can add the FIRST activity data"
    (let [admin   (test-utils/gen-admin-user :db-component (test-db))
          org-id  (catalog-org!
                    {:cycling {:label "Pyöräily"
                               :roles [{:role "activities-manager" :activity ["cycling"]}]}})
          member  (test-utils/gen-regular-user :db-component (test-db))
          _       (core/invite-org-member! (test-db) (test-utils/create-test-emailer) org-id
                                           {:email (:email member) :roles ["cycling"]}
                                           nil "http://login")
          lid     9992090
          ;; cycling route type, NO :activities UTP data on the document
          site    (-> (test-utils/gen-sports-site)
                      (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid)
                      (assoc-in [:type :type-code] 4412)
                      (dissoc :activities))
          _       (core/upsert-sports-site!* (test-db) admin site)
          editors (core/site-editors (test-db) lid admin)]
      (is (contains? (set (map :id (:activity-editor-orgs editors))) (str org-id))
          "Org whose catalog grants activities-manager(cycling) is listed even though
           the document has no UTP data yet (fails on old: :activity ctx was nil)")
      ;; The assigned member's projected roles actually grant editing on the site
      (let [derived (backend-org/derive-user-org-roles (test-db) (:id member))
            user    {:permissions {:roles (roles/conform-roles derived)}}
            rc      (roles/site-roles-context (core/get-sports-site (test-db) lid))]
        (is (= #{"cycling"} (:activity rc)) "Context activity derived from type-code 4412")
        (is (true? (roles/check-privilege user rc :activity/edit))
            "Member can edit activities on the UTP-empty site (fails on old)")
        (is (true? (roles/check-privilege user rc :site/save-api))
            "Member can call the save API for the site (fails on old)"))
      ;; An INDIVIDUAL with a direct activity-only role is listed too — under
      ;; :legacy-activity-users, not :legacy-users (no :site/create-edit)
      (let [direct   (test-utils/gen-user {:db? true
                                           :db-component (test-db)
                                           :permissions {:roles [{:role "activities-manager"
                                                                  :activity ["cycling"]}]}})
            editors' (core/site-editors (test-db) lid admin)]
        (is (contains? (set (map :email (:legacy-activity-users editors')))
                       (:email direct))
            "Direct activity-only user listed as activity editor (fails on old: key absent)")
        (is (not (contains? (set (map :email (:legacy-users editors')))
                            (:email direct)))
            "Activity-only user is NOT a general editor")))))

(deftest site-edit-history-role-privacy-test
  (testing "Edit-history shows timestamp + coarse role label to non-admins — never a
            person identifier (F38, supersedes the F5 username mode); :users/manage
            callers keep the person view (emails)"
    (let [db          (test-db)
          [org1 _]    (create-test-orgs)
          ;; one author per classification bucket; permissions pinned so the
          ;; generators' random roles can't bleed into the classification
          plain       (-> (test-utils/gen-user)
                          (assoc :email "f38-author@example.com" :username "f38-author")
                          (assoc-in [:permissions :roles] []))
          _           (core/add-user! db plain)
          plain       (core/get-user db "f38-author@example.com")
          admin-auth  (test-utils/gen-admin-user :db-component db)
          city-auth   (test-utils/gen-city-manager-user 91 :db-component db)
          org-auth    (test-utils/gen-org-user (:id org1) :db-component db
                                               :permissions {:roles []})
          lid         9992072
          base        (-> (test-utils/gen-sports-site)
                          (assoc :status "active" :lipas-id lid))
          _           (doseq [[author ts] [[plain      "2026-01-01T00:00:00.000Z"]
                                           [admin-auth "2026-01-02T00:00:00.000Z"]
                                           [city-auth  "2026-01-03T00:00:00.000Z"]
                                           [org-auth   "2026-01-04T00:00:00.000Z"]]]
                        (core/upsert-sports-site!* db author (assoc base :event-date ts)))
          ;; roles pinned empty: gen-user generates RANDOM permissions, and a
          ;; generated city/type role that happened to match this site would
          ;; lift the viewer out of the :none tier and flake this test
          regular     (test-utils/gen-regular-user :db-component db :permissions {:roles []})
          admin       (test-utils/gen-admin-user :db-component db)
          call        (fn [user]
                        (let [resp (test-app (-> (mock/request :post "/api/actions/get-site-edit-history")
                                                 (mock/content-type "application/json")
                                                 (mock/body (test-utils/->json {:lipas-id lid}))
                                                 (test-utils/token-header (jwt/create-token user))))]
                          [(:status resp) (test-utils/safe-parse-json resp)]))
          [s1 body1] (call regular)
          [s2 body2] (call admin)]
      (is (= 200 s1))
      (is (= 200 s2))
      ;; newest first: org-member, city-manager, admin, plain
      (is (= ["organization" "municipality" "admin" "other"]
             (mapv :author-role body1))
          "Non-admin rows carry a coarse :author-role classified from the author's
           current permissions/org membership
           (old code returned :author usernames and no :author-role — fails on old)")
      (is (not-any? :author body1)
          "Non-admin rows carry NO person identifier")
      (let [s (pr-str body1)]
        (is (not (re-find #"@" s))
            "Non-admin response carries no email addresses anywhere")
        (is (not (re-find #"f38-author" s))
            "Non-admin response carries no usernames anywhere (fails on old)"))
      (is (contains? (set (map :author body2)) "f38-author@example.com")
          ":users/manage caller keeps the person view (emails) — unchanged")
      (is (not-any? :author-role body2)
          "Admin rows are the person view, not role labels"))))

(defn- pii-fixture
  "An org-owned site plus one legacy direct editor, and the four viewer tiers
  that look at it. Returns everything the PII tests need."
  []
  (let [db       (test-db)
        admin    (test-utils/gen-admin-user :db-component db)
        [org1 _] (create-test-orgs)
        org-id   (:id org1)
        city     837
        lid      9992090
        site     (-> (test-utils/gen-sports-site)
                     (assoc :event-date (utils/timestamp) :status "active" :lipas-id lid
                            :owner-org-id (str org-id))
                     (assoc-in [:location :city :city-code] city)
                     (assoc-in [:type :type-code] 1530))
        _        (core/upsert-sports-site!* db admin site)
        ;; a direct editor who is ALSO a member of the owning org: the viewer's
        ;; colleague, whose address they already see in the Jäsenet tab
        colleague (test-utils/gen-city-manager-user city :db-component db)
        _         (backend-org/add-member! db org-id (:id colleague) {:roles []} nil)
        ;; ...and a revision authored by them, so the history has a co-member author
        _         (core/upsert-sports-site!* db colleague
                                             (assoc site :event-date "2026-02-02T00:00:00.000Z"))]
    {:db     db
     :lid    lid
     :admin  admin
     :colleague colleague
     ;; a direct editor in no org at all — the outsider who must stay masked
     :direct (test-utils/gen-city-manager-user city :db-component db)
     :oadmin (test-utils/gen-org-admin-user org-id :db-component db)
     :member (test-utils/gen-org-user org-id :db-component db :permissions {:roles []})
     ;; no relationship to the site at all; roles pinned so a randomly
     ;; generated city/type match can't lift them out of the :none tier
     :outsider (test-utils/gen-regular-user :db-component db :permissions {:roles []})}))

(defn- post-json [uri body user]
  (-> (test-app (-> (mock/request :post uri)
                    (mock/content-type "application/json")
                    (mock/body (test-utils/->json body))
                    (test-utils/token-header (jwt/create-token user))))
      test-utils/safe-parse-json))

(deftest site-editors-pii-tier-test
  (testing "Who-can-edit renders person entries at the viewer's tier (PM rule
            2026-09-07): full email for LIPAS/org admins, masked for org
            members, dropped for viewers unrelated to the site"
    (let [{:keys [lid admin direct colleague oadmin member outsider]} (pii-fixture)
          real   (:email direct)
          masked (backend-org/mask-email real)
          call   #(post-json "/api/actions/get-site-editors" {:lipas-id lid} %)
          emails #(set (map :email (:legacy-users %)))]
      (is (not= real masked) "sanity: the mask actually changes the address")

      (testing "LIPAS admin"
        (is (contains? (emails (call admin)) real) "sees the full address"))

      (testing "org admin of the owning org"
        (is (contains? (emails (call oadmin)) real) "sees the full address"))

      (testing "plain org member"
        (let [body (call member)]
          (is (contains? (emails body) masked) "sees an outsider's address masked")
          (is (not (contains? (emails body) real)) "never the outsider's real one")
          (is (not (str/includes? (pr-str body) real))
              "and it appears nowhere else in the payload either")))

      (testing "org member sees their OWN org's members in full"
        ;; the Jäsenet tab already shows them these addresses unmasked; masking
        ;; the same colleague here would differ between two tabs for nothing
        (let [body (call member)]
          (is (contains? (emails body) (:email colleague))
              "a co-member's address is not masked")
          (is (not (contains? (emails body) (backend-org/mask-email (:email colleague))))
              "and is not ALSO present in masked form")))

      (testing "viewer unrelated to the site is refused outright"
        ;; the route is no longer :require-privilege nil — it is scoped to the
        ;; site's own orgs, so there is no redacted body to hand back
        (let [resp (test-app (-> (mock/request :post "/api/actions/get-site-editors")
                                 (mock/content-type "application/json")
                                 (mock/body (test-utils/->json {:lipas-id lid}))
                                 (test-utils/token-header (jwt/create-token outsider))))]
          (is (= 403 (:status resp)))))

      (testing ":username is gone from every tier"
        ;; it is an email address for ~25% of accounts, so returning it beside a
        ;; masked :email would have handed back the identifier the mask removes
        (doseq [[who body] [[:admin (call admin)] [:member (call member)]]]
          (is (not (str/includes? (pr-str body) ":username")) (str who)))))))

(deftest site-edit-history-pii-tier-test
  (testing "Site edit history follows the same three tiers; the unrelated viewer
            keeps the coarse role label (F38) rather than gaining a masked email"
    (let [{:keys [lid admin colleague oadmin member outsider]} (pii-fixture)
          real    (:email admin)
          masked  (backend-org/mask-email real)
          call    #(post-json "/api/actions/get-site-edit-history" {:lipas-id lid} %)
          authors #(set (map :author %))]
      (is (contains? (authors (call admin)) real)
          "LIPAS admin sees the author's full address")
      (is (contains? (authors (call oadmin)) real)
          "Org admin of the owning org sees the author's full address")

      (let [body (call member)]
        (is (contains? (authors body) masked)
            "Plain org member sees an outsider author masked")
        (is (not (str/includes? (pr-str body) real)) "never that real address")
        (is (contains? (authors body) (:email colleague))
            "but a co-member author stays in full"))

      (let [body (call outsider)]
        (is (every? :author-role body) "Unrelated viewer gets coarse role labels")
        (is (not-any? :author body) "and no person identifier")
        (is (not (str/includes? (pr-str body) "@"))
            "no email-shaped string anywhere — masked or otherwise")))))

(deftest site-edit-history-admin-author-test
  (testing "A LIPAS admin author is not special: what unmasks them for a plain
            member is ORG MEMBERSHIP, nothing about being an admin"
    (let [db       (test-db)
          [org1 _] (create-test-orgs)
          org-id   (:id org1)
          city     839
          lid      9992095
          site     (-> (test-utils/gen-sports-site)
                       (assoc :status "active" :lipas-id lid :owner-org-id (str org-id))
                       (assoc-in [:location :city :city-code] city)
                       (assoc-in [:type :type-code] 1530))
          ;; two LIPAS admins author a revision each; one is ALSO a member of
          ;; the org whose member is doing the viewing, the other is not
          admin-member  (test-utils/gen-admin-user :db-component db)
          _             (backend-org/add-member! db org-id (:id admin-member) {:roles []} nil)
          admin-outside (test-utils/gen-admin-user :db-component db)
          _             (core/upsert-sports-site!* db admin-member
                                                   (assoc site :event-date "2026-03-01T00:00:00.000Z"))
          _             (core/upsert-sports-site!* db admin-outside
                                                   (assoc site :event-date "2026-03-02T00:00:00.000Z"))
          member  (test-utils/gen-org-user org-id :db-component db :permissions {:roles []})
          authors (set (map :author (post-json "/api/actions/get-site-edit-history"
                                               {:lipas-id lid} member)))]
      (is (contains? authors (:email admin-member))
          "admin who IS a member of the viewer's org: shown in full (co-member rule)")
      (is (contains? authors (backend-org/mask-email (:email admin-outside)))
          "admin who is NOT a member: masked like anyone else")
      (is (not (contains? authors (:email admin-outside)))
          "and their real address does not appear"))))

(deftest site-edit-history-sole-member-test
  (testing "Exact lipas-dev scenario: an org whose ONLY member is a plain
            org-user, a site it owns, and a LIPAS admin author who is not a
            member of anything. The admin's address must be masked."
    (let [db       (test-db)
          [org1 _] (create-test-orgs)
          org-id   (:id org1)
          city     841
          lid      9992097
          site     (-> (test-utils/gen-sports-site)
                       (assoc :status "active" :lipas-id lid :owner-org-id (str org-id))
                       (assoc-in [:location :city :city-code] city)
                       (assoc-in [:type :type-code] 1530))
          author   (test-utils/gen-admin-user :db-component db)
          _        (core/upsert-sports-site!* db author
                                              (assoc site :event-date "2026-04-01T00:00:00.000Z"))
          ;; the one and only member, a plain org-user (no reserved "admin" role)
          member   (test-utils/gen-org-user org-id :db-component db :permissions {:roles []})
          members  (:members (backend-org/get-org db org-id))
          ;; conform as the token path does (auth/enrich-org-roles and the
          ;; token-auth backend both do) — raw generator output carries org-id
          ;; as a vector, which the set-intersection matcher will not match
          tier     (core/site-pii-tier
                     (update-in member [:permissions :roles] roles/conform-roles)
                     (core/get-sports-site db lid))
          authors  (set (map :author (post-json "/api/actions/get-site-edit-history"
                                                {:lipas-id lid} member)))]
      (is (= 1 (count members)) "sanity: the org has exactly one member")
      (is (= :masked tier) "a plain sole member resolves to the :masked tier")
      (is (contains? authors (backend-org/mask-email (:email author)))
          "the admin author's address is masked")
      (is (not (contains? authors (:email author)))
          "and the real address is absent"))))

(deftest impersonation-projects-org-roles-test
  (testing "An impersonated session carries the target's ORG roles.

            Org membership confers no stored role — it is projected at login
            (org/enrich-org-roles). impersonate! minted its token from the raw
            account, so an impersonated org member silently belonged to no
            organization: org endpoints 403, and with the rollout gate the org
            UI does not render at all."
    (let [db       (test-db)
          [org1 _] (create-test-orgs)
          org-id   (:id org1)
          admin    (test-utils/gen-admin-user :db-component db)
          member   (test-utils/gen-org-user org-id :db-component db :permissions {:roles []})
          ;; the route passes the id as a JSON string; get-user! lowercases
          ;; its argument, which blows up on a raw uuid
          body     (core/impersonate! db admin (str (:id member)))
          claims   (jwt/unsign (:token body))
          roles    (update-in claims [:permissions :roles] roles/conform-roles)]
      (is (= (:email member) (:email claims)) "sanity: impersonating the right user")
      (is (roles/check-privilege roles {:org-id #{(str org-id)}} :org/member)
          "the impersonated token grants :org/member on the target's org")
      (is (some? (:impersonator body)) "and still records the impersonator"))))

(deftest co-membership-is-scoped-to-the-site-test
  (testing "Sharing an UNRELATED org with someone does not unmask them.

            Reported from lipas-dev: a tester saw a LIPAS admin's full address
            on a site owned by an org the admin had nothing to do with, because
            the two happened to share a different org."
    (let [db          (test-db)
          [org-a org-b] (create-test-orgs)
          city        843
          lid         9992099
          site        (-> (test-utils/gen-sports-site)
                          (assoc :status "active" :lipas-id lid
                                 :owner-org-id (str (:id org-a)))
                          (assoc-in [:location :city :city-code] city)
                          (assoc-in [:type :type-code] 1530))
          ;; author edits the site and shares ONLY org-b with the viewer
          author      (test-utils/gen-city-manager-user city :db-component db)
          _           (backend-org/add-member! db (:id org-b) (:id author) {:roles []} nil)
          _           (core/upsert-sports-site!* db author
                                                 (assoc site :event-date "2026-05-01T00:00:00.000Z"))
          ;; viewer is a plain member of BOTH orgs; only org-a owns the site
          viewer      (test-utils/gen-org-user (:id org-a) :db-component db :permissions {:roles []})
          _           (backend-org/add-member! db (:id org-b) (:id viewer) {:roles []} nil)
          viewer      (assoc-in viewer [:permissions :roles]
                                (backend-org/derive-user-org-roles db (:id viewer)))
          authors     (set (map :author (post-json "/api/actions/get-site-edit-history"
                                                   {:lipas-id lid} viewer)))]
      (is (contains? authors (backend-org/mask-email (:email author)))
          "masked: the shared org (org-b) has nothing to do with this site")
      (is (not (contains? authors (:email author)))
          "the real address does not appear")))

  (testing "sharing the site's OWN org still unmasks"
    (let [db       (test-db)
          [org1 _] (create-test-orgs)
          city     845
          lid      9992100
          site     (-> (test-utils/gen-sports-site)
                       (assoc :status "active" :lipas-id lid :owner-org-id (str (:id org1)))
                       (assoc-in [:location :city :city-code] city)
                       (assoc-in [:type :type-code] 1530))
          author   (test-utils/gen-city-manager-user city :db-component db)
          _        (backend-org/add-member! db (:id org1) (:id author) {:roles []} nil)
          _        (core/upsert-sports-site!* db author
                                              (assoc site :event-date "2026-05-02T00:00:00.000Z"))
          viewer   (test-utils/gen-org-user (:id org1) :db-component db :permissions {:roles []})
          authors  (set (map :author (post-json "/api/actions/get-site-edit-history"
                                                {:lipas-id lid} viewer)))]
      (is (contains? authors (:email author))
          "unmasked: they are a colleague in the org that owns this site"))))

(deftest get-site-editors-scope-test
  (testing "get-site-editors is scoped to the site's own orgs"
    (let [{:keys [lid admin member outsider]} (pii-fixture)
          call (fn [user]
                 (:status (test-app (-> (mock/request :post "/api/actions/get-site-editors")
                                        (mock/content-type "application/json")
                                        (mock/body (test-utils/->json {:lipas-id lid}))
                                        (test-utils/token-header (jwt/create-token user))))))]
      (is (= 200 (call admin)) "LIPAS admin: unrestricted")
      (is (= 200 (call member)) "member of the owning org: allowed")
      (is (= 403 (call outsider)) "no relationship to the site: refused"))))

(deftest mask-email-test
  (testing "mask-email keeps first/last of the local part and the whole domain"
    (is (= "v................n@gmail.com"
           (backend-org/mask-email "valtteri.harmainen@gmail.com")))
    (is (= "s........a@saarijarvi.fi"
           (backend-org/mask-email "suvi.puura@saarijarvi.fi")))
    (is (= "a.c@x.fi" (backend-org/mask-email "abc@x.fi"))))
  (testing "short local parts keep nothing — there is no recognisable middle"
    (is (= "..@x.fi" (backend-org/mask-email "ab@x.fi")))
    (is (= ".@x.fi" (backend-org/mask-email "a@x.fi"))))
  (testing "input it does not understand is masked whole, never passed through"
    (is (= "............" (backend-org/mask-email "not-an-email")))
    (is (nil? (backend-org/mask-email "")))
    (is (nil? (backend-org/mask-email nil)))))

(deftest enrich-denormalizes-owner-org-name-test
  (testing "Enriched ES doc carries the owner org's name in search-meta (F15)"
    (let [[org1 _] (create-test-orgs)
          site     (-> (test-utils/gen-sports-site)
                       (assoc :event-date (utils/timestamp) :status "active"
                              :lipas-id 9992073
                              :owner-org-id (str (:id org1))))
          enriched (core/enrich site (core/index-context (test-db)))]
      (is (= (:name org1) (get-in enriched [:search-meta :owner-org-name]))
          "Owner org name resolved into search-meta
           (old enrich produced no :owner-org-name — fails on old)")
      (is (= (str (:id org1)) (get-in enriched [:search-meta :owner-org-id]))))))

;;; Generalized ownership/claim rule (city / owners / type-codes / activities) ;;;

(deftest matching-lipas-ids-axes-test
  (testing "matching-lipas-ids supports each axis and AND-combines them"
    (let [admin (test-utils/gen-admin-user :db-component (test-db))
          mk    (fn [lid {:keys [city type owner activities]}]
                  (cond-> (-> (test-utils/gen-sports-site)
                              (assoc :event-date (utils/timestamp) :status "active"
                                     :lipas-id lid :owner owner)
                              (assoc-in [:location :city :city-code] city)
                              (assoc-in [:type :type-code] type))
                    activities (assoc :activities activities)))
          ;; cycling route (4411) in city 91, owner city, with cycling activity
          a 9993001
          ;; ice stadium (2520) in city 91, owner state
          b 9993002
          ;; cycling route (4412) in city 49, owner city
          c 9993003]
      (core/upsert-sports-site!* (test-db) admin (mk a {:city 91 :type 4411 :owner "city" :activities {:cycling {}}}))
      (core/upsert-sports-site!* (test-db) admin (mk b {:city 91 :type 2520 :owner "state"}))
      (core/upsert-sports-site!* (test-db) admin (mk c {:city 49 :type 4412 :owner "city"}))
      (let [ids (fn [rule] (set (org-takeover/matching-lipas-ids (test-db) rule)))]
        (is (= #{a b} (set/intersection #{a b c} (ids {:city-codes [91]})))
            "city axis: both city-91 sites")
        (is (contains? (ids {:type-codes [4411 4412]}) a) "type axis includes cycling route a")
        (is (contains? (ids {:type-codes [4411 4412]}) c) "type axis includes cycling route c")
        (is (not (contains? (ids {:type-codes [4411 4412]}) b)) "type axis excludes ice stadium")
        (is (contains? (ids {:activities ["cycling"]}) a) "activity axis includes the cycling site")
        (is (not (contains? (ids {:activities ["cycling"]}) c)) "activity axis excludes route without activity")
        (is (= #{a} (set/intersection #{a b c} (ids {:type-codes [4411 4412] :city-codes [91]})))
            "AND of type+city narrows to a only")
        (is (nil? (org-takeover/matching-lipas-ids (test-db) {})) "empty rule matches nothing")))))

(deftest takeover-preview-test
  (testing "preview reports count, owner-enum + org name, and the full site list"
    (let [admin   (test-utils/gen-admin-user :db-component (test-db))
          org     (first (create-test-orgs))
          org-id  (:id org)
          _       (backend-org/update-org! (test-db) org-id
                                           (assoc (backend-org/get-org (test-db) org-id)
                                                  :type "association"
                                                  :ownership {:type-codes [4411]})
                                           nil)
          lid     9994001
          _       (core/upsert-sports-site!* (test-db) admin
                                             (-> (test-utils/gen-sports-site)
                                                 (assoc :event-date (utils/timestamp) :status "active"
                                                        :lipas-id lid :owner "city")
                                                 (assoc-in [:type :type-code] 4411)))
          p       (org-takeover/preview (test-db) org-id)]
      (is (pos? (:count p)) "matches at least the seeded cycling route")
      (is (= "registered-association" (:owner-enum p))
          "owner-enum derives from the org type (association)")
      (is (= (:name org) (:owner-org-name p)) "preview carries the target org name")
      (is (= (str org-id) (:owner-org-id p)))
      (is (some #(= lid (:lipas-id %)) (:sites p)) "site list includes the seeded site")
      (is (= "city" (:current-owner (first (filter #(= lid (:lipas-id %)) (:sites p)))))
          "list shows the site's current owner enum before relabel"))))

;;; --- Site ownership assignment authz (POST /sports-sites) -------------------
;;; The save route gates the org-ownership dimension in middleware
;;; (`owner-org-assignment-authorized?`): a claimed :owner-org-id must name an
;;; org the actor holds :site/create-edit on. Site-level edit perms are still
;;; enforced in core; here we isolate the ownership-claim boundary.

(defn- member-of-org!
  "Make a user a member of `org-id` holding the catalog templates `roles` and
  return a token carrying the derived roles, exactly as login bakes them."
  [org-id roles]
  (let [user (test-utils/gen-regular-user :db-component (test-db))]
    (backend-org/add-member! (test-db) org-id (:id user)
                             {:roles roles} nil)
    (jwt/create-token
      (assoc-in user [:permissions :roles]
                (backend-org/derive-user-org-roles (test-db) (:id user))))))

(defn- editor-of-org!
  "Make a user an org-editor of `org-id` (member assigned the :editor template)."
  [org-id]
  (member-of-org! org-id ["editor"]))

(defn- post-site [token site]
  (test-app (-> (mock/request :post "/api/sports-sites")
                (mock/content-type "application/json")
                (mock/body (test-utils/->json site))
                (test-utils/token-header token))))

(deftest owner-org-assignment-authz-test
  (let [org-id   (catalog-org! editor+ptv-catalog)        ; org the user can edit
        other    (:id (first (create-test-orgs)))         ; an org the user can't
        token    (editor-of-org! org-id)
        new-site (fn [owner-org-id]
                   ;; When claiming an org, set :owner to the org-type-locked
                   ;; enum, mirroring the FE (else check-owner-lock! would 400).
                   (let [owner (some-> owner-org-id
                                       (->> (backend-org/get-org (test-db)))
                                       :type core/org-type->owner)]
                     ;; Strip :images — this test isolates the ownership-claim
                     ;; boundary, and gen-sports-site randomly emits images. A
                     ;; site carrying images trips the dedicated :site/edit-images
                     ;; gate on create, which an org-editor (privilege set
                     ;; `basic`) doesn't hold, giving a spurious 403 ~half the
                     ;; runs. Ownership authz is orthogonal to image rights.
                     (cond-> (-> (test-utils/gen-sports-site)
                                 (assoc :status "active")
                                 (dissoc :lipas-id :images))
                       owner-org-id (assoc :owner-org-id (str owner-org-id))
                       owner        (assoc :owner owner))))]

    (testing "An org-editor may create a site owned by their own org"
      (is (= 201 (:status (post-site token (new-site org-id))))))

    (testing "Claiming a DIFFERENT org the actor has no rights to is forbidden"
      (is (= 403 (:status (post-site token (new-site other))))))

    (testing "A user with no org rights cannot claim any org"
      (let [regular (jwt/create-token (test-utils/gen-regular-user :db-component (test-db)))]
        (is (= 403 (:status (post-site regular (new-site org-id)))))))))

(defn- seed-site!
  "Persist an existing site with `attrs` via the trusted path (bypasses the
  authz under test), and return its lipas-id. The generated :lipas-id is
  dropped (the sequence assigns a valid one — mg can generate 0, which the
  analysis-job payload schema rejects) and :event-date is stamped 'now' (the
  generated one can be in the future, hiding later revisions from the
  sports_site_current view)."
  [attrs]
  (let [admin (test-utils/gen-admin-user :db-component (test-db))
        resp  (core/upsert-sports-site!* (test-db) admin
                                         (merge (-> (test-utils/gen-sports-site)
                                                    (dissoc :lipas-id)
                                                    (assoc :status "active"
                                                           :event-date (utils/timestamp)))
                                                attrs))]
    (:lipas-id resp)))

(defn- owner-enum-for [org-id]
  (core/org-type->owner (:type (backend-org/get-org (test-db) org-id))))

(deftest site-save-ownership-grant-rule-test
  ;; The business rule (core/ownership-change-authorized? +
  ;; edit-grant-change-authorized?) is enforced on the generic save path against
  ;; the STORED site — not the submitted body.
  (let [org-x   (catalog-org! editor+ptv-catalog)
        org-y   (:id (first (create-test-orgs)))
        editor  (editor-of-org! org-x)                 ; token: org-editor of X only
        foreign (seed-site! {})                        ; legacy site editor can't touch
        owned   (seed-site! {:owner-org-id (str org-x) :owner (owner-enum-for org-x)})
        fetch   (fn [id] (core/get-sports-site (test-db) id))]

    (testing "injecting :edit-grants cannot self-authorize editing a foreign site"
      (let [resp  (post-site editor (assoc (fetch foreign) :edit-grants [(str org-x)]))
            after (fetch foreign)]
        (is (= 403 (:status resp)) "escalation attempt must be forbidden")
        (is (empty? (:edit-grants after)) "no grant was persisted")))

    (testing "an org-editor may edit content of their own org's site"
      (is (= 201 (:status (post-site editor (fetch owned))))))

    (testing "an org-editor may NOT add an edit-grant (not an org admin)"
      (let [resp  (post-site editor (assoc (fetch owned) :edit-grants [(str org-y)]))
            after (fetch owned)]
        (is (= 403 (:status resp)))
        (is (not (contains? (set (map str (:edit-grants after))) (str org-y)))
            "grant not persisted")))

    (testing "an org-editor may NOT change ownership of an existing site"
      (is (= 403 (:status (post-site editor (assoc (fetch owned)
                                                   :owner-org-id (str org-y)))))))))

(deftest grant-revoke-edit-authz-test
  ;; #19: revoke must be as restricted as grant — only the owning org's admin (or
  ;; a LIPAS admin). Enforced in core so both endpoints share the rule.
  (let [org-b   (catalog-org! editor+ptv-catalog)
        org-a   (:id (first (create-test-orgs)))
        site-id (seed-site! {:owner-org-id (str org-b) :owner (owner-enum-for org-b)})
        ;; conform roles exactly as the JWT backend does before they reach core
        conform (fn [u] (update-in u [:permissions :roles] roles/conform-roles))
        b-admin (conform (test-utils/gen-org-admin-user org-b :db-component (test-db)))
        a-admin (conform (test-utils/gen-org-admin-user org-a :db-component (test-db)))
        grants  #(set (map str (:edit-grants (core/get-sports-site (test-db) site-id))))]
    (testing "an admin of a non-owning org can neither grant nor revoke"
      (is (thrown-with-msg? Exception #"Not authorized"
                            (core/grant-site-edit! (test-db) (test-search) a-admin site-id org-a nil)))
      (is (thrown-with-msg? Exception #"Not authorized"
                            (core/revoke-site-edit! (test-db) (test-search) a-admin site-id org-a nil))))
    (testing "the owning org's admin may grant, then revoke"
      (core/grant-site-edit! (test-db) (test-search) b-admin site-id org-a (str org-b))
      (is (contains? (grants) (str org-a)) "grant added by owner admin")
      (core/revoke-site-edit! (test-db) (test-search) b-admin site-id org-a (str org-b))
      (is (not (contains? (grants) (str org-a))) "grant revoked by owner admin"))))

;;; --- PR #193 review regressions: save-path integrity (F1/F6/F8/F11/F12/F14) -

(defn- seed-site-in-city!
  "Persist a generated active site in `city-code` (merged with `attrs`) via the
  trusted path and return the stored site. Like seed-site!, normalizes the
  generated :lipas-id (sequence-assigned) and :event-date (now)."
  [city-code attrs]
  (let [admin (test-utils/gen-admin-user :db-component (test-db))]
    (core/upsert-sports-site!* (test-db) admin
                               (-> (test-utils/gen-sports-site)
                                   (dissoc :lipas-id)
                                   (assoc :status "active"
                                          :event-date (utils/timestamp))
                                   (assoc-in [:location :city :city-code] city-code)
                                   (merge attrs)))))

(defn- revisions
  "All raw revisions of a site, oldest first (the sports_site table is the
  event log; sports_site_by_year would collapse same-year revisions)."
  [lipas-id]
  (jdbc/execute! (test-db)
                 ["SELECT event_date, acting_org_id FROM sports_site
                   WHERE lipas_id=? ORDER BY event_date ASC, created_at ASC"
                  lipas-id]
                 {:builder-fn rs/as-unqualified-kebab-maps}))

(defn- conformed
  "Conform a generated user's roles exactly as the JWT/auth backend does before
  they reach core (needed when calling core fns directly, without HTTP)."
  [user]
  (update-in user [:permissions :roles] roles/conform-roles))

(deftest save-scope-escape-test
  ;; F1: on the save path :site/create-edit must hold for BOTH the stored
  ;; revision and the submitted document — a scoped editor can neither edit a
  ;; site outside their scope nor relocate a site out of (or into) a scope they
  ;; don't hold.
  (let [site  (seed-site-in-city! 889 {})
        lid   (:lipas-id site)
        cm    (jwt/create-token (test-utils/gen-city-manager-user 889 :db-component (test-db)))
        fetch #(core/get-sports-site (test-db) lid)]

    (testing "in-scope content edit still succeeds"
      (is (= 201 (:status (post-site cm (assoc (fetch) :name "Edited in scope"))))))

    (testing "relocating the site outside the manager's scope is forbidden"
      (let [resp (post-site cm (assoc-in (fetch) [:location :city :city-code] 91))]
        (is (= 403 (:status resp)))
        (is (= 889 (-> (fetch) :location :city :city-code)) "site was not moved")))

    (testing "an out-of-scope manager cannot pull the site into their scope"
      (let [cm-91 (jwt/create-token (test-utils/gen-city-manager-user 91 :db-component (test-db)))
            resp  (post-site cm-91 (assoc-in (fetch) [:location :city :city-code] 91))]
        (is (= 403 (:status resp)))
        (is (= 889 (-> (fetch) :location :city :city-code)) "site was not claimed")))))

(deftest catalog-images-manager-test
  ;; Image-link editing granted through an org catalog covers only the org's own
  ;; sites (owner + edit-grants); images elsewhere need a direct grant from a
  ;; LIPAS admin, which stays city-scoped (handler-test).
  (let [org-id    (catalog-org! {:editor    {:label "Muokkaaja" :roles [{:role "org-editor"}]}
                                 :images    {:label "Kuvat" :roles [{:role "images-manager"}]}
                                 :images-91 {:label "Kuvat 91"
                                             :roles [{:role "images-manager" :city-code [91]}]}})
        other-org (:id (first (create-test-orgs)))
        member    (member-of-org! org-id ["images"])
        member-91 (member-of-org! org-id ["images-91"])
        editor    (member-of-org! org-id ["editor"])
        ;; a distinct URL per save, so every post really changes :images
        images    (fn [tag] [{:url       (str "https://example.fi/img/" tag ".jpg")
                              :alt-text  {:fi "alt"}
                              :copyright {:fi "© 2026 Example"}}])
        fetch     #(assoc (core/get-sports-site (test-db) %) :event-date (utils/timestamp))
        owned     (:lipas-id (seed-site-in-city! 889 {:owner-org-id (str org-id)
                                                      :owner        (owner-enum-for org-id)}))
        granted   (:lipas-id (seed-site-in-city! 889 {:owner-org-id (str other-org)
                                                      :owner        (owner-enum-for other-org)
                                                      :edit-grants  [(str org-id)]}))
        unmanaged (:lipas-id (seed-site-in-city! 889 {}))]

    (testing "a member holding the images template may change images on the org's own site"
      (is (= 201 (:status (post-site member (assoc (fetch owned) :images (images "owned"))))))
      (is (= (images "owned") (:images (core/get-sports-site (test-db) owned)))))

    (testing "...and on a site another org has granted it"
      (is (= 201 (:status (post-site member (assoc (fetch granted) :images (images "granted")))))))

    (testing "...but not on a site in the same city that the org doesn't manage"
      (is (= 403 (:status (post-site member (assoc (fetch unmanaged) :images (images "unmanaged")))))))

    (testing "the images template grants no other edits"
      (is (= 403 (:status (post-site member (assoc (fetch owned) :name "Renamed"))))))

    (testing "an optional city narrows the grant further"
      (is (= 403 (:status (post-site member-91 (assoc (fetch owned) :images (images "city-91")))))))

    (testing "an org-editor without the images template cannot change images"
      (is (= 403 (:status (post-site editor (assoc (fetch owned) :images (images "editor")))))))))

(deftest save-preserves-ownership-fields-when-absent-test
  ;; F6: a body that OMITS :owner-org-id / :edit-grants is a pure content edit —
  ;; the server carries the stored values forward instead of treating absence as
  ;; a removal attempt (which 403'd integrations that don't round-trip them).
  (let [org-x  (catalog-org! editor+ptv-catalog)
        org-y  (:id (first (create-test-orgs)))
        site   (seed-site-in-city! 91 {:owner-org-id (str org-x)
                                       :owner        (owner-enum-for org-x)
                                       :edit-grants  [(str org-y)]})
        lid    (:lipas-id site)
        editor (editor-of-org! org-x)
        fetch  #(core/get-sports-site (test-db) lid)]

    (testing "org-editor content edit without round-tripping the ownership keys"
      (let [body  (-> (fetch)
                      (dissoc :owner-org-id :edit-grants)
                      (assoc :name "Renamed by org editor"))
            resp  (post-site editor body)
            after (fetch)]
        (is (= 201 (:status resp)))
        (is (= "Renamed by org editor" (:name after)))
        (is (= (str org-x) (str (:owner-org-id after)))
            "stored owner-org-id carried forward")
        (is (= #{(str org-y)} (set (map str (:edit-grants after))))
            "stored edit-grants carried forward")))

    (testing "explicit nil (key present) is still an authorization-checked removal"
      (let [user (test-utils/gen-regular-user :db-component (test-db))
            _    (backend-org/add-member! (test-db) org-x (:id user) {:roles ["editor"]} nil)
            user (conformed
                   (assoc-in user [:permissions :roles]
                             (backend-org/derive-user-org-roles (test-db) (:id user))))
            ex   (try (core/upsert-sports-site! (test-db) user
                                                (assoc (fetch) :owner-org-id nil))
                      :no-throw
                      (catch Exception e (:type (ex-data e))))]
        (is (= :no-permission ex))
        (is (= (str org-x) (str (:owner-org-id (fetch)))) "owner not removed")))))

(deftest grant-stamps-fresh-event-date-test
  ;; F8 (grant path): the grant revision must get its own :event-date instead of
  ;; reusing the stored one (FE keys history by event-date; duplicates clobber).
  ;; Also re-verifies (F14 flip side) that the trusted path still persists the
  ;; acting_org_id audit column.
  (let [org-b   (catalog-org! editor+ptv-catalog)
        org-a   (:id (first (create-test-orgs)))
        site    (seed-site-in-city! 91 {:owner-org-id (str org-b)
                                        :owner        (owner-enum-for org-b)})
        lid     (:lipas-id site)
        before  (:event-date site)
        b-admin (conformed (test-utils/gen-org-admin-user org-b :db-component (test-db)))]
    (core/grant-site-edit! (test-db) (test-search) b-admin lid org-a (str org-b))
    (let [revs    (revisions lid)
          current (core/get-sports-site (test-db) lid)]
      (is (= 2 (count revs)) "grant appended a new revision")
      (is (apply distinct? (map :event-date revs))
          "every revision keeps a distinct event-date")
      (is (pos? (compare (:event-date current) before))
          "grant revision is stamped with a fresh, later timestamp")
      (is (= #{(str org-a)} (set (map str (:edit-grants current))))
          "the current revision (latest by event-date) carries the grant")
      (is (= (str org-b) (str (:acting-org-id (last revs))))
          "trusted grant path still records the acting org"))))

(deftest takeover-stamps-fresh-event-date-test
  ;; F8 (takeover path): approve! must stamp claimed sites with a fresh
  ;; :event-date, not the timestamp of the revision it claims.
  (let [admin  (test-utils/gen-admin-user :db-component (test-db))
        org    (first (create-test-orgs))
        org-id (:id org)
        _      (backend-org/update-org! (test-db) org-id
                                        (assoc (backend-org/get-org (test-db) org-id)
                                               :type "city"
                                               :ownership {:city-codes [91] :owners ["city"]})
                                        nil)
        site   (seed-site-in-city! 91 {:owner "city"})
        lid    (:lipas-id site)
        before (:event-date site)]
    (org-takeover/reclaim-now! (test-db) (test-search) org-id admin)
    (let [revs    (revisions lid)
          current (core/get-sports-site (test-db) lid)]
      (is (= (str org-id) (str (:owner-org-id current))) "site was claimed")
      (is (= 2 (count revs)) "claim appended a new revision")
      (is (apply distinct? (map :event-date revs))
          "claim revision has its own event-date")
      (is (pos? (compare (:event-date current) before))
          "claim revision is stamped with a fresh, later timestamp"))))

(deftest owner-locked-returns-conflict-test
  ;; F11: violating the org-type-locked :owner enum must surface as 409
  ;; (conflict, like :invalid-takeover-state) — not a 500.
  (let [org    (first (create-test-orgs))
        org-id (:id org)
        _      (backend-org/update-org! (test-db) org-id
                                        (assoc (backend-org/get-org (test-db) org-id)
                                               :type "city")
                                        nil)
        site   (seed-site-in-city! 91 {:owner-org-id (str org-id) :owner "city"})
        token  (jwt/create-token (test-utils/gen-admin-user :db-component (test-db)))
        resp   (post-site token (assoc (core/get-sports-site (test-db) (:lipas-id site))
                                       :owner "state"))]
    (is (= 409 (:status resp)))
    (is (= "owner-locked" (:type (test-utils/safe-parse-json resp))))))

(deftest grant-on-unknown-lipas-id-404-test
  ;; F12: granting/revoking on a nonexistent lipas-id must 404 — not upsert a
  ;; phantom site fragment (allocating a lipas-id and dying on NOT NULL → 500).
  (let [org-b (catalog-org! editor+ptv-catalog)
        org-a (:id (first (create-test-orgs)))
        admin (test-utils/gen-admin-user :db-component (test-db))
        token (jwt/create-token admin)
        bogus 88888888
        resp  (test-app (-> (mock/request :post "/api/actions/grant-site-edit")
                            (mock/content-type "application/json")
                            (mock/body (test-utils/->json {:org-id (str org-b)
                                                           :lipas-id bogus
                                                           :grantee-org-id (str org-a)}))
                            (test-utils/token-header token)))]
    (is (= 404 (:status resp)))
    (is (empty? (core/get-sports-site (test-db) bogus))
        "no phantom revision was created")
    (is (= :site-not-found
           (try (core/revoke-site-edit! (test-db) (test-search) (conformed admin)
                                        bogus org-a (str org-b))
                :no-throw
                (catch Exception e (:type (ex-data e)))))
        "revoke on an unknown id throws :site-not-found as well")))

(deftest acting-org-id-not-forgeable-via-save-test
  ;; F14: :acting-org-id is per-revision audit metadata; the user-facing save
  ;; path must strip it (the save schema is open) so the audit column can only
  ;; be set by trusted internal paths.
  (let [org-x  (catalog-org! editor+ptv-catalog)
        site   (seed-site-in-city! 91 {:owner-org-id (str org-x)
                                       :owner        (owner-enum-for org-x)})
        lid    (:lipas-id site)
        editor (editor-of-org! org-x)
        resp   (post-site editor (assoc (core/get-sports-site (test-db) lid)
                                        :name "Forgery attempt"
                                        :acting-org-id (str org-x)))]
    (is (= 201 (:status resp)))
    (is (= "Forgery attempt" (:name (core/get-sports-site (test-db) lid)))
        "the content edit itself went through")
    (is (nil? (:acting-org-id (last (revisions lid))))
        "audit column cannot be forged from a user payload")))

(deftest get-org-users-empty-org-test
  ;; F7: a memberless org must yield [] (not nil) — nil serialized to an empty
  ;; response body, which is not valid JSON and broke the FE members tab on
  ;; every freshly created org.
  (let [[org1 _] (create-test-orgs)
        org-id   (:id org1)]
    (is (= [] (backend-org/get-org-users (test-db) org-id))
        "get-org-users returns an empty vector, never nil")
    (let [token (jwt/create-token (test-utils/gen-admin-user :db-component (test-db)))
          resp  (test-app (-> (mock/request :post "/api/actions/get-org-members")
                              (mock/json-body {:org-id org-id})
                              (test-utils/token-header token)))]
      (is (= 200 (:status resp)))
      (is (= [] (test-utils/safe-parse-json resp))
          "the members endpoint emits a parseable empty JSON array"))))

(deftest invite-existing-member-conflict-test
  ;; F3: re-inviting an email that is already a member must not silently
  ;; replace their roles (the invite form defaults to [], so an org-admin
  ;; would get demoted to a plain member) — reject with :already-member.
  (testing "Function level: rejected, roles intact, no 'you've been added' email"
    (let [org-id  (catalog-org! editor+ptv-catalog)
          emailer (test-utils/create-test-emailer)
          user    (test-utils/gen-regular-user :db-component (test-db))
          _       (backend-org/add-member! (test-db) org-id (:id user)
                                           {:roles ["admin" "editor"]} nil)
          ex      (try (core/invite-org-member! (test-db) emailer org-id
                                                {:email (:email user) :roles []}
                                                nil "http://login")
                       :no-throw
                       (catch Exception e (:type (ex-data e))))]
      (is (= :already-member ex))
      (is (= #{"admin" "editor"}
             (->> (backend-org/get-org-users (test-db) org-id)
                  (filter #(= (str (:id user)) (str (:id %)))) first :roles set))
          "The existing member's roles are untouched")
      (is (empty? @(:sent-emails emailer))
          "No misleading 'you've been added' email is sent")))
  (testing "Route level: maps to HTTP 409"
    (let [org-id (catalog-org! editor+ptv-catalog)
          oadmin (test-utils/gen-org-admin-user org-id :db-component (test-db))
          token  (jwt/create-token oadmin)
          resp   (test-app (-> (mock/request :post "/api/actions/invite-org-member")
                               (mock/json-body {:org-id org-id
                                                :email (:email oadmin)
                                                :roles []
                                                :login-url "https://localhost/login"})
                               (test-utils/token-header token)))]
      (is (= 409 (:status resp)))
      (is (= "already-member" (:type (test-utils/safe-parse-json resp)))))))

(deftest update-org-partial-payload-preserves-fields-test
  ;; F13b: marshall always emits every detail key (defaulting absent ones), so
  ;; update-org! used to wipe stored :type/:instructions/:ownership/:ptv-data
  ;; on a payload that simply omitted them. Only present keys may be written.
  (let [org-id (catalog-org! editor+ptv-catalog)
        _      (backend-org/update-org! (test-db) org-id
                                        {:name "Full"
                                         :type "other"
                                         :instructions [{:id "p1" :title {} :body {:fi "Ohje"}}]
                                         :ownership {:city-codes [91] :owners ["city"]}}
                                        nil)
        before (backend-org/get-org (test-db) org-id)
        ;; partial payload: only the name travels
        _      (backend-org/update-org! (test-db) org-id {:name "Renamed"} nil)
        after  (backend-org/get-org (test-db) org-id)]
    (is (= "Renamed" (:name after)))
    (is (= "other" (:type after)) "absent :type is not re-defaulted to \"city\"")
    (is (= "Ohje" (-> after :instructions first :body :fi)) "absent :instructions is not nilled")
    (is (= (:ownership before) (:ownership after)) "absent :ownership is not emptied")
    (is (= (:ptv-data before) (:ptv-data after)) "absent :ptv-data is not nilled")
    (is (= (:primary-contact before) (:primary-contact after)))))

(deftest update-org-details-whitelist-test
  ;; F32: the org-admin ceiling lives in the business layer now —
  ;; update-org-details! merges only name/contact/instructions; :type/
  ;; :ownership/:ptv-data in the payload are ignored for EVERY caller.
  (let [org-id (catalog-org! editor+ptv-catalog)
        _      (backend-org/update-org! (test-db) org-id
                                        {:name "Before"
                                         :type "city"
                                         :ownership {:city-codes [91] :owners ["city"]}}
                                        nil)
        before (backend-org/get-org (test-db) org-id)
        _      (backend-org/update-org-details! (test-db) org-id
                                                {:name "After"
                                                 :primary-contact {:email "after@example.com"}
                                                 :instructions [{:id "p1" :title {} :body {:fi "Uusi ohje"}}]
                                                 :type "state"
                                                 :ownership {:city-codes [999] :owners ["state"]}
                                                 :ptv-data {:org-id (str (random-uuid))}}
                                                nil)
        after  (backend-org/get-org (test-db) org-id)]
    (is (= "After" (:name after)))
    (is (= "after@example.com" (-> after :primary-contact :email)))
    (is (= "Uusi ohje" (-> after :instructions first :body :fi)) "instructions ARE org-admin-editable")
    (is (= (:type before) (:type after)) "the take-over ceiling :type is ignored")
    (is (= (:ownership before) (:ownership after)) ":ownership is ignored")
    (is (= (:ptv-data before) (:ptv-data after)) ":ptv-data is ignored")
    (is (= (:members before) (:members after)))
    (is (= (:role-templates before) (:role-templates after)))))

(deftest org-write-routes-record-author-test
  ;; F13a: create-org / update-org / update-org-ptv-config must record the
  ;; caller as the revision author — author_id NULL leaves the org History tab
  ;; without an editor name.
  (let [admin    (test-utils/gen-admin-user :db-component (test-db))
        token    (jwt/create-token admin)
        org-data {:name (str "Author Org " (System/currentTimeMillis))
                  :access-level "ptv-only"
                  :data {:primary-contact {:email "author@example.com"}}}
        create-resp (test-app (-> (mock/request :post "/api/actions/create-org")
                                  (mock/json-body org-data)
                                  (test-utils/token-header token)))
        org-id   (:id (test-utils/safe-parse-json create-resp))
        authors  (fn []
                   (->> (jdbc/execute! (test-db)
                                       ["SELECT author_id FROM org WHERE org_id = ?
                                         ORDER BY event_date ASC, created_at ASC"
                                        (parse-uuid (str org-id))]
                                       {:builder-fn rs/as-unqualified-kebab-maps})
                        (mapv (comp str :author-id))))]
    (is (= 200 (:status create-resp)))
    (is (= [(str (:id admin))] (authors)) "create-org records the creator")
    (is (= 200 (:status (test-app (-> (mock/request :post "/api/actions/update-org")
                                      (mock/json-body (assoc (backend-org/get-org (test-db) org-id)
                                                             :name "Renamed by admin"))
                                      (test-utils/token-header token))))))
    (is (= 200 (:status (test-app (-> (mock/request :post "/api/actions/update-org-ptv-config")
                                      (mock/json-body {:org-id org-id
                                                       :ptv-config {:org-id (str (random-uuid))
                                                                    :city-codes [91]
                                                                    :owners ["city"]
                                                                    :supported-languages ["fi"]
                                                                    :sync-enabled false}})
                                      (test-utils/token-header token))))))
    (is (= (repeat 3 (str (:id admin))) (authors))
        "every org write revision carries the caller as author")))

;;; --- F35: org type "sports-federation" -> "association" rename --------------

(deftest org-type-association-migration-test
  (testing "migration rewrites sports-federation -> association across all org revisions, idempotently"
    (let [org    (first (create-test-orgs))
          org-id (:id org)
          ;; Seed two raw revisions carrying the pre-rename enum value, mimicking
          ;; what lipas-dev rows look like (the value never shipped to prod).
          _ (dotimes [_ 2]
              (jdbc/execute! (test-db)
                             ["INSERT INTO org (org_id, author_id, status, document)
                               SELECT org_id, NULL, 'active',
                                      jsonb_set(document, '{type}', '\"sports-federation\"')
                               FROM org_current WHERE org_id = ?" org-id]))
          count-type (fn [t]
                       (-> (jdbc/execute-one!
                             (test-db)
                             ["SELECT count(*) AS n FROM org
                               WHERE org_id = ? AND document->>'type' = ?" org-id t]
                             {:builder-fn rs/as-unqualified-kebab-maps})
                           :n))]
      (is (= 2 (count-type "sports-federation")) "old-value revisions seeded")
      (org-type-association/migrate-up {:db (test-db)})
      (is (zero? (count-type "sports-federation")) "no sports-federation revisions remain")
      (is (<= 2 (count-type "association")) "revisions rewritten in place")
      ;; Idempotent: a second run is a no-op and leaves the same end state.
      (org-type-association/migrate-up {:db (test-db)})
      (is (zero? (count-type "sports-federation")))
      (is (<= 2 (count-type "association")))
      (let [migrated (backend-org/get-org (test-db) org-id)]
        (is (= "association" (:type migrated)) "org_current view serves the migrated value")
        (is (= "registered-association" (core/org-type->owner (:type migrated)))
            "owner-lock enum derives from the renamed type")))))

(deftest org-type-association-schema-test
  (testing "type \"association\" passes the org schema; the retired value does not"
    (let [org  (first (create-test-orgs))
          base (backend-org/get-org (test-db) (:id org))]
      (is (m/validate org-schema/org (assoc base :type "association")))
      (is (not (m/validate org-schema/org (assoc base :type "sports-federation")))
          "the retired enum value no longer validates")
      ;; update path accepts the new value end-to-end
      (backend-org/update-org! (test-db) (:id org)
                               (assoc base :type "association") nil)
      (is (= "association" (:type (backend-org/get-org (test-db) (:id org))))))))

(comment
  (clojure.test/run-test-var #'owner-org-assignment-authz-test)
  (clojure.test/run-test-var #'cross-org-view-users-test)
  (clojure.test/run-test-var #'cross-org-update-org-data-test)
  (clojure.test/run-test-var #'get-org-users-test)
  (clojure.test/run-test-var #'create-org-invalid-data-test)
  (clojure.test/run-test-var #'create-org-success-test)
  (clojure.test/run-test-var #'update-org-ptv-config-test))

;;; --- Edit grants in bulk (lipas.backend.org-grants) ---

(defn- post-action
  [user path body]
  (let [resp (test-app (-> (mock/request :post (str "/api/actions/" path))
                           (mock/json-body body)
                           (test-utils/token-header (jwt/create-token user))))]
    (assoc resp :json (test-utils/safe-parse-json resp))))

(defn- set-site!
  "Append a revision to the site with `attrs` merged in."
  [admin lipas-id attrs]
  (core/upsert-sports-site!* (test-db) admin
                             (merge (core/get-sports-site (test-db) lipas-id)
                                    {:event-date (utils/timestamp)}
                                    attrs)))

(defn- grants-of [lipas-id]
  (set (map str (:edit-grants (core/get-sports-site (test-db) lipas-id)))))

(deftest grant-org-edit-access-test
  (let [admin    (test-utils/gen-admin-user :db-component (test-db))
        org-id   (catalog-org! editor+ptv-catalog)
        other-id (:id (first (create-test-orgs)))
        editor   (editor-of-org! org-id)
        [free owned granted] (mapv #(rule-matching-site! admin %) [9996001 9996002 9996003])
        _        (set-site! admin owned {:owner-org-id (str other-id)})
        _        (set-site! admin granted {:edit-grants [(str org-id)]})
        lipas-ids [free owned granted]]

    (testing "before the grant the org's editor can't save the site"
      (is (= 403 (:status (post-site editor (core/get-sports-site (test-db) free))))))

    (testing "only a LIPAS admin may preview or grant"
      (let [oa (test-utils/gen-org-admin-user org-id :db-component (test-db))]
        (is (= 403 (:status (post-action oa "preview-org-edit-grants"
                                         {:org-id org-id :site-filter {:city-codes [91]}}))))
        (is (= 403 (:status (post-action oa "grant-org-edit-access"
                                         {:org-id org-id :lipas-ids [free]}))))
        (is (empty? (grants-of free)))))

    (testing "the preview lists only grantable sites and counts the rest"
      (let [{:keys [status json]} (post-action admin "preview-org-edit-grants"
                                               {:org-id org-id
                                                :site-filter {:city-codes [91] :owners ["city"]}})
            by-id (into {} (map (juxt :lipas-id identity)) (:sites json))]
        (is (= 200 status))
        (is (contains? by-id free))
        (is (= {:owner "city" :city-code 91} (select-keys (by-id free) [:owner :city-code])))
        (is (not (contains? by-id owned)) "has an owner org, whose admin does the sharing")
        (is (not (contains? by-id granted)) "already granted")
        (is (= 1 (:owned-count json)))
        (is (= 1 (:granted-count json)))))

    (testing "statuses narrow the preview but don't make a filter on their own"
      (let [ids (fn [site-filter]
                  (->> (post-action admin "preview-org-edit-grants"
                                    {:org-id org-id :site-filter site-filter})
                       :json :sites (map :lipas-id) set))]
        (is (contains? (ids {:city-codes [91] :statuses ["active"]}) free))
        (is (not (contains? (ids {:city-codes [91] :statuses ["incorrect-data"]}) free)))
        (is (empty? (ids {:statuses ["active"]})))
        (is (empty? (ids {})))))

    (testing "granting touches only the site without an owner org and a grant"
      (let [{:keys [status json]} (post-action admin "grant-org-edit-access"
                                               {:org-id org-id :lipas-ids lipas-ids})
            site (core/get-sports-site (test-db) free)]
        (is (= 200 status))
        (is (= {:sites-granted 1 :sites-skipped 2} json))
        (is (= #{(str org-id)} (grants-of free)))
        (is (nil? (:owner-org-id site)) "still no owner org")
        (is (= "city" (:owner site)) "the owner label stays")
        (is (empty? (grants-of owned)))
        (is (= (str org-id) (str (:acting-org-id (last (revisions free))))))))

    (testing "the org sees the site as shared and its editor can save it"
      (let [rows (:json (post-action admin "get-org-sites-for-bulk" {:org-id org-id}))
            row  (first (filter #(= free (:lipas-id %)) rows))]
        (is (some? row))
        (is (false? (:owned? row))))
      (is (= 201 (:status (post-site editor (core/get-sports-site (test-db) free))))))

    (testing "unknown org is a 404"
      (is (= 404 (:status (post-action admin "grant-org-edit-access"
                                       {:org-id (random-uuid) :lipas-ids [free]})))))))

(deftest waive-org-edit-access-test
  (let [admin    (test-utils/gen-admin-user :db-component (test-db))
        org-id   (catalog-org! editor+ptv-catalog)
        other-id (:id (first (create-test-orgs)))
        oa       (test-utils/gen-org-admin-user org-id :db-component (test-db))
        member   (test-utils/gen-org-user org-id :db-component (test-db))
        other-oa (test-utils/gen-org-admin-user other-id :db-component (test-db))
        [unowned shared unrelated] (mapv #(rule-matching-site! admin %) [9996101 9996102 9996103])
        both     [(str org-id) (str other-id)]
        _        (set-site! admin unowned {:edit-grants both})
        _        (set-site! admin shared {:owner-org-id (str other-id) :edit-grants [(str org-id)]})
        lipas-ids [unowned shared unrelated]
        waive    (fn [user] (post-action user "waive-org-edit-access"
                                         {:org-id org-id :lipas-ids lipas-ids}))]
    (testing "requires :org/manage on the org giving the access up"
      (is (= 403 (:status (waive member))))
      (is (= 403 (:status (waive other-oa))))
      (is (= (set both) (grants-of unowned))))

    (testing "the org's admin gives up its own access, whoever granted it"
      (let [n-before              (count (revisions unrelated))
            {:keys [status json]} (waive oa)]
        (is (= 200 status))
        (is (= {:sites-waived 2 :sites-skipped 1} json))
        (is (= #{(str other-id)} (grants-of unowned)) "the other org's grant stays")
        (is (empty? (grants-of shared)))
        (is (= (str other-id) (str (:owner-org-id (core/get-sports-site (test-db) shared))))
            "ownership is untouched")
        (is (= n-before (count (revisions unrelated))) "a skipped site gets no revision")))

    (testing "the sites leave the org's list"
      (is (empty? (filter (comp (set lipas-ids) :lipas-id)
                          (:json (post-action oa "get-org-sites-for-bulk" {:org-id org-id}))))))))
