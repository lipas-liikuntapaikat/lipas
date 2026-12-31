(ns lipas.backend.stale-save-test
  "A save tells which version of the site it was made from (:based-on), and
  is refused when the site has a newer one: it would put back everything
  someone else has changed since. Without :based-on a save works as it did
  before the check, for those who call the API themselves."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [lipas.backend.core :as core]
            [lipas.backend.jwt :as jwt]
            [lipas.backend.ptv.core :as ptv-core]
            [lipas.test-utils :as tu]
            [ring.mock.request :as mock])
  (:import [java.time Instant]))

(defonce test-system (atom nil))

(let [{:keys [once each]} (tu/full-system-fixture test-system)]
  (use-fixtures :once once)
  (use-fixtures :each each))

(defn- test-db [] (:lipas/db @test-system))
(defn- test-search [] (:lipas/search @test-system))

(def ^:private lipas-id 9960001)
(def ^:private closed "out-of-service-permanently")

(defn- post! [user site]
  (let [resp ((:lipas/app @test-system)
              (-> (mock/request :post "/api/sports-sites")
                  (mock/content-type "application/json")
                  (mock/body (tu/->json site))
                  (tu/token-header (jwt/create-token user))))]
    (assoc resp :parsed (try (tu/<-json (:body resp)) (catch Exception _ nil)))))

(defn- current [] (core/get-sports-site (test-db) lipas-id))
(defn- shown "As the interface loads it." [] (core/get-sports-site2 (test-search) lipas-id))
(defn- revisions [] (count (core/get-full-sports-site-history (test-db) lipas-id)))
(defn- now [] (str (Instant/now)))
(defn- ago [seconds] (str (.minusSeconds (Instant/now) seconds)))

(defn- seed!
  "The site as saved a while ago, stored and indexed."
  [user & kvs]
  (let [site (-> (tu/make-point-site lipas-id :name "Kenttä")
                 (assoc-in [:location :city :city-code] 91)
                 (assoc :event-date (ago 3600))
                 (merge (apply hash-map kvs)))]
    (core/index! (test-search) (core/upsert-sports-site!* (test-db) user site) :sync)
    (current)))

(defn- edit
  "What the interface sends when `site`, as loaded, is edited with `kvs`."
  [site & kvs]
  (merge site
         {:event-date (now) :based-on (select-keys site [:event-date :status])}
         (apply hash-map kvs)))

(defn- admin [] (tu/gen-admin-user :db-component (test-db)))

(defn- refused? [resp]
  (= [409 "sports-site-changed"] [(:status resp) (get-in resp [:parsed :type])]))

(deftest save-from-an-older-version-is-refused-test
  (let [user (admin)
        loaded (seed! user)]
    (is (= 201 (:status (post! (admin) (edit loaded :www "https://first.example.invalid")))))
    (is (refused? (post! user (edit loaded :comment "Toinen"))))
    (testing "and changes nothing"
      (is (= 2 (revisions)))
      (doseq [site [(current) (shown)]]
        (is (= "https://first.example.invalid" (:www site)))
        (is (nil? (:comment site)))))
    (testing "the same edit on the newest version is saved"
      (is (= 201 (:status (post! user (edit (shown) :comment "Toinen")))))
      (is (= ["https://first.example.invalid" "Toinen"] ((juxt :www :comment) (current)))))))

(deftest save-without-based-on-works-as-before-test
  (let [user (admin)
        loaded (seed! user)]
    (is (= 201 (:status (post! user (edit loaded :comment "Ensimmäinen")))))
    (is (= 201 (:status (post! user (dissoc (edit loaded :comment "Toinen") :based-on)))))
    (is (= "Toinen" (:comment (current))))))

(deftest based-on-is-not-stored-test
  (let [user (admin)
        resp (post! user (edit (seed! user)))]
    (is (= 201 (:status resp)))
    (doseq [site [(:parsed resp) (current) (shown)]]
      (is (= "Kenttä" (:name site)))
      (is (not (contains? site :based-on))))))

(deftest own-saves-in-a-row-test
  (let [user (admin)
        loaded (seed! user)
        first-save (post! user (edit loaded :comment "1"))
        second-save (post! user (edit (:parsed first-save) :comment "2"))]
    (is (= [201 201] (map :status [first-save second-save])))
    (is (= "2" (:comment (current))))))

(deftest own-saves-in-a-row-of-a-ptv-site-test
  ;; Without texts the site can't be synced. The save then writes a second
  ;; version with the error, as a successful sync does with its result, and
  ;; PTV isn't called.
  (let [user (admin)
        loaded (seed! user :owner "city" :ptv {:org-id "3d1759a2-e47a-4947-9a31-cab1c1e2512b"
                                               :sync-enabled true
                                               :service-channel-ids ["ch-1"]
                                               :publishing-status "Published"})
        first-save (post! user (edit loaded :comment "1"))]
    (is (= 201 (:status first-save)))
    (is (= 3 (revisions)) "the save and the sync's own version")
    (let [second-save (post! user (edit (:parsed first-save) :comment "2"))]
      (is (= 201 (:status second-save)))
      (is (= "2" (:comment (current)))))
    (is (refused? (post! user (edit (:parsed first-save) :comment "3")))
        "the sync's version is replaced by now")))

