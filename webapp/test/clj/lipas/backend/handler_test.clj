(ns lipas.backend.handler-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures] :as t]
            [dk.ative.docjure.spreadsheet :as excel]
            [lipas.backend.core :as core]
            [lipas.backend.db.db :as db]
            [lipas.backend.jwt :as jwt]
            [lipas.data.status :as status]
            [lipas.schema.common :as common-schema]
            [lipas.schema.reminders :as reminders-schema]
            [lipas.schema.sports-sites :as sports-site-schema]
            [lipas.schema.users :as users-schema]
            [lipas.seed :as seed]
            [lipas.test-utils :refer [->json ->transit <-json <-transit] :as tu]
            [lipas.utils :as utils]
            [malli.core :as m]
            [malli.generator :as mg]
            [ring.mock.request :as mock]))

(defonce test-system (atom nil))

;;; Fixtures ;;;

(let [{:keys [once each]} (tu/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each))

(defn test-db [] (:lipas/db @test-system))
(defn test-search [] (:lipas/search @test-system))
(defn test-app [req] ((:lipas/app @test-system) req))

;;; The tests ;;;

;;; Location of interests ;;;

(deftest search-loi-by-type
  (let [loi-type "fishing-pier"
        loi-category "outdoor-recreation-facilities"
        loi (-> (tu/gen-loi!)
                (assoc :loi-type loi-type)
                (assoc :loi-category loi-category))
        _ (core/index-loi! (test-search) loi :sync)
        resp (test-app (-> (mock/request :get (str "/api/lois/type/" "fishing-pier"))
                           (mock/content-type "application/json")))
        response-loi (first (<-json (:body resp)))]
    (is (= loi-type (:loi-type response-loi)))))

(deftest search-loi-by-invalid-type
  (let [bad-request-response (test-app (-> (mock/request :get (str "/api/lois/type/kekkosen-ulkoilu"))
                                           (mock/content-type "application/json")))]
    ;; can we test that the exception is thrown?
    ;; we'd like to clean the output, now it floods it with an error message
    (is (= 400 (:status bad-request-response)))))

(deftest search-loi-by-category
  (let [loi-category "outdoor-recreation-facilities"
        loi (-> (tu/gen-loi!)
                (assoc :loi-type "fishing-pier")
                (assoc :loi-category loi-category))
        _ (core/index-loi! (test-search) loi :sync)
        resp (test-app (-> (mock/request :get (str "/api/lois/category/" loi-category))
                           (mock/content-type "application/json")))
        response-loi (first (<-json (:body resp)))]
    (is (= loi-category (:loi-category response-loi)))))

(deftest get-loi-by-id
  (let [{:keys [id] :as loi} (-> (tu/gen-loi!)
                                 (assoc :loi-type "fishing-pier")
                                 (assoc :loi-category "outdoor-recreation-facilities")
                                 (select-keys [:id :event-date :geometries :status
                                               :loi-type :loi-category]))
        _ (core/index-loi! (test-search) loi :sync)
        resp (test-app (-> (mock/request :get (str "/api/lois/" id))
                           (mock/content-type "application/json")))
        response-loi (<-json (:body resp))]
    (is (= 200 (:status resp)))
    (is (= loi response-loi))))

(deftest loi-api-returns-all-fields
  (let [loi (-> (tu/gen-loi!)
                (assoc :name {:fi "Testikohde" :en "Test location"})
                (assoc :description {:fi "Kuvaus" :en "Description"})
                (assoc :loi-type "hazard")
                (assoc :loi-category "water-conditions"))
        _ (core/index-loi! (test-search) loi :sync)]

    (testing "Single LOI endpoint includes name and description"
      (let [resp (test-app (-> (mock/request :get (str "/api/lois/" (:id loi)))
                               (mock/content-type "application/json")))
            body (<-json (:body resp))]
        (is (= 200 (:status resp)))
        (is (= {:fi "Testikohde" :en "Test location"} (:name body)))
        (is (= {:fi "Kuvaus" :en "Description"} (:description body)))))

    (testing "LOI list endpoint includes name and description"
      (let [resp (test-app (-> (mock/request :get "/api/lois/type/hazard")
                               (mock/content-type "application/json")))
            body (<-json (:body resp))
            found (first (filter #(= (:id loi) (:id %)) body))]
        (is (= 200 (:status resp)))
        (is (some? found) "LOI should be found in results")
        (is (= {:fi "Testikohde" :en "Test location"} (:name found)))
        (is (= {:fi "Kuvaus" :en "Description"} (:description found)))))))

(deftest search-loi-by-invalid-category
  (let [loi-category "kekkonen-666-category"
        loi (-> (tu/gen-loi!)
                (assoc :loi-category loi-category))
        _ (core/index-loi! (test-search) loi :sync)
        response (test-app (-> (mock/request :get (str "/api/lois/category/" loi-category))
                               (mock/content-type "application/json")))]
    (is (= 400 (:status response)))))

(deftest search-loi-by-status
  (let [geometry {:features [{:geometry {:coordinates [25.974759578704834 67.703125]
                                         :type "Point"}
                              :type "Feature"}]
                  :type "FeatureCollection"}
        lois-with-every-status [{:event-date "1901-02-13T12:40:08.957Z"
                                 :geometries geometry
                                 :id (java.util.UUID/randomUUID)
                                 :loi-category "outdoor-recreation-facilities"
                                 :loi-type "mooring-ring"
                                 :status "planning"}
                                {:event-date "1994-12-17T07:45:51.186Z"
                                 :geometries geometry
                                 :id (java.util.UUID/randomUUID)
                                 :loi-category "outdoor-recreation-facilities"
                                 :loi-type "canopy"
                                 :status "planned"}
                                {:event-date "1997-07-26T13:43:03.959Z"
                                 :geometries geometry
                                 :id (java.util.UUID/randomUUID)
                                 :loi-category "outdoor-recreation-facilities"
                                 :loi-type "dog-swimming-area"
                                 :status "active"}
                                {:event-date "2015-12-24T16:31:49.045Z"
                                 :geometries geometry
                                 :id (java.util.UUID/randomUUID)
                                 :loi-category "outdoor-recreation-facilities"
                                 :loi-type "historical-structure"
                                 :status "out-of-service-temporarily"}
                                {:event-date "1900-07-01T15:50:31.924Z"
                                 :geometries geometry
                                 :id (java.util.UUID/randomUUID)
                                 :loi-category "outdoor-recreation-facilities"
                                 :loi-type "canopy"
                                 :status "out-of-service-permanently"}
                                {:event-date "1900-07-01T15:50:31.924Z"
                                 :geometries geometry
                                 :id (java.util.UUID/randomUUID)
                                 :loi-category "outdoor-recreation-facilities"
                                 :loi-type "parking-spot"
                                 :status "incorrect-data"}]
        _ (doseq [loi lois-with-every-status] (core/index-loi! (test-search) loi :sync))
        responses (mapv #(test-app (-> (mock/request :get (str "/api/lois/status/" %))
                                       (mock/content-type "application/json")))
                        (keys status/statuses))
        bodies (mapv (comp first <-json :body) responses)]
    (is (= "planning" (:status (nth bodies 0))))
    (is (= "planned" (:status (nth bodies 1))))
    (is (= "active" (:status (nth bodies 2))))
    (is (= "out-of-service-temporarily" (:status (nth bodies 3))))
    (is (= "out-of-service-permanently" (:status (nth bodies 4))))
    (is (= "incorrect-data" (:status (nth bodies 5))))))

(deftest search-lois-by-location
  (let [loi-a {:event-date "1901-02-13T12:40:08.957Z"
               :geometries {:features
                            [{:geometry
                              {:coordinates [25 65]
                               :type "Point"}
                              :type "Feature"}]
                            :type "FeatureCollection"}
               :id "fff0ec1a-d12c-4145-bb56-729396ad90ff"
               :loi-category "outdoor-recreation-facilities"
               :loi-type "mooring-ring"
               :status "active"}
        loi-b {:event-date "1901-02-13T12:40:08.957Z"
               :geometries {:features
                            [{:geometry
                              {:coordinates [25 70]
                               :type "Point"}
                              :type "Feature"}]
                            :type "FeatureCollection"}
               :id "a4c29b32-73bd-465f-ace1-06d50a1838ce"
               :loi-category "outdoor-recreation-facilities"
               :loi-type "mooring-ring"
               :status "active"}
        body-params {:location {:lon 25.0
                                :lat 68.0
                                :distance 1000}
                     :loi-statuses ["active"]}]
    (core/index-loi! (test-search) loi-a :sync)
    (core/index-loi! (test-search) loi-b :sync)
    (let [;; /actions/search-lois enforces :loi/view now — see
          ;; search-lois-requires-loi-view-test.
          token (jwt/create-token (tu/gen-admin-user :db-component (test-db)))
          response (<-json (:body
                             (test-app (-> (mock/request :post (str "/api/actions/search-lois"))
                                           (mock/content-type "application/json")
                                           (mock/body (->json body-params))
                                           (tu/token-header token)))))]
      (is (= 2 (:total response)))
      (is (= [(:id loi-b) (:id loi-a)] (map :id (:results response)))
          "the LOI nearer the origin (lat 70 is 2° away, lat 65 3°) comes first"))))

(deftest search-lois-without-location-test
  ;; `:location` is optional in search-lois-payload, but the distance-decay
  ;; arithmetic in core/->lois-es-query used to run eagerly in the `let`, so a
  ;; request that omitted it died on `(* nil ...)` and answered 500 — which also
  ;; made the function's own `default-query` fallback unreachable.
  (let [->loi (fn [id status coords]
                {:event-date "1901-02-13T12:40:08.957Z"
                 :geometries {:features [{:geometry {:coordinates coords
                                                     :type "Point"}
                                          :type "Feature"}]
                              :type "FeatureCollection"}
                 :id id
                 :loi-category "outdoor-recreation-facilities"
                 :loi-type "mooring-ring"
                 :status status})
        active (->loi "0f4f6bbe-9a1e-4d1e-8a1c-2d2c1f0f7a11" "active" [25 65])
        retired (->loi "1b3c0d2e-5f6a-4b7c-8d9e-0a1b2c3d4e5f"
                       "out-of-service-permanently" [25 70])
        token (jwt/create-token (tu/gen-admin-user :db-component (test-db)))
        call (fn [body]
               (test-app (-> (mock/request :post "/api/actions/search-lois")
                             (mock/content-type "application/json")
                             (mock/body (->json body))
                             (tu/token-header token))))]
    (core/index-loi! (test-search) active :sync)
    (core/index-loi! (test-search) retired :sync)

    (testing "no location, statuses given: 200 and the filter is still applied"
      (let [resp (call {:loi-statuses ["active"]})
            statuses (->> resp :body <-json :results (map :status) set)]
        (is (= 200 (:status resp)))
        (is (contains? statuses "active"))
        (is (not (contains? statuses "out-of-service-permanently"))
            "the status filter must survive the missing location")))

    (testing "no location and no statuses: 200, unfiltered"
      (let [resp (call {})]
        (is (= 200 (:status resp)))
        (is (seq (-> resp :body <-json :results)))))

    (testing "a partial location is rejected by coercion, never reaching the query builder"
      ;; :distance is the value that used to blow up. It can only ever be nil
      ;; here by omitting :location entirely — the schema requires all three
      ;; keys once :location is present — so this pins where that guarantee
      ;; comes from.
      (doseq [location [{:lon 25.0 :lat 68.0}
                        {:lon 25.0 :distance 1000}
                        {:lat 68.0 :distance 1000}]]
        (is (= 400 (:status (call {:location location
                                   :loi-statuses ["active"]})))
            (str "partial location " (pr-str location)))))))

;; These three routes had their privilege check commented out from an
;; experimental phase (`#_#_` on the heatmap pair, a `;`-block on search-lois),
;; so the only enforcement was client-side. The FE already refuses to call them
;; without the privilege; these tests pin the server side.
;;
;; Each asserts 401 / 403 / not-400-or-403 in turn. The third case is the one
;; that matters most: without it, a body that drifts out of sync with the route
;; schema would 400 before the gate and the 401/403 assertions would pass while
;; proving nothing.

(deftest search-lois-requires-loi-view-test
  (let [body {:location {:lon 25.0 :lat 68.0 :distance 1000}
              :loi-statuses ["active"]}
        call (fn [token]
               (test-app (cond-> (-> (mock/request :post "/api/actions/search-lois")
                                     (mock/content-type "application/json")
                                     (mock/body (->json body)))
                           token (tu/token-header token))))]
    (testing "anonymous"
      (is (= 401 (:status (call nil)))))

    (testing "signed in without :loi/view"
      (let [token (jwt/create-token (tu/gen-regular-user :db-component (test-db)))]
        (is (= 403 (:status (call token))))))

    (testing "a holder of :loi/view gets through to the handler"
      ;; activities-manager is the role that actually carries :loi/view.
      (let [user (tu/gen-user {:db? true
                               :db-component (test-db)
                               :permissions {:roles [{:role "activities-manager"
                                                      :activity ["outdoor-recreation-areas"]}]}})
            resp (call (jwt/create-token user))]
        (is (not (contains? #{400 401 403} (:status resp)))
            (str "expected to clear coercion and the gate, got " (:status resp)))))))

(deftest heatmap-requires-analysis-privilege-test
  (let [bbox {:min-x 24.0 :max-x 25.0 :min-y 60.0 :max-y 61.0}
        bodies {"/api/actions/create-heatmap" {:zoom 8
                                               :bbox bbox
                                               :dimension "density"}
                "/api/actions/get-heatmap-facets" {:bbox bbox}}
        call (fn [path token]
               (test-app (cond-> (-> (mock/request :post path)
                                     (mock/content-type "application/json")
                                     (mock/body (->json (get bodies path))))
                           token (tu/token-header token))))]
    (doseq [path (keys bodies)]
      (testing (str path " anonymous")
        (is (= 401 (:status (call path nil))) path))

      (testing (str path " signed in without :analysis-tool/use")
        (let [user (tu/gen-user {:db? true
                                 :db-component (test-db)
                                 :permissions {:roles []}})]
          (is (= 403 (:status (call path (jwt/create-token user)))) path)))

      ;; Regression: city-manager gets :analysis-tool/use via `basic`, scoped
      ;; to its city. The UI showed the tab while the endpoint answered 403.
      (doseq [role [{:role "city-manager" :city-code [91]}
                    {:role "analysis-user"}]]
        (testing (str path " " (:role role) " gets through")
          (let [user (tu/gen-user {:db? true
                                   :db-component (test-db)
                                   :permissions {:roles [role]}})
                resp (call path (jwt/create-token user))]
            (is (not (contains? #{400 401 403} (:status resp)))
                (str path " expected to clear coercion and the gate, got "
                     (:status resp)))))))))

(comment
  (t/run-test search-loi-by-status)
  (t/run-test search-lois-by-location))

;; Registration (request-registration + register) is covered in
;; lipas.backend.registration-test.

(deftest login-failure-test
  (let [resp (test-app (-> (mock/request :post "/api/actions/login")
                           (mock/content-type "application/json")
                           (tu/auth-header "this" "fails")))]
    (is (= (:status resp) 401))))

(deftest login-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        resp (test-app (-> (mock/request :post "/api/actions/login")
                           (mock/content-type "application/json")
                           (tu/auth-header (:username user) (:password user))))
        body (<-json (:body resp))]
    (is (= 200 (:status resp)))
    (is (= (:email user) (:email body)))))

;; `:status` used to be inert: nothing read it during authentication, so
;; deactivating an account via /actions/update-user-status changed nothing and
;; a GDPR-archived user kept logging in and renewing tokens forever.
(deftest archived-user-cannot-log-in-test
  (let [user (tu/gen-user {:db? true :db-component (test-db) :status "archived"})
        resp (test-app (-> (mock/request :post "/api/actions/login")
                           (mock/content-type "application/json")
                           (tu/auth-header (:username user) (:password user))))]
    (is (= 401 (:status resp)))))

(deftest archived-user-cannot-refresh-login-test
  ;; The token itself stays cryptographically valid until it expires — we
  ;; can't revoke it without per-request state. What must not happen is
  ;; renewing it, which would keep an archived account alive indefinitely.
  (let [user (tu/gen-user {:db? true :db-component (test-db) :status "archived"})
        token (jwt/create-token user)
        resp (test-app (-> (mock/request :get "/api/actions/refresh-login")
                           (mock/content-type "application/json")
                           (tu/token-header token)))]
    (is (= 401 (:status resp)))))

(deftest active-user-can-still-log-in-and-refresh-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        login (test-app (-> (mock/request :post "/api/actions/login")
                            (mock/content-type "application/json")
                            (tu/auth-header (:username user) (:password user))))
        refresh (test-app (-> (mock/request :get "/api/actions/refresh-login")
                              (mock/content-type "application/json")
                              (tu/token-header (jwt/create-token user))))]
    (is (= 200 (:status login)))
    (is (= 200 (:status refresh)))))

(deftest refresh-login-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token1 (jwt/create-token user :terse? true)
        _ (Thread/sleep 1000) ; to see effect between timestamps
        resp (test-app (-> (mock/request :get "/api/actions/refresh-login")
                           (mock/content-type "application/json")
                           (tu/token-header token1)))
        body (<-json (:body resp))
        token2 (:token body)

        exp-old (:exp (jwt/unsign token1))
        exp-new (:exp (jwt/unsign token2))]

    (is (= 200 (:status resp)))
    (is (> exp-new exp-old))))

