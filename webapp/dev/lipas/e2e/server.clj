(ns lipas.e2e.server
  "The whole app on made-up data, for the browser tests in test/browser.

    clojure -M:dev -m lipas.e2e.server [port] [public-dir]

  Serves the release build of the interface (resources/public) and the real
  backend from one port, on the backend tests' own database and search
  indices (lipas.test-utils/config: every name ends in _test). It empties
  both at start.

  Extra endpoints, for a known starting point and for seeing what is really
  stored, which the API doesn't show as is:
    POST /e2e/reset            removes all sites and makes these again
    GET  /e2e/sites            names -> lipas-ids of the made-up sites
    GET  /e2e/document/<id>    {:revisions n :document {...}}, the latest"
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [integrant.core :as ig]
            [lipas.backend.config :as config]
            [lipas.backend.core :as core]
            [lipas.test-utils :as tu]
            [next.jdbc :as jdbc]
            [ring.adapter.jetty :as jetty]
            [ring.middleware.content-type :as content-type]
            [ring.util.response :as response])
  (:refer-clojure :exclude [reset!]))

(def credentials
  "Made up, and valid only in the emptied test database."
  {:username "browser-test" :password "browser-test-password"})

(def fid "2b0e5f3c-6a51-4f0b-9d3e-0c3f6d1e7a10")

(defn- draft-activity []
  {:status "draft"
   :routes [{:id "6f1c1c7e-3c1b-4c55-9a43-5d1f7b3e2c01"
             :fids [fid]
             :route-name {:fi "Reitti"}}]})

(def undeclared
  "A property none of the types below declares, but others do, so the search
  index knows it."
  :height-m)