(deftest own-saves-in-a-row-of-a-site-synced-to-ptv-test
  ;; A sync stores its own version, dated with what it sent. PTV itself is
  ;; replaced here.
  (with-redefs [ptv-core/upsert-ptv-service-location!*
                (fn [_ {:keys [ptv]}] [{} (assoc ptv :last-sync (now)) nil])]
    (let [user (admin)
          loaded (seed! user :owner "city"
                        :ptv {:org-id "3d1759a2-e47a-4947-9a31-cab1c1e2512b"
                              :sync-enabled true
                              :summary {:fi "Lyhyt kuvaus"}
                              :description {:fi "Pidempi kuvaus"}
                              :service-ids ["svc-a"]
                              :service-channel-ids ["ch-1"]
                              :publishing-status "Published"})
          first-save (post! user (edit loaded :comment "1"))
          synced (:parsed first-save)]
      (is (= 201 (:status first-save)))
      (is (= 3 (revisions)))
      (is (= (:event-date synced) (get-in synced [:ptv :last-sync]) (:event-date (current))))
      (is (= 201 (:status (post! user (edit synced :comment "2")))))
      (is (= "2" (:comment (current)))))))

(deftest elevation-job-is-not-someone-elses-change-test
  (let [user (admin)
        loaded (seed! user)]
    ;; as lipas.jobs.dispatcher writes it: the same date, a newer row
    (core/upsert-sports-site!*
      (test-db) (admin)
      (assoc-in loaded [:location :geometries :features 0 :geometry :coordinates] [25.0 60.0 12.5]))
    (is (= 2 (revisions)))
    (is (= 201 (:status (post! user (edit loaded :comment "1")))))))

(deftest someone-elses-backdated-closure-is-a-change-test
  ;; It becomes the current version at the date of the one it closes.
  (let [user (admin)
        loaded (seed! user)]
    (is (= 201 (:status (post! (admin) (edit loaded :status closed :decommission-year 2018
                                             :event-date "2018-12-31T23:59:59.999Z")))))
    (is (= [closed (:event-date loaded)] ((juxt :status :event-date) (current))))
    (is (refused? (post! user (edit loaded :comment "1"))))
    (testing "opening the closed site again isn't refused"
      (is (= 201 (:status (post! user (edit (current) :status "active")))))
      (is (= "active" (:status (current)))))))

(deftest only-one-of-simultaneous-saves-passes-test
  (let [user (admin)
        loaded (seed! user)
        go (promise)
        saves (mapv (fn [n] (future @go (post! user (edit loaded :comment (str n))))) (range 8))]
    (deliver go true)
    (let [resps (mapv deref saves)]
      (is (= {201 1 409 7} (frequencies (map :status resps))))
      (is (= 2 (revisions)))
      (is (= (some #(when (= 201 (:status %)) (get-in % [:parsed :comment])) resps)
             (:comment (current))
             (:comment (shown)))))))

(deftest clock-behind-test
  (let [user (admin)
        loaded (seed! user)
        saved (:parsed (post! user (edit loaded :comment "1")))]
    (testing "a save on the newest version becomes the current one"
      (is (= 201 (:status (post! user (edit saved :comment "2" :event-date (ago 600))))))
      (is (= ["2" "2"] (map :comment [(current) (shown)]))))
    (testing "also right after a version dated ahead"
      (let [ahead (str (.plusSeconds (Instant/now) 600))]
        (core/upsert-sports-site!* (test-db) user (assoc (current) :event-date ahead))
        (is (= 201 (:status (post! user (edit (current) :comment "3")))))
        (is (= "3" (:comment (current))))))
    (testing "without :based-on the date is taken as given"
      (is (= 201 (:status (post! user (dissoc (edit saved :comment "4" :event-date (ago 600))
                                              :based-on)))))
      (is (= "3" (:comment (current)))))))

(deftest refusal-brings-the-search-index-up-to-date-test
  ;; The interface loads sites from the index. If that lags behind, loading
  ;; the site again would give the old version, and every save be refused.
  (let [user (admin)
        loaded (seed! user)]
    (core/upsert-sports-site!* (test-db) (admin)
                               (assoc loaded :event-date (now) :www "https://first.example.invalid"))
    (is (= (:event-date loaded) (:event-date (shown))))
    (is (refused? (post! user (edit (shown) :comment "1"))))
    (is (= 201 (:status (post! user (edit (shown) :comment "1")))))
    (is (= ["https://first.example.invalid" "1"] ((juxt :www :comment) (current))))))

(deftest invalid-based-on-test
  (let [user (admin)
        loaded (seed! user)]
    (doseq [based-on ["2026" {} {:event-date (:event-date loaded)} {:event-date 5 :status "active"} nil]]
      (is (= 400 (:status (post! user (assoc (edit loaded) :based-on based-on)))) (pr-str based-on)))
    (is (= 1 (revisions)))))