;; TODO how to test side-effects? (sending email)
(deftest request-password-reset-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        resp (test-app (-> (mock/request :post "/api/actions/request-password-reset")
                           (mock/content-type "application/json")
                           (mock/body (->json (assoc (select-keys user [:email])
                                                     :reset-url "https://localhost/passu-hukassa")))))]
    (is (= 200 (:status resp)))))

;; The reset link carries a 7-day login token, so an attacker-chosen host would
;; be account takeover for any address they name. Same whitelist as
;; order-magic-link — see order-magic-link-login-url-whitelist-test.
(deftest request-password-reset-url-whitelist-test
  (let [user (tu/gen-regular-user :db-component (test-db))]
    (testing "an off-domain reset-url is rejected"
      (let [resp (test-app (-> (mock/request :post "/api/actions/request-password-reset")
                               (mock/content-type "application/json")
                               (mock/body (->json {:email (:email user)
                                                   :reset-url "https://bad-attacker.fi/x"}))))]
        (is (= 400 (:status resp)))))

    (testing "a whitelisted prefix on an attacker host is rejected"
      (let [resp (test-app (-> (mock/request :post "/api/actions/request-password-reset")
                               (mock/content-type "application/json")
                               (mock/body (->json {:email (:email user)
                                                   :reset-url "https://lipas.fi.attacker.example/x"}))))]
        (is (= 400 (:status resp)))))

    (testing "a missing reset-url is rejected rather than silently emailing a bare token"
      (let [resp (test-app (-> (mock/request :post "/api/actions/request-password-reset")
                               (mock/content-type "application/json")
                               (mock/body (->json {:email (:email user)}))))]
        (is (= 400 (:status resp)))))))