(def sites
  "One site per geometry type and special case. Each has properties of
  several kinds that its type declares, and one (`undeclared`) that
  it doesn't."
  (let [site (fn [f id nm opts & kvs]
               (-> (apply f id (mapcat identity (assoc opts :name nm)))
                   (assoc-in [:location :city :city-code] 425)
                   (assoc-in [:properties undeclared] 7)
                   (assoc :comment "Lisätieto" :www "https://example.invalid"
                          :construction-year 1999
                          :name-localized {:se (str nm " se") :en (str nm " en")})
                   (merge (apply hash-map kvs))))]
    [(site tu/make-point-site 900001 "Selaintesti kenttä"
           {:type-code 1340 :properties {:area-m2 700 :ligthing? false :school-use? true
                                         :surface-material ["sand" "gravel"]
                                         :surface-material-info "Hiekkaa"}})
     (site tu/make-point-site 900002 "Selaintesti uimahalli"
           {:type-code 3110 :properties {:pool-water-area-m2 250 :school-use? true
                                         :swimming-pool-count 2 :toilet? false}}
           :pools (mapv #(hash-map :type "main-pool" :length-m (+ 10 %)) (range 3))
           :renovation-years [2001 2015])
     (site tu/make-hiking-route-site 900003 "Selaintesti reitti" {}
           :activities {:outdoor-recreation-routes (draft-activity)})
     (site tu/make-area-site 900004 "Selaintesti alue"
           {:type-code 103 :properties {:area-km2 1.5}})
     (site tu/make-point-site 900005 "Selaintesti tyypinvaihto"
           {:type-code 3110 :properties {:area-m2 400 :pool-water-area-m2 250 :school-use? true}})
     (site tu/make-point-site 900006 "Selaintesti pikamuokkaus"
           {:type-code 1340 :properties {:area-m2 700 :ligthing? false}}
           :renovation-years [2001 2015])
     (site tu/make-point-site 900007 "Selaintesti monta allasta"
           {:type-code 3110 :properties {:area-m2 400}}
           :pools (mapv #(hash-map :type "main-pool" :length-m (+ 10 %)) (range 20)))
     (site tu/make-route-site 900008 "Selaintesti pyöräily"
           {:type-code 4412 :properties {:route-length-km 12.5 :toilet? true}}
           :activities {:cycling (draft-activity)})
     (site tu/make-route-site 900009 "Selaintesti melontareitti"
           {:type-code 4451 :properties {:route-length-km 5 :free-use? true}}
           :activities {:paddling (draft-activity)})
     (site tu/make-point-site 900010 "Selaintesti melontakeskus"
           {:type-code 5150 :properties {:pier? true}}
           :activities {:paddling {:status "draft"
                                   :equipment-rental? true
                                   :canoeing-club? false
                                   :rapid-canoeing-centre? true
                                   :activity-service-company? true}})
     (site tu/make-point-site 900012 "Selaintesti pikatyyppi"
           {:type-code 3110 :properties {:area-m2 400 :pool-water-area-m2 250 :school-use? true}})
     ;; Without texts a sync fails before anything is sent to PTV. Its
     ;; failure is stored as a second version, as a sync's result is.
     (site tu/make-point-site 900013 "Selaintesti PTV"
           {:type-code 1340 :properties {:area-m2 700}}
           :ptv {:org-id "00000000-0000-4000-8000-000000000000" :sync-enabled true})
     (site tu/make-point-site 900011 "Selaintesti vuodet"
           {:type-code 1340 :properties {:area-m2 700}}
           :renovations [{:year 2001 :type "major-renovation"}
                         {:year 2001 :type "other-maintenance"}
                         {:year 2015 :type "major-renovation"}])]))

(defn add-user! [db]
  (core/add-user! db (merge credentials
                            {:email "browser-test@example.invalid"
                             :status "active"
                             :permissions {:roles [{:role :admin}]}
                             :user-data {:firstname "Browser" :lastname "Test"}})))

(defn reset!
  "Makes the sites again. The user stays, so tests needn't log in again."
  [db search]
  (jdbc/execute! db ["truncate sports_site cascade"])
  (tu/prune-es! search)
  (let [user (core/get-user db "browser-test@example.invalid")]
    (doseq [s sites
            :let [s (cond-> s
                      (:routes (first (vals (:activities s))))
                      (assoc-in [:location :geometries :features 0 :id] fid))]]
      (core/upsert-sports-site!* db user s)
      (core/index! search s :sync))))

(defn- json-response [x]
  (-> (response/response (json/generate-string x))
      (response/content-type "application/json; charset=utf-8")))

(defn document [db lipas-id]
  (let [rows (jdbc/execute! db ["select document from sports_site where lipas_id = ?
                                 order by event_date desc, created_at desc" lipas-id])]
    {:revisions (count rows)
     :document (:sports_site/document (first rows))}))

(defn handler
  "`app` (the backend) plus the interface's files, as nginx serves them:
  unknown paths get index.html, for the interface's own routes."
  [app db search public-dir]
  (let [file (fn [uri] (let [f (io/file public-dir (str/replace uri #"^/+" ""))]
                         (when (and (.isFile f) (not (str/includes? uri "..")))
                           (response/file-response (.getPath f)))))
        static (content-type/wrap-content-type
                 (fn [{:keys [uri]}] (file uri)))]
    (fn [{:keys [uri request-method] :as req}]
      (cond
        (= [:post "/e2e/reset"] [request-method uri]) (do (reset! db search) (json-response {}))
        (= "/e2e/sites" uri) (json-response (into {} (map (juxt :name :lipas-id)) sites))
        (str/starts-with? uri "/e2e/document/")
        (json-response (document db (parse-long (subs uri (count "/e2e/document/")))))
        (str/starts-with? uri "/api") (app req)
        ;; tiles and other services the tests do without
        (re-find #"^/(mapproxy|geoserver|digitransit|tilastokeskus|vaylavirasto|matomo)/" uri)
        (response/not-found "")
        :else (or (static req)
                  (when-not (re-find #"\.[a-z0-9]+$" uri)
                    (-> (file "index.html") (response/content-type "text/html; charset=utf-8")))
                  (response/not-found ""))))))

(defn -main [& [port public-dir]]
  (tu/ensure-test-database!)
  (let [{:lipas/keys [db search app]} (ig/init (config/->system-config tu/config))]
    ;; the indices may be from before a change to the mappings
    (tu/hard-prune-es! search)
    (tu/prune-db! db)
    (add-user! db)
    (reset! db search)
    (jetty/run-jetty (handler app db search (or public-dir "resources/public"))
                     {:port (or (some-> port parse-long) 3450) :host "127.0.0.1" :join? false})
    (println "Browser test server ready")))