;; Was request-password-reset-email-not-found-test, which asserted the 404 that
;; made this an account-existence oracle. An unauthenticated caller must not be
;; able to tell a registered address from an unregistered one.
(deftest request-password-reset-does-not-leak-account-existence-test
  (let [known (tu/gen-regular-user :db-component (test-db))
        ask (fn [email]
              (test-app (-> (mock/request :post "/api/actions/request-password-reset")
                            (mock/content-type "application/json")
                            (mock/body (->json {:email email
                                                :reset-url "https://localhost/passu-hukassa"})))))
        known-resp (ask (:email known))
        unknown-resp (ask "definitely-not-a-user@example.invalid")]
    (is (= 200 (:status known-resp)))
    (is (= (:status known-resp) (:status unknown-resp))
        "a registered and an unregistered address must be indistinguishable by status")
    (is (= (<-json (:body known-resp)) (<-json (:body unknown-resp)))
        "...and by response body")))

(deftest order-magic-link-does-not-leak-account-existence-test
  ;; Same oracle, same fix: this used to 404 :user-not-found for an unknown
  ;; address.
  (let [known (tu/gen-regular-user :db-component (test-db))
        ask (fn [email]
              (test-app (-> (mock/request :post "/api/actions/order-magic-link")
                            (mock/content-type "application/json")
                            (mock/body (->json {:email email
                                                :login-url "https://localhost/#/kirjaudu"
                                                :variant "lipas"})))))
        known-resp (ask (:email known))
        unknown-resp (ask "definitely-not-a-user@example.invalid")]
    (is (= 200 (:status known-resp)))
    (is (= (:status known-resp) (:status unknown-resp))
        "a registered and an unregistered address must be indistinguishable by status")
    (is (= (<-json (:body known-resp)) (<-json (:body unknown-resp)))
        "...and by response body")))

(defn- reset-password [body & [session-token]]
  (test-app (cond-> (-> (mock/request :post "/api/actions/reset-password")
                        (mock/content-type "application/json")
                        (mock/body (->json body)))
              session-token (tu/token-header session-token))))

(defn- reset-token [user & {:keys [valid-seconds] :or {valid-seconds 3600}}]
  (let [emailer (tu/create-test-emailer)]
    (with-redefs [core/password-reset-valid-seconds valid-seconds]
      (core/send-password-reset-link! (test-db) emailer
                                      {:email (:email user)
                                       :reset-url "https://localhost/passu-hukassa"}))
    (second (re-find #"\?token=([A-Za-z0-9._-]+)" (:plain (first @(:sent-emails emailer)))))))

(deftest reset-password-test
  (let [user (tu/gen-regular-user :db-component (test-db))]
    (is (= 200 (:status (reset-password {:token (reset-token user) :password "blablaba"}))))))

(deftest reset-password-expired-token-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (reset-token user :valid-seconds 0)
        _ (Thread/sleep 1100) ; JWT exp is whole seconds
        resp (reset-password {:token token :password "blablaba"})]
    (is (= 400 (:status resp)))
    (is (= "invalid-password-reset-token" (:type (<-json (:body resp)))))))

(deftest reset-password-rejects-sessions-test
  ;; A session must not be able to set a password: a stolen 6h token would
  ;; become permanent ownership of the account.
  (let [user (tu/gen-regular-user :db-component (test-db))
        session (jwt/create-token user)
        magic-link (jwt/create-token user :terse? true)]
    (testing "as the header, without a link token"
      (is (= 400 (:status (reset-password {:password "blablaba"} session)))))
    (testing "in place of the link token"
      (doseq [token [session magic-link]]
        (is (= 400 (:status (reset-password {:token token :password "blablaba"}))))))
    (testing "the password is unchanged"
      (is (= 200 (:status (test-app (-> (mock/request :post "/api/actions/login")
                                        (tu/auth-header (:username user) (:password user))))))))))

(deftest reset-password-link-lifecycle-test
  ;; A link names the account's address and password hash at issue time; both
  ;; must still match when it is used.
  (let [user (tu/gen-regular-user :db-component (test-db))]
    (testing "a reset token is not a session"
      (is (= 401 (:status (test-app (-> (mock/request :get "/api/actions/refresh-login")
                                        (tu/token-header (reset-token user))))))))
    (testing "an older link dies when a newer one is used"
      (let [older (reset-token user)
            newer (reset-token user)]
        (is (= 200 (:status (reset-password {:token newer :password "lifecycle-1"}))))
        (is (= 400 (:status (reset-password {:token older :password "lifecycle-2"}))))))
    (testing "an email change voids links sent to the old inbox"
      (let [token     (reset-token user)
            new-email (str "reset-" (random-uuid) "@example.com")]
        (is (= 1 (db/change-user-email! (test-db) {:id        (:id user)
                                                   :old-email (:email user)
                                                   :email     new-email
                                                   :username  (:username user)})))
        (is (= 400 (:status (reset-password {:token token :password "lifecycle-3"}))))))
    (testing "an archived account can't be reset"
      (let [other (tu/gen-regular-user :db-component (test-db))
            token (reset-token other)]
        (core/update-user-status! (test-db) (assoc other :status "archived"))
        (is (= 400 (:status (reset-password {:token token :password "lifecycle-4"}))))))))

(deftest send-magic-link-requires-admin-test
  (let [admin (tu/gen-regular-user :db-component (test-db))
        user (-> (tu/gen-user {:db? false})
                 (dissoc :password :id))
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/send-magic-link")
                           (mock/content-type "application/json")
                           (mock/body (->json {:user user
                                               :login-url "https://localhost"
                                               :variant "lipas"}))
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

;;; Impersonation ;;;

(deftest impersonate-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        target (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/impersonate")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (str (:id target))}))
                           (tu/token-header token)))
        body (<-json (:body resp))
        claims (jwt/unsign (:token body))]
    (is (= 200 (:status resp)))
    (is (= (:email target) (:email body)))

    (testing "impersonator is exposed in body and baked into the token"
      (is (= (str (:id admin)) (-> body :impersonator :id)))
      (is (= (:email admin) (-> body :impersonator :email)))
      (is (= (:email admin) (-> claims :impersonator :email))))

    (testing "token expiry is capped to the impersonation TTL"
      (is (<= (:exp claims)
              (+ (quot (System/currentTimeMillis) 1000)
                 core/impersonation-token-valid-seconds))))

    (testing "token grants the target user's identity"
      (let [resp2 (test-app (-> (mock/request :get "/api/actions/refresh-login")
                                (mock/content-type "application/json")
                                (tu/token-header (:token body))))
            body2 (<-json (:body resp2))]
        (is (= 200 (:status resp2)))
        (is (= (:email target) (:email body2)))))

    (testing "audit events are recorded on both users"
      (let [target-events (->> (core/get-user (test-db) (:email target))
                               :history :events)
            admin-events (->> (core/get-user (test-db) (:email admin))
                              :history :events)
            started (first (filter #(= "impersonation-started" (:event %)) target-events))
            performed (first (filter #(= "impersonated-user" (:event %)) admin-events))]
        (is (= (str (:id admin)) (:impersonator-id started)))
        (is (= (str (:id target)) (:target-id performed)))
        (testing "events reference the other party by id only, never email"
          ;; The events land in the OTHER party's history row, where GDPR
          ;; removal could never scrub an embedded address.
          (is (nil? (:impersonator-email started)))
          (is (nil? (:target-email performed))))))))

(deftest impersonate-requires-privilege-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        target (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user)
        resp (test-app (-> (mock/request :post "/api/actions/impersonate")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (str (:id target))}))
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

(deftest impersonate-admin-not-allowed-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        other-admin (tu/gen-admin-user :db-component (test-db))
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/impersonate")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (str (:id other-admin))}))
                           (tu/token-header token)))
        body (<-json (:body resp))]
    (is (= 403 (:status resp)))
    (is (= "impersonation-not-allowed" (:type body)))))

(deftest impersonate-self-not-allowed-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/impersonate")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (str (:id admin))}))
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

(deftest refresh-login-preserves-impersonation-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        target (tu/gen-regular-user :db-component (test-db))
        imp-body (core/impersonate! (test-db) admin (str (:id target)))
        resp (test-app (-> (mock/request :get "/api/actions/refresh-login")
                           (mock/content-type "application/json")
                           (tu/token-header (:token imp-body))))
        body (<-json (:body resp))
        claims (jwt/unsign (:token body))]
    (is (= 200 (:status resp)))
    (is (= (:email target) (:email body)))

    (testing "refresh keeps the impersonator in body and token claims"
      (is (= (:email admin) (-> body :impersonator :email)))
      (is (= (:email admin) (-> claims :impersonator :email))))

    (testing "refresh does not extend expiry beyond the impersonation TTL"
      (is (<= (:exp claims)
              (+ (quot (System/currentTimeMillis) 1000)
                 core/impersonation-token-valid-seconds))))))

(deftest update-user-permissions-test
  ;; Updating permissions has side-effect of publshing drafts the user
  ;; has done earlier to sites where permissions are now being
  ;; granted
  (let [admin (tu/gen-admin-user :db-component (test-db))
        user (tu/gen-regular-user :db-component (test-db))

        ;; Add 'draft' which is expected to get publshed as side-effect
        event-date (utils/timestamp)
        draft? true
        site (-> (tu/gen-sports-site)
                 (assoc :event-date event-date)
                 (assoc :status "active")
                 (assoc :lipas-id 123))
        _ (core/upsert-sports-site!* (test-db) user site draft?)

        perms {:roles [{:role :admin}]}
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/update-user-permissions")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (:id user)
                                               :permissions perms
                                               :login-url "https://localhost"}))
                           (tu/token-header token)))

        site-log (->> (core/get-sports-site-history (test-db) 123)
                      (utils/index-by :event-date))]
    (is (= 200 (:status resp)))
    (is (= perms
           (-> (core/get-user (test-db) (:email user))
               :permissions)))
    (is (= "active" (:status (get site-log event-date))))))

(deftest update-user-permissions-requires-admin-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user)
        resp (test-app (-> (mock/request :post "/api/actions/update-user-permissions")
                           (mock/content-type "application/json")
                           (mock/body (-> user
                                          (select-keys [:id :permissions])
                                          (assoc :login-url "https://localhost")
                                          ->json))
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

(deftest update-user-data-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user :terse? true)
        user-data (mg/generate users-schema/user-data-schema)
        resp (test-app (-> (mock/request :post "/api/actions/update-user-data")
                           (mock/content-type "application/json")
                           (mock/body (->json user-data))
                           (tu/token-header token)))
        user-data2 (-> resp :body <-json)]
    (is (= 200 (:status resp)))
    (is (= user-data user-data2))))

(deftest update-user-status-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        user (tu/gen-user {:db? true :db-component (test-db) :status "active"})
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/update-user-status")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (:id user) :status "archived"}))
                           (tu/token-header token)))
        user2 (-> resp :body <-json)]
    (is (= 200 (:status resp)))
    (is (= "archived" (:status user2)))))

(deftest update-user-status-requires-admin-test
  (let [admin (tu/gen-regular-user :db-component (test-db))
        user (tu/gen-user {:db? true :db-component (test-db) :status "active"})
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/update-user-status")
                           (mock/content-type "application/json")
                           (mock/body (->json {:id (:id user) :status "archived"}))
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

(deftest send-magic-link-test
  (let [admin (tu/gen-admin-user :db-component (test-db))
        user (-> (tu/gen-user {:db? false})
                 (dissoc :password :id))
        token (jwt/create-token admin)
        resp (test-app (-> (mock/request :post "/api/actions/send-magic-link")
                           (mock/content-type "application/json")
                           (mock/body (->json {:user user
                                               :login-url "https://localhost"
                                               :variant "lipas"}))
                           (tu/token-header token)))]
    (is (= 200 (:status resp)))))

(deftest order-magic-link-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        resp (test-app (-> (mock/request :post "/api/actions/order-magic-link")
                           (mock/content-type "application/json")
                           (mock/body (->json {:email (:email user)
                                               :login-url "https://localhost"
                                               :variant "lipas"}))))]
    (is (= 200 (:status resp)))))

(deftest order-magic-link-login-url-whitelist-test
  (let [order (fn [login-url]
                (test-app (-> (mock/request :post "/api/actions/order-magic-link")
                              (mock/content-type "application/json")
                              (mock/body (->json {:email "kissa@koira.fi"
                                                  :login-url login-url
                                                  :variant "lipas"})))))]
    (testing "an unrelated host is rejected"
      (is (= 400 (:status (order "https://bad-attacker.fi")))))

    ;; The whitelist used to be a bare str/starts-with? check, so every host
    ;; that merely BEGAN with an allowed origin walked straight through.
    (testing "a host that only prefixes an allowed origin is rejected"
      (doseq [url ["https://lipas.fi.attacker.example/x"
                   "https://localhost.attacker.example/x"
                   "https://liikuntapaikat.lipas.fi.evil.test/x"]]
        (is (= 400 (:status (order url))) url)))

    (testing "userinfo that makes an attacker host read as ours is rejected"
      (doseq [url ["https://lipas.fi@attacker.example/x"
                   "https://lipas.fi:443@attacker.example/x"]]
        (is (= 400 (:status (order url))) url)))

    (testing "non-https schemes are rejected"
      (doseq [url ["http://lipas.fi/x"
                   "javascript:alert(1)//lipas.fi"]]
        (is (= 400 (:status (order url))) url)))

    (testing "the real LIPAS hosts are still accepted"
      (doseq [url ["https://localhost"
                   "https://localhost/#/kirjaudu"
                   "https://lipas.fi/#/kirjaudu"
                   "https://www.lipas.fi/#/kirjaudu"
                   "https://liikuntapaikat.lipas.fi/#/kirjaudu"
                   "https://lipas-dev.cc.jyu.fi/#/kirjaudu"
                   "https://test.lipas.fi/#/kirjaudu"]]
        ;; 404 = passed coercion, then no such user. Not 400.
        (is (not= 400 (:status (order url))) url)))

    (testing "only the exact host is allowed, not its subdomains or extensions"
      (doseq [url ["https://x.test.lipas.fi/#/kirjaudu"
                   "https://test.lipas.fi.attacker.example/#/kirjaudu"
                   "https://attacker-test.lipas.fi/#/kirjaudu"]]
        (is (= 400 (:status (order url))) url)))))

(deftest upsert-sports-site-draft-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user)
        site (-> (tu/gen-sports-site)
                 (assoc :status "active")
                 (assoc :renovations [{:year 2020
                                       :type "major-renovation"
                                       :description {:fi "Peruskorjaus"}}
                                      {:year 2023
                                       :type "other-maintenance"}])
                 (dissoc :lipas-id))
        resp (test-app (-> (mock/request :post "/api/sports-sites?draft=true")
                           (mock/content-type "application/json")
                           (mock/body (->json site))
                           (tu/token-header token)))]
    (is (= 201 (:status resp)))))

(deftest upsert-invalid-sports-site-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user)
        site (-> (tu/gen-sports-site)
                 (assoc :status "kebab")
                 (dissoc :lipas-id))
        resp (test-app (-> (mock/request :post "/api/sports-sites?draft=true")
                           (mock/content-type "application/json")
                           (mock/body (->json site))
                           (tu/token-header token)))]
    (is (= 400 (:status resp)))))

(deftest upsert-sports-site-no-permissions-test
  (let [user (tu/gen-user)
        _ (as-> user $
            (dissoc $ :permissions)
            (core/add-user! (test-db) $))
        user (core/get-user (test-db) (:email user))
        token (jwt/create-token user)
        site (-> (tu/gen-sports-site)
                 (assoc :status "active"))
        resp (test-app (-> (mock/request :post "/api/sports-sites")
                           (mock/content-type "application/json")
                           (mock/body (->json site))
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

(deftest upsert-sports-site-images-manager-test
  (testing "images-manager can save an images-only revision"
    (let [city-code 430 ; Loimaa
          admin (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc-in [:location :city :city-code] city-code)
                   (dissoc :images))
          saved (core/upsert-sports-site!* (test-db) admin site)
          manager (tu/gen-user
                    {:db? true
                     :db-component (test-db)
                     :permissions {:roles [{:role "images-manager"
                                            :city-code [city-code]}]}})
          token (jwt/create-token manager)
          updated (assoc saved
                         :event-date (str (java.time.Instant/now))
                         :images [{:url "https://loimaa.fi/img/a.jpg"
                                   :alt-text {:fi "alt"}
                                   :copyright {:fi "© 2026 Loimaa CC BY 4.0"}}])
          resp (test-app (-> (mock/request :post "/api/sports-sites")
                             (mock/content-type "application/json")
                             (mock/body (->json updated))
                             (tu/token-header token)))]
      (is (= 201 (:status resp)))))

  (testing "images-manager cannot save non-images changes"
    (let [city-code 430
          admin (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc-in [:location :city :city-code] city-code))
          saved (core/upsert-sports-site!* (test-db) admin site)
          manager (tu/gen-user
                    {:db? true
                     :db-component (test-db)
                     :permissions {:roles [{:role "images-manager"
                                            :city-code [city-code]}]}})
          token (jwt/create-token manager)
          updated (assoc saved
                         :event-date (str (java.time.Instant/now))
                         :name "Renamed by images-manager")
          resp (test-app (-> (mock/request :post "/api/sports-sites")
                             (mock/content-type "application/json")
                             (mock/body (->json updated))
                             (tu/token-header token)))]
      (is (= 403 (:status resp)))))

  (testing "images-manager scoped to another city cannot save"
    (let [admin (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc-in [:location :city :city-code] 430))
          saved (core/upsert-sports-site!* (test-db) admin site)
          manager (tu/gen-user
                    {:db? true
                     :db-component (test-db)
                     :permissions {:roles [{:role "images-manager"
                                            :city-code [999]}]}})
          token (jwt/create-token manager)
          updated (assoc saved
                         :event-date (str (java.time.Instant/now))
                         :images [{:url "https://loimaa.fi/img/a.jpg"
                                   :alt-text {:fi "alt"}
                                   :copyright {:fi "© 2026 Loimaa CC BY 4.0"}}])
          resp (test-app (-> (mock/request :post "/api/sports-sites")
                             (mock/content-type "application/json")
                             (mock/body (->json updated))
                             (tu/token-header token)))]
      (is (= 403 (:status resp)))))

  (testing "a user with :site/save-api but without :site/edit-images cannot change images"
    (let [city-code 430
          admin (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc-in [:location :city :city-code] city-code)
                   (dissoc :images))
          saved (core/upsert-sports-site!* (test-db) admin site)
          manager (tu/gen-city-manager-user city-code :db-component (test-db))
          token (jwt/create-token manager)
          updated (assoc saved
                         :event-date (str (java.time.Instant/now))
                         :images [{:url "https://loimaa.fi/img/city-manager.jpg"
                                   :alt-text {:fi "alt"}
                                   :copyright {:fi "© 2026 Loimaa CC BY 4.0"}}])
          resp (test-app (-> (mock/request :post "/api/sports-sites")
                             (mock/content-type "application/json")
                             (mock/body (->json updated))
                             (tu/token-header token)))]
      (is (= 403 (:status resp)))))

  (testing "a user with :site/save-api can still edit other fields of a site that has images"
    (let [city-code 430
          admin (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc-in [:location :city :city-code] city-code)
                   (assoc :images [{:url "https://loimaa.fi/img/existing.jpg"
                                    :alt-text {:fi "alt"}
                                    :copyright {:fi "© 2026 Loimaa CC BY 4.0"}}]))
          saved (core/upsert-sports-site!* (test-db) admin site)
          manager (tu/gen-city-manager-user city-code :db-component (test-db))
          token (jwt/create-token manager)
          ;; UI round-trips the full document incl. the unchanged :images
          updated (assoc saved
                         :event-date (str (java.time.Instant/now))
                         :name "Renamed by city-manager")
          resp (test-app (-> (mock/request :post "/api/sports-sites")
                             (mock/content-type "application/json")
                             (mock/body (->json updated))
                             (tu/token-header token)))]
      (is (= 201 (:status resp)))))

  (testing "incomplete or non-https image links are rejected"
    (let [admin (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc-in [:location :city :city-code] 430))
          saved (core/upsert-sports-site!* (test-db) admin site)
          token (jwt/create-token admin)
          save! (fn [image]
                  (-> (mock/request :post "/api/sports-sites")
                      (mock/content-type "application/json")
                      (mock/body (->json (assoc saved
                                                :event-date (str (java.time.Instant/now))
                                                :images [image])))
                      (tu/token-header token)
                      test-app
                      :status))]
      ;; URL, alt-text and copyright are a mandatory bound unit
      (is (= 400 (save! {:url "https://loimaa.fi/img/bare.jpg"})))
      (is (= 400 (save! {:url "https://loimaa.fi/img/a.jpg"
                         :alt-text {:fi "alt"}})))
      (is (= 400 (save! {:url "https://loimaa.fi/img/a.jpg"
                         :alt-text {:fi ""}
                         :copyright {:fi "© Loimaa"}})))
      ;; https only
      (is (= 400 (save! {:url "http://loimaa.fi/img/a.jpg"
                         :alt-text {:fi "alt"}
                         :copyright {:fi "© Loimaa"}}))))))

(deftest get-sports-sites-by-type-code-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        site (-> (tu/gen-sports-site-with-type 3110)
                 (assoc :status "active"))
        _ (core/upsert-sports-site!* (test-db) user site)
        resp (test-app (-> (mock/request :get "/api/sports-sites/type/3110")
                           (mock/content-type "application/json")))
        body (<-json (:body resp))]
    (is (= 200 (:status resp)))
    (is (every? #(m/validate sports-site-schema/sports-site %) body))))

(deftest get-sports-sites-by-type-code-localized-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        site (-> (tu/gen-sports-site-with-type 3110)
                 (assoc-in [:admin] "state")
                 (assoc :status "active"))
        _ (core/upsert-sports-site!* (test-db) user site)
        resp (test-app (-> (mock/request :get "/api/sports-sites/type/3110?lang=fi")
                           (mock/content-type "application/json")))
        body (<-json (:body resp))]
    (is (= 200 (:status resp)))
    ;; Note returned entities are not valid according to specs!
    (is (= "Valtio" (->> body
                         (filter #(= (:lipas-id site) (:lipas-id %)))
                         first
                         :admin)))))

(deftest get-sports-site-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        rev1 (-> (tu/gen-sports-site)
                 (assoc :status "active")
                 (assoc :renovations [{:year 2020
                                       :type "major-renovation"
                                       :description {:fi "Peruskorjaus"}}
                                      {:year 2023
                                       :type "other-maintenance"}]))
        _ (core/upsert-sports-site!* (test-db) user rev1)
        _ (core/index! (test-search) rev1 :sync)
        lipas-id (:lipas-id rev1)
        resp (test-app (-> (mock/request :get (str "/api/sports-sites/" lipas-id))
                           (mock/header "Accept" "application/transit+json")))
        body (<-transit (:body resp))]
    (is (= 200 (:status resp)))
    (is (m/validate sports-site-schema/sports-site body))
    (is (= [{:year 2020 :type "major-renovation" :description {:fi "Peruskorjaus"}}
            {:year 2023 :type "other-maintenance"}]
           (:renovations body)))

    (testing "renovation-years backwards compat: computed from major-renovation entries"
      (is (contains? (set (:renovation-years body)) 2020)
          "major-renovation year 2020 should be in computed renovation-years")
      (is (not (contains? (set (:renovation-years body)) 2023))
          "other-maintenance year 2023 should NOT be in renovation-years"))))

(deftest sports-site-feature-ids-test
  ;; Activity routes refer to the features they consist of by id (:fids).
  ;; The editor loads a site through GET /api/sports-sites/:lipas-id, saves
  ;; what it got and gives features without an id a new one. While that GET
  ;; dropped the ids (Nov 2025 - Nov 2026), every save broke the site's fids.
  (let [admin (tu/gen-admin-user :db-component (test-db))
        token (jwt/create-token admin)
        lipas-id 9980001
        fid "2b0e5f3c-6a51-4f0b-9d3e-0c3f6d1e7a10"
        site (-> (tu/make-route-site lipas-id :type-code 4405)
                 (assoc-in [:location :city :city-code] 91)
                 (assoc-in [:location :geometries :features 0 :id] fid)
                 (assoc :activities {:outdoor-recreation-routes
                                     {:routes [{:id "6f1c1c7e-3c1b-4c55-9a43-5d1f7b3e2c01"
                                                :fids [fid]}]}}))
        post! (fn [s]
                (test-app (-> (mock/request :post "/api/sports-sites")
                              (mock/content-type "application/json")
                              (mock/body (->json (assoc s :event-date (str (java.time.Instant/now)))))
                              (tu/token-header token))))
        get-transit (fn [path]
                      (let [resp (test-app (-> (mock/request :get path)
                                               (mock/header "Accept" "application/transit+json")))]
                        [(:status resp) (<-transit (:body resp))]))]
    ;; A revision from before migration uuid-feature-ids, with an old-style id
    (core/upsert-sports-site!* (test-db) admin
                               (-> site
                                   (assoc :event-date "2019-05-01T10:00:00.000Z")
                                   (assoc-in [:location :geometries :features 0 :id] "9980001-0")
                                   (assoc-in [:activities :outdoor-recreation-routes :routes 0 :fids] ["9980001-0"])))
    (core/upsert-sports-site!* (test-db) admin site)
    (core/index! (test-search) site :sync)

    (testing "the editor's GET returns the feature ids the route fids refer to"
      (let [[status body] (get-transit (str "/api/sports-sites/" lipas-id))]
        (is (= 200 status))
        (is (= [fid] (map :id (-> body :location :geometries :features))))
        (is (= [[fid]] (map :fids (-> body :activities :outdoor-recreation-routes :routes))))))

    (testing "history still serves revisions with ids from before the migration"
      (let [[status body] (get-transit (str "/api/sports-sites/history/" lipas-id))]
        (is (= 200 status))
        (is (= #{fid "9980001-0"}
               (set (for [rev body f (-> rev :location :geometries :features)] (:id f)))))))

    (testing "saves take UUID feature ids only"
      (is (= 201 (:status (post! site))))
      (is (= 400 (:status (post! (assoc-in site [:location :geometries :features 0 :id] "9980001-0")))))
      (is (= 400 (:status (post! (assoc-in site [:location :geometries :features 0 :id] "temp16"))))))))

(deftest renovation-years-backwards-compat-test
  (testing "renovation-years merges old values with major-renovation years"
    (let [user (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc :renovation-years [2010 2015])
                   (assoc :renovations [{:year 2020
                                         :type "major-renovation"
                                         :description {:fi "Peruskorjaus"}}
                                        {:year 2023
                                         :type "other-maintenance"}]))
          _ (core/upsert-sports-site!* (test-db) user site)
          _ (core/index! (test-search) site :sync)
          lipas-id (:lipas-id site)
          resp (test-app (-> (mock/request :get (str "/api/sports-sites/" lipas-id))
                             (mock/header "Accept" "application/transit+json")))
          body (<-transit (:body resp))]
      (is (= 200 (:status resp)))
      (is (= [2010 2015 2020] (:renovation-years body))
          "renovation-years should merge old [2010 2015] with major-renovation year 2020")))

  (testing "renovation-years computed when only renovations exist (no old renovation-years)"
    (let [user (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (dissoc :renovation-years)
                   (assoc :renovations [{:year 2018
                                         :type "major-renovation"}
                                        {:year 2022
                                         :type "major-renovation"}]))
          _ (core/upsert-sports-site!* (test-db) user site)
          _ (core/index! (test-search) site :sync)
          lipas-id (:lipas-id site)
          resp (test-app (-> (mock/request :get (str "/api/sports-sites/" lipas-id))
                             (mock/header "Accept" "application/transit+json")))
          body (<-transit (:body resp))]
      (is (= 200 (:status resp)))
      (is (= [2018 2022] (:renovation-years body))
          "renovation-years should be computed from major-renovation entries")))

  (testing "V1 API returns renovationYears with computed values"
    (let [user (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc :renovation-years [2010])
                   (assoc :renovations [{:year 2020
                                         :type "major-renovation"}]))
          _ (core/upsert-sports-site!* (test-db) user site)
          _ (core/index-legacy-sports-place! (test-search) site :sync)
          lipas-id (:lipas-id site)
          resp (test-app (-> (mock/request :get (str "/v1/sports-places/" lipas-id))
                             (mock/content-type "application/json")))
          body (<-json (:body resp))]
      (is (= 200 (:status resp)))
      (is (= [2010 2020] (:renovationYears body))
          "V1 API should return merged renovation years including major-renovation entries")))

  (testing "V2 API returns both renovation-years and renovations"
    (let [user (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc :renovation-years [2010])
                   (assoc :renovations [{:year 2020
                                         :type "major-renovation"
                                         :description {:fi "Peruskorjaus"}}]))
          _ (core/upsert-sports-site!* (test-db) user site)
          _ (core/index! (test-search) site :sync)
          lipas-id (:lipas-id site)
          resp (test-app (-> (mock/request :get (str "/v2/sports-sites/" lipas-id))
                             (mock/content-type "application/json")))
          body (<-json (:body resp))]
      (is (= 200 (:status resp)))
      (is (= [2010 2020] (:renovation-years body))
          "V2 API should return merged renovation-years")
      (is (= [{:year 2010 :type "major-renovation"}
              {:year 2020 :type "major-renovation" :description {:fi "Peruskorjaus"}}]
             (:renovations body))
          "V2 API should return renovations with the legacy 2010 year synthesized as a major-renovation entry"))))

(deftest renovations-materialized-from-legacy-renovation-years-test
  (testing "legacy site with only :renovation-years gets :renovations synthesized for the new UI"
    (let [user (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc :renovation-years [2010 2015])
                   (dissoc :renovations))
          _ (core/upsert-sports-site!* (test-db) user site)
          _ (core/index! (test-search) site :sync)
          lipas-id (:lipas-id site)
          resp (test-app (-> (mock/request :get (str "/api/sports-sites/" lipas-id))
                             (mock/header "Accept" "application/transit+json")))
          body (<-transit (:body resp))]
      (is (= 200 (:status resp)))
      (is (= [{:year 2010 :type "major-renovation"}
              {:year 2015 :type "major-renovation"}]
             (:renovations body))
          "synthesized major-renovation entries for each legacy year")))

  (testing "existing :renovations entry wins per year (any type)"
    (let [user (tu/gen-admin-user :db-component (test-db))
          site (-> (tu/gen-sports-site)
                   (assoc :status "active")
                   (assoc :renovation-years [2015 2020])
                   (assoc :renovations [{:year 2015 :type "other-maintenance"}]))
          _ (core/upsert-sports-site!* (test-db) user site)
          _ (core/index! (test-search) site :sync)
          lipas-id (:lipas-id site)
          resp (test-app (-> (mock/request :get (str "/api/sports-sites/" lipas-id))
                             (mock/header "Accept" "application/transit+json")))
          body (<-transit (:body resp))]
      (is (= 200 (:status resp)))
      (is (= [{:year 2015 :type "other-maintenance"}
              {:year 2020 :type "major-renovation"}]
             (:renovations body))
          "2015 keeps its other-maintenance type; 2020 synthesized as major-renovation"))))

(deftest get-non-existing-sports-site-test
  (let [lipas-id 9999999999
        resp (test-app (-> (mock/request :get (str "/api/sports-sites/" lipas-id))
                           (mock/content-type "application/json")))]
    (is (= 404 (:status resp)))))

(deftest get-sports-site-history-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        rev1 (-> (tu/gen-sports-site-with-type 3110)
                 (assoc :status "active"))
        rev2 (-> rev1
                 (assoc :event-date (mg/generate common-schema/iso8601-timestamp))
                 (assoc :name "Kissalan kuulahalli"))
        _ (core/upsert-sports-site!* (test-db) user rev1)
        _ (core/upsert-sports-site!* (test-db) user rev2)
        lipas-id (:lipas-id rev1)
        resp (test-app (-> (mock/request :get (str "/api/sports-sites/history/"
                                                   lipas-id))
                           (mock/content-type "application/json")))
        body (<-json (:body resp))]
    (is (= 200 (:status resp)))
    (is (sequential? body))
    (is (every? #(m/validate sports-site-schema/sports-site %) body))))

(deftest get-full-sports-site-history-unauthenticated-test
  (let [resp (test-app (-> (mock/request :get "/api/sports-sites/history/1/full")
                           (mock/content-type "application/json")))]
    (is (= 401 (:status resp)))))

(deftest get-full-sports-site-history-requires-privilege-test
  (let [regular-user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token regular-user)
        resp (test-app (-> (mock/request :get "/api/sports-sites/history/1/full")
                           (mock/content-type "application/json")
                           (tu/token-header token)))]
    (is (= 403 (:status resp)))))

(deftest get-full-sports-site-history-test
  (let [user (tu/gen-admin-user :db-component (test-db))
        rev1 (-> (tu/gen-sports-site-with-type 3110)
                 (assoc :status "active")
                 (assoc :event-date "2024-01-01T00:00:00.000Z"))
        rev2 (-> rev1
                 (assoc :event-date "2024-06-01T00:00:00.000Z")
                 (assoc :name "Kissalan kuulahalli"))
        draft (-> rev1
                  (assoc :event-date "2024-09-01T00:00:00.000Z"))
        _ (core/upsert-sports-site!* (test-db) user rev1)
        _ (core/upsert-sports-site!* (test-db) user rev2)
        _ (core/upsert-sports-site!* (test-db) user draft true)
        lipas-id (:lipas-id rev1)
        token (jwt/create-token user)

        full-resp (test-app (-> (mock/request :get (str "/api/sports-sites/history/"
                                                        lipas-id "/full"))
                                (mock/content-type "application/json")
                                (tu/token-header token)))
        full-body (<-json (:body full-resp))

        ;; The existing per-year endpoint stays untouched: same calendar
        ;; year, drafts excluded -> only the latest (rev2) shows.
        yearly-resp (test-app (-> (mock/request :get (str "/api/sports-sites/history/"
                                                          lipas-id))
                                  (mock/content-type "application/json")))
        yearly-body (<-json (:body yearly-resp))]

    (testing "full history includes every revision, including drafts"
      (is (= 200 (:status full-resp)))
      (is (sequential? full-body))
      (is (= 3 (count full-body)))
      (is (every? #(m/validate sports-site-schema/sports-site %) full-body))
      (is (= 1 (count (filter #(= "draft" (:doc-status %)) full-body))))
      (is (= 2 (count (filter #(= "published" (:doc-status %)) full-body)))))

    (testing "existing per-year endpoint is unaffected"
      (is (= 200 (:status yearly-resp)))
      (is (= 1 (count yearly-body)))
      (is (= "Kissalan kuulahalli" (:name (first yearly-body)))))))

(deftest search-test
  (let [site (tu/gen-sports-site)
        lipas-id (:lipas-id site)
        name (:name site)
        _ (core/index! (test-search) site :sync)
        resp (test-app (-> (mock/request :post "/api/actions/search")
                           (mock/content-type "application/json")
                           (mock/body (->json {:query
                                               {:bool
                                                {:must
                                                 [{:query_string
                                                   {:query name}}]}}}))))
        body (<-json (:body resp))
        sites (map :_source (-> body :hits :hits))]
    (is (= 200 (:status resp)))
    (is (some? (first (filter (comp #{lipas-id} :lipas-id) sites))))
    ;; Search response is an ES envelope, not a sports site.
    ;; (is (m/validate sports-site-schema/sports-site body))
    ))

(defn- report-request
  "Build a report request. content-type can be :json or :transit; :fmt is
  the report format (the endpoint defaults to xlsx)."
  [path query fields locale content-type & {:keys [fmt]}]
  (let [body (cond-> {:search-query query
                      :fields       fields
                      :locale       locale}
               fmt (assoc :format fmt))]
    (case content-type
      :json (-> (mock/request :post path)
                (mock/content-type "application/json")
                (mock/body (->json body)))
      :transit (-> (mock/request :post path)
                   (mock/content-type "application/transit+json")
                   (mock/body (->transit body))))))

(defn- read-report-lipas-ids
  "Parse Excel report body and return set of lipas-id values from first column."
  [body]
  (->> (excel/load-workbook body)
       (excel/select-sheet "lipas")
       (excel/select-columns {:A :lipas-id})
       rest ;; skip header row
       (map :lipas-id)
       (map long)
       set))

(deftest sports-sites-report-test
  (let [site (tu/gen-sports-site)
        _ (core/index! (test-search) site :sync)
        path "/api/actions/create-sports-sites-report"
        resp (test-app (report-request path
                                       {:query {:bool {:must [{:query_string {:query "*"}}]}}}
                                       ["lipas-id" "name" "location.city.city-code"]
                                       :fi :json))
        body (:body resp)
        wb (excel/load-workbook body)
        header-1 (excel/read-cell
                   (->> wb
                        (excel/select-sheet "lipas")
                        (excel/select-cell "A1")))]
    (is (= 200 (:status resp)))
    (is (= "Lipas-id" header-1))))

(deftest sports-sites-report-respects-filters-test
  (let [;; Create sites with distinct type-codes
        site-a1 (tu/make-point-site 100001 :type-code 1120 :name "Matching A1")
        site-a2 (tu/make-point-site 100002 :type-code 1120 :name "Matching A2")
        site-b  (tu/make-point-site 100003 :type-code 2510 :name "Non-matching B")
        _ (doseq [s [site-a1 site-a2 site-b]]
            (core/index! (test-search) s :sync))
        path "/api/actions/create-sports-sites-report"]

    (testing "type-code filter returns only matching sites"
      (let [resp (test-app
                   (report-request path
                                   {:query {:bool {:must   {:match_all {}}
                                                   :filter [{:terms {:type.type-code [1120]}}]}}}
                                   ["lipas-id" "name"]
                                   :fi :json))
            ids (read-report-lipas-ids (:body resp))]
        (is (= 200 (:status resp)))
        (is (contains? ids 100001))
        (is (contains? ids 100002))
        (is (not (contains? ids 100003)))))

    (testing "type-code filter via transit encoding"
      (let [resp (test-app
                   (report-request path
                                   {:query {:bool {:must   {:match_all {}}
                                                   :filter [{:terms {:type.type-code [1120]}}]}}}
                                   ["lipas-id" "name"]
                                   :fi :transit))
            ids (read-report-lipas-ids (:body resp))]
        (is (= 200 (:status resp)))
        (is (contains? ids 100001))
        (is (contains? ids 100002))
        (is (not (contains? ids 100003)))))

    (testing "status filter returns only matching sites"
      (let [site-active  (tu/make-point-site 100004 :type-code 1120 :status "active")
            site-planned (tu/make-point-site 100005 :type-code 1120 :status "planned")
            _ (doseq [s [site-active site-planned]]
                (core/index! (test-search) s :sync))
            resp (test-app
                   (report-request path
                                   {:query {:bool {:must   {:match_all {}}
                                                   :filter [{:terms {:status ["active"]}}]}}}
                                   ["lipas-id" "name"]
                                   :fi :json))
            ids (read-report-lipas-ids (:body resp))]
        (is (= 200 (:status resp)))
        (is (contains? ids 100004))
        (is (not (contains? ids 100005)))))

    (testing "function_score query with filters (matches frontend report flow)"
      (let [resp (test-app
                   (report-request path
                                   {:query {:function_score
                                            {:score_mode "max"
                                             :query {:bool {:must   [{:simple_query_string
                                                                      {:query "*"
                                                                       :default_operator "AND"}}]
                                                            :filter [{:terms {:type.type-code [2510]}}]}}
                                             :functions []}}
                                    :size 1000}
                                   ["lipas-id" "name"]
                                   :fi :transit))
            ids (read-report-lipas-ids (:body resp))]
        (is (= 200 (:status resp)))
        (is (contains? ids 100003) "Should include the type-2510 site")
        (is (not (contains? ids 100001)) "Should exclude type-1120 sites")))))

(deftest sports-sites-report-renovation-fields-test
  (testing "modern-shape site (renovations only) renders renovation-years column from major-renovation entries"
    (let [site (-> (tu/make-point-site 110001 :type-code 1120 :name "Modern site")
                   (assoc :renovations [{:year 2020 :type "major-renovation"}
                                        {:year 2023 :type "other-maintenance"}]))
          _ (core/index! (test-search) site :sync)
          path "/api/actions/create-sports-sites-report"
          resp (test-app (report-request path
                                         {:query {:bool {:must   {:match_all {}}
                                                         :filter [{:term {:lipas-id 110001}}]}}}
                                         ["lipas-id" "renovation-years"]
                                         :fi :json))
          wb (excel/load-workbook (:body resp))
          rows (->> wb
                    (excel/select-sheet "lipas")
                    (excel/select-columns {:A :lipas-id :B :renovation-years})
                    rest)
          row (first rows)]
      (is (= 200 (:status resp)))
      (is (= 110001 (long (:lipas-id row))))
      (is (= "2020" (:renovation-years row))
          "renovation-years column should be derived from major-renovation entries")))

  (testing "legacy-shape site (renovation-years only) renders renovation-years column"
    (let [site (-> (tu/make-point-site 110002 :type-code 1120 :name "Legacy site")
                   (assoc :renovation-years [2010 2015]))
          _ (core/index! (test-search) site :sync)
          path "/api/actions/create-sports-sites-report"
          resp (test-app (report-request path
                                         {:query {:bool {:must   {:match_all {}}
                                                         :filter [{:term {:lipas-id 110002}}]}}}
                                         ["lipas-id" "renovation-years"]
                                         :fi :json))
          wb (excel/load-workbook (:body resp))
          rows (->> wb
                    (excel/select-sheet "lipas")
                    (excel/select-columns {:A :lipas-id :B :renovation-years})
                    rest)
          row (first rows)]
      (is (= 200 (:status resp)))
      (is (= 110002 (long (:lipas-id row))))
      (is (= "2010,2015" (:renovation-years row))
          "legacy renovation-years column rendered as comma-separated list"))))

(deftest sports-sites-report-decommission-year-test
  (let [closed (-> (tu/make-point-site 110011 :type-code 1120 :status "out-of-service-permanently")
                   (assoc :decommission-year 2018))
        active (tu/make-point-site 110012 :type-code 1120 :status "active")
        _ (doseq [s [closed active]]
            (core/index! (test-search) s :sync))
        resp (test-app (report-request "/api/actions/create-sports-sites-report"
                                       {:query {:bool {:must   {:match_all {}}
                                                       :filter [{:terms {:lipas-id [110011 110012]}}]}}}
                                       ["lipas-id" "decommission-year"]
                                       :fi :json))
        rows (->> (excel/load-workbook (:body resp))
                  (excel/select-sheet "lipas")
                  (excel/select-columns {:A :lipas-id :B :decommission-year}))
        by-id (into {} (map (juxt (comp long :lipas-id) :decommission-year)) (rest rows))]
    (is (= 200 (:status resp)))
    (is (= "Poistettu käytöstä vuonna" (:decommission-year (first rows))))
    (is (= 2018 (some-> (by-id 110011) long)) "closed site carries its year")
    (is (contains? by-id 110012))
    (is (nil? (by-id 110012)) "the column stays empty for a site still in use")))

(deftest sports-sites-report-status-test
  (let [closed (-> (tu/make-point-site 110021 :type-code 1120 :status "out-of-service-permanently")
                   (assoc :decommission-year 2018))
        active (tu/make-point-site 110022 :type-code 1120 :status "active")
        _ (doseq [s [closed active]]
            (core/index! (test-search) s :sync))
        report (fn [locale fmt]
                 (test-app (report-request "/api/actions/create-sports-sites-report"
                                           ;; _source as the UI sends it
                                           {:query   {:bool {:must   {:match_all {}}
                                                             :filter [{:terms {:lipas-id [110021 110022]}}]}}
                                            :_source {:includes ["*"] :excludes ["location.geometries"]}}
                                           ["lipas-id" "status"]
                                           locale :json :fmt fmt)))
        xlsx-rows (fn [locale]
                    (let [rows (->> (excel/load-workbook (:body (report locale "xlsx")))
                                    (excel/select-sheet "lipas")
                                    (excel/select-columns {:A :lipas-id :B :status}))]
                      [(:status (first rows))
                       (into {} (map (juxt (comp long :lipas-id) :status)) (rest rows))]))]
    (testing "the status is shown by name in the report's language"
      (is (= ["Liikuntapaikan tila" {110021 "Poistettu käytöstä pysyvästi" 110022 "Toiminnassa"}]
             (xlsx-rows :fi)))
      (is (= ["Status" {110021 "Out of service" 110022 "Active"}]
             (xlsx-rows :en))))
    (testing "CSV and GeoJSON localize the same way"
      (is (str/includes? (slurp (:body (report :fi "csv"))) "Poistettu käytöstä pysyvästi"))
      (is (str/includes? (slurp (:body (report :fi "geojson"))) "Poistettu käytöstä pysyvästi")))
    (testing "the site API keeps returning the status code"
      (is (= "out-of-service-permanently"
             (:status (core/get-sports-site2 (test-search) 110021 :fi)))))))

(deftest finance-report-test
  (let [_ (seed/seed-city-data! (test-db) (test-search))
        path "/api/actions/create-finance-report"
        resp (test-app (-> (mock/request :post path)
                           (mock/content-type "application/json")
                           (mock/body (->json {:city-codes [275 972]}))))
        body (-> resp :body <-json)]
    (is (= 200 (:status resp)))
    (is (contains? body :country-averages))
    (is (= '(:275 :972) (-> body :data-points keys)))))

(deftest calculate-stats-test
  (let [_ (seed/seed-city-data! (test-db) (test-search))
        user (tu/gen-admin-user :db-component (test-db))
        site (-> (tu/gen-sports-site)
                 (assoc :status "active")
                 (assoc-in [:location :city :city-code] 275)
                 (assoc-in [:properties :area-m2] 100))
        _ (core/upsert-sports-site!* (test-db) user site)
        _ (core/index! (test-search) site :sync)
        path "/api/actions/calculate-stats"
        resp (test-app (-> (mock/request :post path)
                           (mock/content-type "application/transit+json")
                           (mock/header "Accept" "application/transit+json")
                           (mock/body (->transit {:city-codes [275 972] :year 2019}))))
        body (-> resp :body <-transit)]
    (is (= 200 (:status resp)))
    (is (number? (get-in body [275 :area-m2-pc])))))

(deftest calculate-stats-by-region-test
  ;; Seeded cities: 275 Konnevesi (province 13, AVI 4, pop 3000 in 2019)
  ;; and 972 Yli-Ii (province 17, AVI 5). Only 275 gets a site.
  (let [_ (seed/seed-city-data! (test-db) (test-search))
        user (tu/gen-admin-user :db-component (test-db))
        site (-> (tu/gen-sports-site)
                 (dissoc :images)
                 (assoc :status "active")
                 (assoc-in [:location :city :city-code] 275)
                 (assoc-in [:properties :area-m2] 100))
        _ (core/upsert-sports-site!* (test-db) user site)
        _ (core/index! (test-search) site :sync)
        calc (fn [grouping]
               (-> (test-app (-> (mock/request :post "/api/actions/calculate-stats")
                                 (mock/content-type "application/transit+json")
                                 (mock/header "Accept" "application/transit+json")
                                 (mock/body (->transit {:city-codes [275 972]
                                                        :year 2019
                                                        :grouping grouping}))))
                   (update :body <-transit)))]
    (doseq [[grouping region-id] [["search-meta.location.province.id" 13]
                                  ["search-meta.location.avi-area.id" 4]]]
      (testing grouping
        (let [{:keys [status body]} (calc grouping)]
          (is (= 200 status))
          (is (= #{region-id} (set (keys body))))
          (is (= 3000 (get-in body [region-id :population])))
          (is (= 1 (get-in body [region-id :sites-count])))
          (is (== 100 (get-in body [region-id :area-m2-sum])))
          (is (== (/ 100 3000) (get-in body [region-id :area-m2-pc]))))))))

(deftest create-energy-report-test
  (let [resp (test-app (-> (mock/request :post "/api/actions/create-energy-report")
                           (mock/content-type "application/json")
                           (mock/body (->json {:type-code 3110 :year 2017}))))]
    (is (= 200 (:status resp)))))

(deftest add-reminder-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user :terse? true)
        reminder (mg/generate reminders-schema/new-reminder)
        resp (test-app (-> (mock/request :post "/api/actions/add-reminder")
                           (mock/content-type "application/json")
                           (mock/body (->json reminder))
                           (tu/token-header token)))
        body (-> resp :body <-json)]
    (is (= 200 (:status resp)))
    (is (= "pending" (:status body)))))

(deftest update-reminder-status-test
  (let [user (tu/gen-regular-user :db-component (test-db))
        token (jwt/create-token user :terse? true)
        reminder (mg/generate reminders-schema/new-reminder)
        resp1 (test-app (-> (mock/request :post "/api/actions/add-reminder")
                            (mock/content-type "application/json")
                            (mock/body (->json reminder))
                            (tu/token-header token)))
        id (-> resp1 :body <-json :id)
        resp2 (test-app (-> (mock/request :post "/api/actions/update-reminder-status")
                            (mock/content-type "application/json")
                            (mock/body (->json {:id id :status "canceled"}))
                            (tu/token-header token)))]
    (is (= 200 (:status resp1)))
    (is (= 200 (:status resp2)))))

(comment
  (not (= '("!antis" "bantis beachvolleykentt? (1)" "\"Bantis\" beachvolleykentt? 2")
          ["!antis" "Antis" "bantis beachvolleykentt? (1)" "\"Bantis\" beachvolleykentt? 2"])))

(deftest search-order-test
  (doseq [[idx site-name] (map vector (range)
                               ["\"Bantis\" beachvolleykenttä 2"
                                "Antis"
                                "bantis beachvolleykenttä (1)"
                                "!antis"])]
    (core/index! (test-search) (doto
                                 (-> (tu/gen-sports-site)
                                     (assoc :lipas-id (inc idx))
                                     (assoc :name site-name))
                                 prn)
                 :sync))
  (let [response (-> (mock/request :post "/api/actions/search")
                     (mock/content-type "application/json")
                     (mock/body (->json {:query
                                         {:bool
                                          {:must
                                           [{:query_string
                                             {:query "*"}}]}}
                                         :sort
                                         [{:search-meta.name.keyword
                                           {:order :asc}}]}))
                     test-app)
        actual-sites (-> response
                         (:body)
                         (<-json)
                         (as-> body (map :_source (-> body :hits :hits)))
                         (as-> site (map :name site)))
        expected-site-names ["!antis"
                             "Antis"
                             "bantis beachvolleykenttä (1)"
                             "\"Bantis\" beachvolleykenttä 2"]]
    (is (= actual-sites expected-site-names))))

(comment
  (t/run-tests *ns*)
  (t/run-test search-order-test)
  (t/run-test search-loi-by-status)
  (t/run-test calculate-stats-test)
  (t/run-test get-loi-by-id)
  (t/run-test get-sports-site-test)
  (t/run-test get-non-existing-sports-site-test)
  (t/run-test upsert-sports-site-draft-test)
  (t/run-test upsert-sports-site-no-permissions-test))
