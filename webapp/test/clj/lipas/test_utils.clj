(ns lipas.test-utils
  (:require
    [buddy.hashers :as hashers]
    [cheshire.core :as j]
    [clojure.java.io :as io]
    [clojure.java.jdbc :as jdbc]
    [clojure.string :as str]
    [clojure.test :as t]
    [clojure.walk]
    [cognitect.transit :as transit]
    [integrant.core :as ig]
    [lipas.backend.analysis.diversity :as diversity]
    [lipas.backend.config :as config]
    [lipas.backend.core :as core]
    [lipas.backend.email :as email]
    [lipas.backend.org :as backend-org]
    [lipas.backend.search :as search]
            ;; Required for side effects: registers the ig/init-key and
            ;; ig/halt-key! defmethods (:lipas/db, :lipas/search, :lipas/app,
            ;; :lipas/server, etc.) that ig/init needs when tests build the
            ;; system. No other required namespace in this file loads it.
    #_{:clj-kondo/ignore [:unused-namespace]}
    [lipas.backend.system :as sy]
    [lipas.schema.lois :as loi-schema]
    [lipas.schema.sports-sites :as sports-site-schema]
    [lipas.schema.users :as users-schema]
    [malli.core :as m]
    [malli.generator :as mg]
    [migratus.core :as migratus]
    [next.jdbc :as next-jdbc]
    [qbits.spandex :as es]
    [ring.mock.request :as mock])
  (:import [java.io ByteArrayOutputStream]
           java.util.Base64))

(declare gen-user prune-es! current-timestamp)

(defonce ^:private gen-lipas-id-seq
  ;; Base high enough that generator-assigned ids never meet ids tests assign
  ;; explicitly (create-test-sites! uses 1..n) or ids the DB sequence hands
  ;; out to sites created through the API.
  (atom 1000000))

(defn fix-generated-site [site]
  ;; Strip renovation fields by default. Malli generates :renovation-years
  ;; and :renovations independently, with no mutual consistency. The
  ;; renovation enrichment shims (compute-renovations,
  ;; compute-renovation-years) then merge them in surprising ways for
  ;; tests that don't care. Tests that DO care should assoc explicit
  ;; values.
  ;; Likewise strip the org-ownership fields: the schema marks them optional,
  ;; so mg/generate randomly assigns ownership/grants, making ownership
  ;; assertions flaky by seed. A generated site is un-owned by default; tests
  ;; that care assoc explicit :owner-org-id / :edit-grants.
  ;; Replace :lipas-id and :event-date, which the generator fills with
  ;; schema-valid but logically broken values. mg/generate favors small ints,
  ;; so two independently generated sites collide on :lipas-id (~7.5% per 5
  ;; sites, measured) — and in the append-only model the second upsert then
  ;; silently becomes a revision OF THE FIRST site. Random generated
  ;; event-dates (1970..2035) then decide which document sports_site_current
  ;; calls latest, so any code reading the "current" revision gets a coin-flip
  ;; of the two (flaked upsert-sports-site-images-manager-test in CI with a
  ;; 403). A sequence id and a real timestamp make generated sites actually
  ;; independent; tests that care assoc explicit values.
  ;; :decommission-year is generated independently of :status too, but a save
  ;; requires it exactly on a permanent closure (core/check-decommission-year):
  ;; keep the two consistent.
  (cond-> (-> site
              (dissoc :renovation-years :renovations :owner-org-id :edit-grants
                      :decommission-year)
              (assoc :lipas-id (swap! gen-lipas-id-seq inc))
              (assoc :event-date (current-timestamp)))
    (= "out-of-service-permanently" (:status site)) (assoc :decommission-year 2020)
    (:reservations-link site) (update :reservations-link #(subs % 0 (min (count %) 200)))
    (:www site) (update :www #(subs % 0 (min (count %) 200)))
    (get-in site [:location :postal-office]) (update-in [:location :postal-office] #(subs % 0 (min (count %) 50)))))

(defn gen-sports-site
  []
  (fix-generated-site (mg/generate sports-site-schema/sports-site)))

(defn gen-sports-site-with-type
  [type-code]
  (let [child-schemas (m/children sports-site-schema/sports-site)
        entry (first (filter #(= (first %) type-code) child-schemas))
        schema (last entry)]
    (fix-generated-site (mg/generate schema))))

(defn create-test-sites!
  "Creates test sports sites with optional customizations.

   Options:
   - :count       - Number of sites to create (default: 3)
   - :city-codes  - Vector of city codes to assign
   - :type-codes  - Vector of type codes to assign
   - :save?       - Save to database (default: true)
   - :index?      - Index to Elasticsearch (default: true)
   - :customize-fn - Function to customize each site

   Returns vector of created sites.

   Example:
   (create-test-sites! db search
                       :count 5
                       :city-codes [91 49]
                       :customize-fn #(assoc % :name \"Test Site\"))"
  [db search & {:keys [count city-codes type-codes save? index? customize-fn]
                :or {count 3 save? true index? true}}]
  (let [admin (gen-user {:db? true :admin? true})
        sites (for [i (range count)]
                (let [base-site (if (and type-codes (seq type-codes))
                                  (gen-sports-site-with-type (nth type-codes (mod i (clojure.core/count type-codes))))
                                  (gen-sports-site))
                      site (-> base-site
                               (assoc :lipas-id (inc i))
                               (cond->
                                 city-codes
                                 (assoc-in [:location :city :city-code]
                                           (nth city-codes (mod i (clojure.core/count city-codes))))

                                 customize-fn
                                 customize-fn))]
                  site))]
    (when save?
      (doseq [site sites]
        (core/upsert-sports-site!* db admin site)))
    (when index?
      (doseq [site sites]
        (core/index! search site :sync)))
    sites))

;; ========================================
;; Sports Site Factories
;; ========================================
;;
;; These factories create valid sports sites for testing.
;; All generated sites conform to the malli sports-site schema.
;;
;; Naming convention:
;; - make-*-site: Creates a sports site with specific geometry type
;; - Type codes determine which geometry type is valid
;;
;; Geometry types by type code:
;; - Point: Most indoor facilities and fields (1120, 2510, 3110, etc.)
;; - LineString: Routes (4401-4452 - hiking, skiing, cycling routes)
;; - Polygon: Areas (101, 103, 1110, 1650 - parks, recreation areas, golf)

(defn- current-timestamp []
  (str (java.time.Instant/now)))

(defn make-point-site
  "Creates a valid Point geometry sports site.

   Example type codes: 1120 (sports field), 2510 (ice stadium),
   3110 (swimming pool), 1530 (rink), 4810 (shooting range)

   Options:
   - :type-code        - Type code (default: 1120)
   - :city-code        - City code as string or int (default: \"91\" Helsinki)
   - :name             - Site name (default: \"Test Sports Place\")
   - :status           - Site status (default: \"active\")
   - :admin            - Admin entity (default: \"city-technical-services\")
   - :owner            - Owner entity (default: \"city\")
   - :event-date       - Event date (default: current timestamp)
   - :construction-year - Construction year (optional)
   - :properties       - Type-specific properties map (optional)
   - :coordinates      - [lon lat] coordinates (default: [25.0 60.2])"
  [lipas-id & {:keys [type-code city-code name status admin owner
                      event-date construction-year properties coordinates]
               :or {type-code 1120
                    city-code "91"
                    name "Test Sports Place"
                    status "active"
                    admin "city-technical-services"
                    owner "city"
                    coordinates [25.0 60.2]}}]
  (cond-> {:lipas-id lipas-id
           :name name
           :status status
           :admin admin
           :owner owner
           :event-date (or event-date (current-timestamp))
           :type {:type-code type-code}
           :location {:city {:city-code (str city-code)}
                      :address "Testikatu 1"
                      :postal-code "00100"
                      :postal-office "Helsinki"
                      :geometries {:type "FeatureCollection"
                                   :features [{:type "Feature"
                                               :geometry {:type "Point"
                                                          :coordinates coordinates}}]}}}
    construction-year (assoc :construction-year construction-year)
    properties (assoc :properties properties)))

(defn make-route-site
  "Creates a valid LineString geometry sports site (route).

   Example type codes: 4401 (jogging track), 4402 (ski track),
   4405 (hiking route), 4411 (MTB route), 4451 (canoe route)

   Options:
   - :type-code        - Type code (default: 4401 jogging track)
   - :city-code        - City code as string or int (default: \"91\" Helsinki)
   - :name             - Site name (default: \"Test Route\")
   - :status           - Site status (default: \"active\")
   - :admin            - Admin entity (default: \"city-technical-services\")
   - :owner            - Owner entity (default: \"city\")
   - :event-date       - Event date (default: current timestamp)
   - :construction-year - Construction year (optional)
   - :properties       - Type-specific properties map (optional)
   - :segments         - Vector of coordinate vectors for multi-segment routes
                         Each segment is [[lon lat] [lon lat] ...]
                         (default: single segment route)"
  [lipas-id & {:keys [type-code city-code name status admin owner
                      event-date construction-year properties segments]
               :or {type-code 4401
                    city-code "91"
                    name "Test Route"
                    status "active"
                    admin "city-technical-services"
                    owner "city"}}]
  (let [default-segment [[25.0 60.2] [25.01 60.21] [25.02 60.22] [25.03 60.23]]
        route-segments (or segments [default-segment])
        features (mapv (fn [coords]
                         {:type "Feature"
                          :geometry {:type "LineString"
                                     :coordinates coords}
                          :properties {}})
                       route-segments)]
    (cond-> {:lipas-id lipas-id
             :name name
             :status status
             :admin admin
             :owner owner
             :event-date (or event-date (current-timestamp))
             :type {:type-code type-code}
             :location {:city {:city-code (str city-code)}
                        :address "Reittikatu 1"
                        :postal-code "00100"
                        :postal-office "Helsinki"
                        :geometries {:type "FeatureCollection"
                                     :features features}}}
      construction-year (assoc :construction-year construction-year)
      properties (assoc :properties properties))))

(defn make-area-site
  "Creates a valid Polygon geometry sports site (area).

   Example type codes: 101 (neighbourhood park), 103 (outdoor area),
   1110 (sports park), 1650 (golf course), 4510 (orienteering area)

   Options:
   - :type-code        - Type code (default: 103 outdoor area)
   - :city-code        - City code as string or int (default: \"91\" Helsinki)
   - :name             - Site name (default: \"Test Area\")
   - :status           - Site status (default: \"active\")
   - :admin            - Admin entity (default: \"city-technical-services\")
   - :owner            - Owner entity (default: \"city\")
   - :event-date       - Event date (default: current timestamp)
   - :construction-year - Construction year (optional)
   - :properties       - Type-specific properties map (optional)
   - :polygons         - Vector of polygon ring vectors for multi-polygon areas
                         Each polygon is [[[lon lat] [lon lat] ... [first point]]]
                         (default: single polygon area)"
  [lipas-id & {:keys [type-code city-code name status admin owner
                      event-date construction-year properties polygons]
               :or {type-code 103
                    city-code "91"
                    name "Test Area"
                    status "active"
                    admin "city-technical-services"
                    owner "city"}}]
  (let [;; Default polygon - a simple rectangle (must close: first = last)
        default-polygon [[[25.0 60.2]
                          [25.01 60.2]
                          [25.01 60.21]
                          [25.0 60.21]
                          [25.0 60.2]]]
        area-polygons (or polygons [default-polygon])
        features (mapv (fn [rings]
                         {:type "Feature"
                          :geometry {:type "Polygon"
                                     :coordinates rings}})
                       area-polygons)]
    (cond-> {:lipas-id lipas-id
             :name name
             :status status
             :admin admin
             :owner owner
             :event-date (or event-date (current-timestamp))
             :type {:type-code type-code}
             :location {:city {:city-code (str city-code)}
                        :address "Puistotie 1"
                        :postal-code "00100"
                        :postal-office "Helsinki"
                        :geometries {:type "FeatureCollection"
                                     :features features}}}
      construction-year (assoc :construction-year construction-year)
      properties (assoc :properties properties))))

;; ========================================
;; Type-Specific Site Factories
;; ========================================

(defn make-swimming-pool-site
  "Creates a swimming pool site (type 3110) with pool-specific properties."
  [lipas-id & {:keys [city-code name pool-length-m pool-tracks-count
                      pool-width-m pool-min-depth-m pool-max-depth-m]
               :or {city-code "91"
                    name "Test Swimming Pool"
                    pool-length-m 25
                    pool-tracks-count 6}}]
  (make-point-site lipas-id
                   :type-code 3110
                   :city-code city-code
                   :name name
                   :properties (cond-> {:pool-length-m pool-length-m
                                        :pool-tracks-count pool-tracks-count}
                                 pool-width-m (assoc :pool-width-m pool-width-m)
                                 pool-min-depth-m (assoc :pool-min-depth-m pool-min-depth-m)
                                 pool-max-depth-m (assoc :pool-max-depth-m pool-max-depth-m))))

(defn make-ice-stadium-site
  "Creates an ice stadium site (type 2510) with ice-specific properties."
  [lipas-id & {:keys [city-code name ice-rinks-count field-length-m field-width-m]
               :or {city-code "91"
                    name "Test Ice Stadium"
                    ice-rinks-count 1
                    field-length-m 60
                    field-width-m 30}}]
  (make-point-site lipas-id
                   :type-code 2510
                   :city-code city-code
                   :name name
                   :properties {:ice-rinks-count ice-rinks-count
                                :field-length-m field-length-m
                                :field-width-m field-width-m}))

(defn make-ski-track-site
  "Creates a ski track site (type 4402) with route-specific properties."
  [lipas-id & {:keys [city-code name route-length-km lit-route-length-km
                      surface-material skiing-technique segments]
               :or {city-code "91"
                    name "Test Ski Track"
                    route-length-km 5.0
                    lit-route-length-km 3.0
                    surface-material ["natural-surface"]
                    skiing-technique "classic-and-free-style"}}]
  (make-route-site lipas-id
                   :type-code 4402
                   :city-code city-code
                   :name name
                   :segments segments
                   :properties {:route-length-km route-length-km
                                :lit-route-length-km lit-route-length-km
                                :surface-material surface-material
                                :skiing-technique skiing-technique}))

(defn make-hiking-route-site
  "Creates a hiking route site (type 4405) with route-specific properties."
  [lipas-id & {:keys [city-code name route-length-km surface-material segments]
               :or {city-code "91"
                    name "Test Hiking Route"
                    route-length-km 8.5
                    surface-material ["natural-surface"]}}]
  (make-route-site lipas-id
                   :type-code 4405
                   :city-code city-code
                   :name name
                   :segments segments
                   :properties {:route-length-km route-length-km
                                :surface-material surface-material}))

(defn make-golf-course-site
  "Creates a golf course site (type 1650) with golf-specific properties."
  [lipas-id & {:keys [city-code name holes-count range? polygons]
               :or {city-code "91"
                    name "Test Golf Course"
                    holes-count 18
                    range? true}}]
  (make-area-site lipas-id
                  :type-code 1650
                  :city-code city-code
                  :name name
                  :polygons polygons
                  :properties {:holes-count holes-count
                               :range? range?}))

(defn make-sports-park-site
  "Creates a sports park site (type 1110) with area-specific properties."
  [lipas-id & {:keys [city-code name area-km2 playground? ligthing? polygons]
               :or {city-code "91"
                    name "Test Sports Park"
                    playground? true
                    ligthing? true}}]
  (make-area-site lipas-id
                  :type-code 1110
                  :city-code city-code
                  :name name
                  :polygons polygons
                  :properties (cond-> {:playground? playground?
                                       :ligthing? ligthing?}
                                area-km2 (assoc :area-km2 area-km2))))

(defn make-outdoor-recreation-area-site
  "Creates an outdoor/recreation area site (type 103) with area properties."
  [lipas-id & {:keys [city-code name area-km2 free-use? polygons]
               :or {city-code "91"
                    name "Test Recreation Area"
                    free-use? true}}]
  (make-area-site lipas-id
                  :type-code 103
                  :city-code city-code
                  :name name
                  :polygons polygons
                  :properties (cond-> {:free-use? free-use?}
                                area-km2 (assoc :area-km2 area-km2))))

;; ========================================
;; Multi-Segment Geometry Helpers
;; ========================================

(defn make-multi-segment-route
  "Creates a route with multiple distinct segments.
   Useful for testing routes that span multiple trail sections."
  [lipas-id segment-count & {:keys [type-code city-code name properties]
                             :or {type-code 4405
                                  city-code "91"
                                  name "Multi-Segment Route"}}]
  (let [segments (for [i (range segment-count)]
                   (let [base-lon (+ 25.0 (* i 0.05))
                         base-lat (+ 60.2 (* i 0.02))]
                     [[base-lon base-lat]
                      [(+ base-lon 0.01) (+ base-lat 0.01)]
                      [(+ base-lon 0.02) (+ base-lat 0.015)]
                      [(+ base-lon 0.03) (+ base-lat 0.02)]]))]
    (make-route-site lipas-id
                     :type-code type-code
                     :city-code city-code
                     :name name
                     :segments (vec segments)
                     :properties properties)))

(defn make-multi-polygon-area
  "Creates an area with multiple distinct polygon features.
   Useful for testing areas that span multiple separate regions."
  [lipas-id polygon-count & {:keys [type-code city-code name properties]
                             :or {type-code 103
                                  city-code "91"
                                  name "Multi-Polygon Area"}}]
  (let [polygons (for [i (range polygon-count)]
                   (let [base-lon (+ 25.0 (* i 0.1))
                         base-lat (+ 60.2 (* i 0.05))]
                     ;; Each polygon is a closed ring
                     [[[base-lon base-lat]
                       [(+ base-lon 0.02) base-lat]
                       [(+ base-lon 0.02) (+ base-lat 0.02)]
                       [base-lon (+ base-lat 0.02)]
                       [base-lon base-lat]]]))]
    (make-area-site lipas-id
                    :type-code type-code
                    :city-code city-code
                    :name name
                    :polygons (vec polygons)
                    :properties properties)))

(def <-json
  (fn [response-body]
    (cond
      (string? response-body)
      (if (empty? response-body)
        nil
        (j/parse-string response-body true))

      (instance? java.io.InputStream response-body)
      (j/parse-string (slurp response-body) true)

      :else
      (j/parse-string (slurp response-body) true))))

(def ->json j/generate-string)

(defn ->transit [x]
  (let [out (ByteArrayOutputStream. 4096)
        writer (transit/writer out :json)]
    (transit/write writer x)
    (.toString out)))

(defn <-transit [in]
  (let [reader (transit/reader in :json)]
    (transit/read reader)))

(defn ->base64
  "Encodes a string as base64."
  [s]
  (.encodeToString (Base64/getEncoder) (.getBytes s)))

(defn auth-header
  "Adds Authorization header to the request
  with base64 encoded \"Basic user:pass\" value."
  [req user passwd]
  (mock/header req "Authorization" (str "Basic " (->base64 (str user ":" passwd)))))

(defn token-header
  [req token]
  (mock/header req "Authorization" (str "Token " token)))

(defn- test-suffix [s] (str s "_test"))

(defn- test-suffixed?
  "True if `nm` carries the test marker added by test-suffix. Used to guard
   destructive ops (drop-db!, reset-test-infra!) so they can only ever touch
   test resources, never the real dev/prod database or indices."
  [nm]
  (str/ends-with? (str nm) (test-suffix "")))

(def config (-> config/default-config
                (select-keys [:db :app :search :mailchimp :ptv])
                (assoc-in [:app :emailer] (email/->TestEmailer))
                ;; prune-es! creates the indices (with test-friendly settings,
                ;; see test-index-settings) - don't create them at system boot.
                (assoc-in [:search :create-indices] false)
                (update-in [:db :dbname] test-suffix)
                (assoc-in [:db :dev] true) ;; No connection pool
                ;; Suffix EVERY configured index, whatever gets added later.
                ;; prune-es! empties all indices in the test system's config
                ;; between tests — an unsuffixed entry here means tests wipe
                ;; the real dev index (this happened with lipas_kb_v1).
                (update-in [:search :indices]
                           (fn [indices]
                             (into {}
                                   (map (fn [[group m]]
                                          [group (into {}
                                                       (map (fn [[k v]] [k (test-suffix v)]))
                                                       m)]))
                                   indices)))))

;; Enhanced database initialization with migration status checking
(defn init-db!
  "Initialize test database with all extensions and current migrations.
   Optionally accepts a custom db config."
  ([]
   (init-db! (:db config)))
  ([db-config]
   (let [migratus-opts {:store :database
                        :migration-dir "migrations"
                        :db db-config}]
     ;; Create database if it doesn't exist
     (try
       (jdbc/db-do-commands (-> db-config (assoc :dbname ""))
                            false
                            [(str "CREATE DATABASE " (:dbname db-config))])
       (catch Exception e
         (when-not (str/includes? (-> e .getCause .getMessage str/lower-case)
                                  "already exists")
           (throw e))))

     ;; Install extensions
     (jdbc/db-do-commands db-config
                          false
                          [(str "CREATE EXTENSION IF NOT EXISTS postgis")
                           (str "CREATE EXTENSION IF NOT EXISTS postgis_topology")
                           (str "CREATE EXTENSION IF NOT EXISTS citext")
                           (str "CREATE EXTENSION IF NOT EXISTS \"uuid-ossp\"")])

     ;; Install PostGIS legacy function shims (st_force_2d -> st_force2d, etc.)
     ;; PostGIS 3.x renamed these functions without underscores
     (jdbc/db-do-commands db-config
                          false
                          ["CREATE OR REPLACE FUNCTION public.st_force_2d(geom public.geometry)
                            RETURNS public.geometry AS $$
                            BEGIN
                              RETURN public.st_force2d(geom);
                            END;
                            $$ LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE
                            SET search_path = public"
                           "CREATE OR REPLACE FUNCTION public.st_force_3d(geom public.geometry)
                            RETURNS public.geometry AS $$
                            BEGIN
                              RETURN public.st_force3d(geom);
                            END;
                            $$ LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE
                            SET search_path = public"])

     ;; Initialize and run migrations
     (try
       (migratus/init migratus-opts)
       (let [pending (migratus/pending-list migratus-opts)]
         (when (seq pending)
           (println "Running migrations:" (map :id pending)))
         (migratus/migrate migratus-opts)
         {:status :migrated :pending-count (count pending)})
       (catch Exception e
         (println "Migration failed:" (.getMessage e))
         (throw e))))))

(defn drop-db!
  "Drop the whole test database so the next init-db! rebuilds it from
   scratch with the current branch's migrations.

   Unlike prune-db! (which only TRUNCATEs data), this destroys the schema
   itself. The test DB is persistent and migrations are forward-only:
   init-db! creates it once and only ever applies *pending* migrations,
   never rolling anything back. So the schema is the high-water mark of
   every migration ever applied to it, on any branch.

   That bites when you switch branches. A feature branch's migrations
   (e.g. one that does ALTER TABLE org RENAME TO org_legacy + CREATE TABLE
   org with a new shape) get applied and recorded while you're on that
   branch. Switching back to master can't undo them - master's migration
   set is now a strict subset of what's applied, so migratus reports
   'up to date' and runs nothing, leaving the DB structurally incompatible
   with master's code. Tests then fail locally with schema errors even
   though CI (which always starts from an empty DB) is green.

   Call this when you see schema-shaped test failures after hopping
   between branches with diverging migrations. WITH (FORCE) terminates any
   leftover connections (requires PostgreSQL 13+).

   Destroys all data - test DB only. Optionally accepts a custom db config.
   Refuses to run unless the target dbname carries the test-suffix (so a
   misconfigured config can never drop the real dev/prod database)."
  ([]
   (drop-db! (:db config)))
  ([db-config]
   (let [dbname (:dbname db-config)]
     ;; Hard guard: only ever drop a database whose name was produced by
     ;; test-suffix. Dropping the real dev/prod DB would force the developer
     ;; to rebuild whatever state they had there.
     (when-not (test-suffixed? dbname)
       (throw (ex-info (str "Refusing to drop '" dbname "': not a test database "
                            "(name must end with '" (test-suffix "") "'). "
                            "drop-db! only operates on the test database.")
                       {:dbname dbname})))
     (jdbc/db-do-commands (assoc db-config :dbname "")
                          false
                          [(str "DROP DATABASE IF EXISTS " dbname
                                " WITH (FORCE)")]))))

(def tables
  ["account"
   "city"
   "jobs"
   "org"
   "dead_letter_jobs"
   "versioned_data"
   "reminder"
   "sports_site"
   "subsidy"
   "loi"
   "ptv_service"
   "ptv_site_audit"
   "ptv_service_audit"
   "site_note"
   "site_note_status"])

;; For all other tests except the legacy WFS compatibility layer
;; Enhanced database utilities that accept db parameter
(defn prune-db!
  "Truncate all tables. Optionally accepts a custom db connection."
  ([]
   (prune-db! (:db config)))
  ([db-connection]
   (jdbc/execute! db-connection [(str "TRUNCATE "
                                      (str/join "," tables)
                                      " RESTART IDENTITY CASCADE")])))

(defn check-migration-status
  "Check if migrations are up to date by attempting migration (idempotent)."
  ([]
   (check-migration-status (:db config)))
  ([db-config]
   (let [migratus-opts {:store :database
                        :migration-dir "migrations"
                        :db db-config}]
     (try
       ;; This is idempotent - won't re-run completed migrations
       (migratus/migrate migratus-opts)
       {:up-to-date? true :status :checked}
       (catch Exception ex
         {:up-to-date? false :error (str ex)})))))

(defn ensure-test-database!
  "Comprehensive test database setup: create, migrate, and verify.
   Returns database connection details."
  ([]
   (ensure-test-database! (:db config)))
  ([db-config]
   (println "Setting up test database...")
   (let [init-result (init-db! db-config)
         migration-status (check-migration-status db-config)]
     (when-not (:up-to-date? migration-status)
       (throw (ex-info "Database migrations not up to date after init!"
                       migration-status)))

     ;; Verify that required tables actually exist
     (try
       ;; First check if we can connect to the database
       (jdbc/query db-config ["SELECT 1"])
       (println "✓ Database connection successful")

       ;; Then check for the account table specifically
       (let [table-check (jdbc/query db-config
                                     ["SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'account'"])]
         (if (empty? table-check)
           (throw (ex-info "Account table not found in information_schema" {:db-config (dissoc db-config :password)}))
           (println "✓ Account table exists in schema")))

       ;; Finally, try to query the account table
       (jdbc/query db-config ["SELECT 1 FROM account LIMIT 1"])
       (println "✓ Database setup successful - account table verified")
       (catch Exception e
         (println "✗ Database verification failed:" (.getMessage e))
         (println "Database config (without password):" (dissoc db-config :password))
         (println "Init result:" init-result)
         (println "Migration status:" migration-status)
         ;; Additional debugging - list all tables
         (try
           (let [all-tables (jdbc/query db-config
                                        ["SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name"])]
             (println "Available tables:" (mapv :table_name all-tables)))
           (catch Exception debug-e
             (println "Could not list tables:" (.getMessage debug-e))))
         (throw (ex-info "Required tables not found after migration - database setup incomplete!"
                         {:error (.getMessage e)
                          :init-result init-result
                          :migration-status migration-status
                          :db-config (dissoc db-config :password)}))))

     {:db-config db-config
      :migrations-applied (:status init-result)
      :status :ready})))

(def wfs-up-ddl
  (slurp (io/resource "migrations/20250209182407-legacy-wfs.up.sql")))

;; For the legacy WFS compatibility layer tests
(defn prune-wfs-schema! []
  (jdbc/execute! (:db config) [(str "DROP SCHEMA IF EXISTS wfs CASCADE;"
                                    wfs-up-ddl)]))

;; ==========================================================================
;; DEPRECATED: Global vars removed - use full-system-fixture pattern instead
;; ==========================================================================
;;
;; The global db/app/search vars have been removed because:
;; 1. They caused StackOverflow on REPL reload (malli schema #'var references become stale)
;; 2. They created implicit shared state between tests
;; 3. They required @deref ceremony at every call site
;;
;; Instead, use the full-system-fixture pattern:
;;
;;   (defonce test-system (atom nil))
;;   (let [{:keys [once each]} (test-utils/full-system-fixture test-system)]
;;     (use-fixtures :once once)
;;     (use-fixtures :each each))
;;
;;   (defn test-db [] (:lipas/db @test-system))
;;   (defn test-app [] (:lipas/app @test-system))
;;   (defn test-search [] (:lipas/search @test-system))
;;
;; See lipas.backend.org-test for a complete example.

(def test-index-settings
  "Test indices refresh every 25ms (default 1s) so that index! with
   refresh=wait_for returns quickly instead of waiting for the next
   1s refresh cycle. Test-only setting."
  {:refresh_interval "25ms"})

(defn- index-not-found? [ex]
  (= "index_not_found_exception"
     (-> ex ex-data :body :error :root_cause first :type)))

(defn- delete-all-docs!
  "Deletes all documents from an index, returning true if the index
   exists, false if it doesn't."
  [client idx-name]
  (try
    (es/request client {:method :post
                        :url (str idx-name "/_delete_by_query")
                        :query-string {:refresh "true" :conflicts "proceed"}
                        :body {:query {:match_all {}}}})
    true
    (catch Exception ex
      (if (index-not-found? ex)
        false
        (throw ex)))))

(defn prune-es!
  "Prune all Elasticsearch test indices. Indices with known mappings are
   created on first use and emptied with delete-by-query between tests
   (~20ms) instead of being dropped and recreated (~500ms). Unmapped
   indices are emptied if they exist."
  [search]
  (let [client (:client search)
        mappings {(-> search :indices :sports-site :search) (:sports-site search/mappings)
                  (-> search :indices :legacy-sports-site :search) (:legacy-sports-site search/mappings)
                  (-> search :indices :analysis :diversity) diversity/mappings
                  (-> search :indices :lois :search) (:lois search/mappings)}]

    (doseq [idx-name (-> search :indices vals (->> (mapcat vals)))]
      (let [exists? (delete-all-docs! client idx-name)]
        (when-let [mapping (and (not exists?) (mappings idx-name))]
          (search/create-index! client idx-name
                                (update mapping :settings
                                        update :index merge test-index-settings)))))))

(defn hard-prune-es!
  "Drop and recreate all Elasticsearch test indices with fresh mappings.
   Slower than prune-es! - use when a test pollutes index mappings
   (e.g. via dynamic mapping) rather than just documents."
  [search]
  (let [client (:client search)]
    (doseq [idx-name (-> search :indices vals (->> (mapcat vals)))]
      (try
        (search/delete-index! client idx-name)
        (catch Exception ex
          (when-not (index-not-found? ex)
            (throw ex)))))
    (prune-es! search)))

(defn reset-test-infra!
  "Nuclear reset of local test infrastructure: drop the test database AND
   drop+recreate all Elasticsearch test indices, so the next test run rebuilds
   both from the current branch's migrations and mappings.

   Use after branch-hopping when you hit schema- or mapping-shaped failures
   locally while CI (which always starts fresh) is green. The two kinds of
   sticky local state this clears:

   - Postgres: the test DB is persistent and migratus is forward-only, so the
     schema is the high-water mark of every migration ever applied (see
     drop-db!).
   - Elasticsearch: prune-es! only empties documents and never re-maps an
     existing index, so a stale dynamic mapping (e.g. location.geometries
     auto-detected from a long route) sticks across runs (see hard-prune-es!).

   Both halves are guarded by the test-suffix - the DB name (via drop-db!) and
   every ES index name - so a misconfigured config can never destroy the real
   dev/prod database or indices.

   Call it with no args for the standalone case - it builds its own ephemeral
   Elasticsearch client from the test config, resets both subsystems, and
   closes the client. This is the recommended way to run it from the REPL when
   no test system is up:

     (lipas.test-utils/reset-test-infra!)

   Or pass an existing live search component (with a :client and suffixed
   :indices). From with-test-system! that means dereffing the system atom -
   (:lipas/search @system) - since the fixture hands your fn the atom, not the
   system map.

   Optionally accepts a custom db config (defaults to the test config)."
  ([]
   ;; Standalone: spin up just an ES client (cheap - es/client is lazy and
   ;; doesn't need ES reachable to construct), reset, then close it. No full
   ;; system, no DB recreation, no system-atom deref footgun.
   (let [search (ig/init-key :lipas/search (:search config))]
     (try
       (reset-test-infra! search)
       (finally
         (some-> search :client search/close-cli)))))
  ([search]
   (reset-test-infra! search (:db config)))
  ([search db-config]
   ;; Fail fast on a missing/empty search component - otherwise the nil flows
   ;; into prune-es!'s mappings literal and surfaces as a baffling
   ;; "Duplicate key: null" (four index-name keys all collapse to nil).
   (when-not (:client search)
     (throw (ex-info (str "reset-test-infra! needs a live search component "
                          "(got " (pr-str search) "). If it came from "
                          "with-test-system!, deref the system atom: "
                          "(:lipas/search @system).")
                     {:search search})))
   ;; Guard every ES index name up front, before dropping anything. drop-db!
   ;; applies the matching guard to the database name itself.
   (doseq [idx-name (-> search :indices vals (->> (mapcat vals)))]
     (when-not (test-suffixed? idx-name)
       (throw (ex-info (str "Refusing to drop ES index '" idx-name "': not a "
                            "test index (name must end with '" (test-suffix "")
                            "'). reset-test-infra! only operates on test indices.")
                       {:index idx-name}))))
   (hard-prune-es! search)
   (drop-db! db-config)))

(comment
  (init-db!)
  ;; prune-es! now requires search component: (prune-es! search)
  ;; prune-db! can still be called without args if using test config
  (prune-db!)
  ;; Nuke the test DB after switching branches with diverging migrations,
  ;; then init-db! rebuilds it fresh from the current branch's migrations.
  (drop-db!)
  (init-db!)
  ;; Or reset both DB and ES test indices in one shot. Standalone (recommended):
  ;; builds its own ephemeral ES client, resets, closes it.
  (reset-test-infra!)
  ;; If you already have a running system, pass its search component. Note
  ;; with-test-system! hands `f` the system ATOM, so deref it:
  (with-test-system!
    (fn [system]
      (reset-test-infra! (:lipas/search @system))))
  (ex-data *e))

(def test-user-password
  "All generated test users share this password so its bcrypt hash can be
   computed once per JVM (hashing costs ~250ms per call). Tests that log
   in with the generated user's :password are unaffected."
  "lipas-test-password-1!")

(def ^:private cached-encrypt
  "bcrypt is intentionally slow. Test users don't need unique hashes,
   so cache by plaintext."
  (memoize hashers/encrypt))

(defn gen-user
  "Generate a test user with optional persistence to database.

   Options:
   - :db?          - If true, save user to database (requires :db-component)
   - :admin?       - If true, add admin role
   - :status       - User status (default: \"active\")
   - :permissions  - Custom permissions map to merge
   - :db-component - Required when db? is true. The database component to use."
  ([]
   (gen-user {:db? false :admin? false :status "active"}))
  ([{:keys [db? admin? status permissions db-component]
     :or {admin? false status "active"}}]
   (let [user (-> (mg/generate users-schema/user-schema)
                  (assoc :password test-user-password :status status)
                  ;; The generator favors short strings, so two users of a
                  ;; test may get the same one: "Username is already in use!"
                  (update :username #(str (subs % 0 (min (count %) 90)) "-" (random-uuid)))
                  ;; Ensure :permissions is a map always, generate doesn't always add the key because it is optional in
                  ;; the user schema but required e.g. update-user-permissions endpoint.
                  (update :permissions (fn [generated-permissions]
                                         (cond-> (or generated-permissions {})
                                           ;; If custom permissions provided, use them instead of generated ones
                                           permissions (merge permissions)
                                           ;; generated result might include admin role, remove if the flag is false
                                           (not admin?) (update :roles (fn [roles]
                                                                         (into [] (remove (fn [x] (= :admin (:role x))) roles))))
                                           admin? (update :roles (fnil conj []) {:role :admin})))))]
     (if db?
       (do
         (when-not db-component
           (throw (ex-info "gen-user with db? true requires :db-component option. Use (gen-user {:db? true :db-component (test-db)})"
                           {:opts {:db? db? :admin? admin?}})))
         (with-redefs [hashers/encrypt cached-encrypt]
           (core/add-user! db-component user))
         (assoc user :id (:id (core/get-user db-component (:email user)))))
       user))))

(defn backdate-user-created-at!
  "Set account.created_at for a user. gen-user always stamps rows with now;
  GDPR retention tests need accounts that look years old."
  [db user-id inst]
  (next-jdbc/execute! db ["UPDATE account SET created_at = ? WHERE id = ?::uuid"
                          (java.sql.Timestamp/from inst) (str user-id)]))

(defn gen-loi! []
  (-> (mg/generate loi-schema/loi)
      (assoc :status "active")
      ;; generated independently of :status; an active LOI has no closure year
      (dissoc :decommission-year)
      (assoc :id (str (java.util.UUID/randomUUID)))
      (assoc :geometries {:type "FeatureCollection"
                          :features [{:type "Feature"
                                      :geometry {:type "Point"
                                                 :coordinates [25.0 65.0]}}]})))

(comment
  (every? #(m/validate sports-site-schema/sports-site %) (repeatedly 100 gen-sports-site)))

;; ========================================
;; User Generators
;; ========================================

(defn gen-admin-user
  "Generate a user with admin permissions, optionally saved to DB.
   When db? is true (default), requires :db-component option."
  [& {:keys [db? db-component] :or {db? true} :as opts}]
  (gen-user (merge opts {:db? db? :admin? true :db-component db-component})))

(defn gen-regular-user
  "Generate a regular user with default permissions.
   When db? is true (default), requires :db-component option."
  [& {:keys [db? db-component] :or {db? true} :as opts}]
  (gen-user (merge opts {:db? db? :admin? false :db-component db-component})))

(defn gen-city-manager-user
  "Generate a city manager user for specific city.
   When db? is true (default), requires :db-component option."
  [city-code & {:keys [db? db-component] :or {db? true} :as opts}]
  (gen-user (merge opts {:db? db?
                         :db-component db-component
                         :permissions {:roles [{:role "city-manager"
                                                :city-code [city-code]}]}})))

(defn gen-site-manager-user
  "Generate a site manager user for specific sports site.
   When db? is true (default), requires :db-component option."
  [lipas-id & {:keys [db? db-component] :or {db? true} :as opts}]
  (gen-user (merge opts {:db? db?
                         :db-component db-component
                         :permissions {:roles [{:role "site-manager"
                                                :lipas-id [lipas-id]}]}})))

(defn- gen-org-member-user
  "Generate a user, add them to the org document with the given org-role
  (\"org-admin\" | \"org-user\"), and bake their org-derived roles into the
  token permissions — exactly as login does. Membership lives in the org
  document; the token carries the projected roles. Requires a persisted org.
  `opts` is a map ({:db? :db-component})."
  [org-id org-role opts]
  (let [{:keys [db? db-component] :or {db? true}} opts
        user (gen-user (merge opts {:db? db? :db-component db-component :admin? false}))]
    (if (and db? db-component)
      (do
        ;; the real membership path: "org-admin" is the reserved "admin" role,
        ;; "org-user" a plain member (empty role list)
        (backend-org/add-member! db-component org-id (:id user)
                                 {:roles (if (= org-role "org-admin") ["admin"] [])}
                                 nil)
        (assoc-in user [:permissions :roles]
                  (backend-org/derive-user-org-roles db-component (:id user))))
      ;; no DB: fall back to an explicit role so authz still works off the token
      (assoc-in user [:permissions :roles]
                [{:role (if (= org-role "org-admin") "org-admin" "org-user")
                  :org-id [(str org-id)]}]))))

(defn gen-org-admin-user
  "Generate an organization admin for specific org (member with :admin org-role).
   When db? is true (default), requires :db-component option."
  [org-id & {:as opts}]
  (gen-org-member-user org-id "org-admin" opts))

(defn gen-org-user
  "Generate a regular organization member for specific org (:member org-role).
   When db? is true (default), requires :db-component option."
  [org-id & {:as opts}]
  (gen-org-member-user org-id "org-user" opts))

(defn gen-ptv-auditor
  "Generate a PTV auditor user.
   When db? is true (default), requires :db-component option."
  [& {:keys [db? db-component] :or {db? true} :as opts}]
  (gen-user (merge opts {:db? db?
                         :db-component db-component
                         :permissions {:roles [{:role :ptv-auditor}]}})))

;; ========================================
;; Response Helpers
;; ========================================

(defn safe-parse-json
  "Safely parse JSON response body, returning nil on error"
  [resp]
  (try
    (<-json (:body resp))
    (catch Exception _ nil)))

(defn assert-response
  "Assert response status and optionally validate body"
  [resp expected-status & {:keys [message validator]}]
  (t/is (= expected-status (:status resp)) (or message (str "Response status should be " expected-status)))
  (when validator
    (t/is (validator (safe-parse-json resp)))))

;; ========================================
;; System Setup
;; ========================================

(defn with-test-system!
  "Setup and teardown full Integrant test system.
   Calls f with the system atom as argument.

   Usage:
   (with-test-system!
     (fn [system]
       (let [db (:lipas/db @system)]
         ;; ... tests ...
         )))"
  [f]
  (let [test-system (atom nil)]
    (try
      (ensure-test-database!)
      (reset! test-system
              (ig/init (config/->system-config config)))
      (f test-system)
      (finally
        (when @test-system
          (ig/halt! @test-system))))))

;; ========================================
;; Standard Fixture Patterns
;; ========================================

(defn db-fixture
  "Initializes test database once, prunes between tests.

   For tests that only need database access.

   Usage:
   (let [{:keys [once each]} (test-utils/db-fixture)]
     (use-fixtures :once once)
     (use-fixtures :each each))"
  []
  {:once (fn [f] (init-db!) (f))
   :each (fn [f] (prune-db!) (f))})

(defn db-and-search-fixture
  "Initializes DB and Elasticsearch, prunes both between tests.

   For tests that need both database and search.

   Usage:
   (let [{:keys [once each]} (test-utils/db-and-search-fixture)]
     (use-fixtures :once once)
     (use-fixtures :each each))"
  [search]
  {:once (fn [f] (init-db!) (f))
   :each (fn [f] (prune-db!) (prune-es! search) (f))})

(defn full-system-fixture
  "Starts complete Integrant system, prunes between tests.

   For integration tests that need full system components.
   Returns a map with :system atom and :once/:each fixtures.

   Usage:
   (def test-system (atom nil))
   (let [{:keys [once each]} (test-utils/full-system-fixture test-system)]
     (use-fixtures :once once)
     (use-fixtures :each each))

   ;; Access components:
   (def db (:lipas/db @test-system))

   If the namespace needs a fixture of its own, pass BOTH to the same call:

     (use-fixtures :each each (fn [f] (reset-something!) (f)))

   NOT as a second `use-fixtures :each`. `clojure.test/use-fixtures` ASSOCs the
   namespace's fixture list rather than appending to it, so a second call
   silently REPLACES `each` — the tests still pass their own assertions, but
   nothing prunes between them any more and the namespace starts inheriting
   whatever the previously-run one left in the database and in Elasticsearch.
   With `:randomize? true` in tests.edn that is a different namespace every
   run, so the resulting failures look like flakes."
  [system-atom]
  {:once (fn [f]
           (ensure-test-database!)
           (reset! system-atom (ig/init (config/->system-config config)))
           (try (f)
                (finally
                  (when @system-atom
                    (ig/halt! @system-atom)
                    (reset! system-atom nil)))))
   :each (fn [f]
           (let [db (:lipas/db @system-atom)
                 search (:lipas/search @system-atom)]
             (prune-db! db)
             (when search (prune-es! search))
             (f)))})

(defn db-only-fixture
  "Starts database-only Integrant system, prunes between tests.

   For tests that only need database access (no search, no app).
   More efficient than full-system-fixture for job system tests.

   Usage:
   (defonce test-system (atom nil))
   (let [{:keys [once each]} (test-utils/db-only-fixture test-system)]
     (use-fixtures :once once)
     (use-fixtures :each each))

   ;; Access db:
   (defn test-db [] (:lipas/db @test-system))"
  [system-atom]
  {:once (fn [f]
           (ensure-test-database!)
           (reset! system-atom
                   (ig/init (select-keys (config/->system-config config) [:lipas/db])))
           (try (f)
                (finally
                  (when @system-atom
                    (ig/halt! @system-atom)
                    (reset! system-atom nil)))))
   :each (fn [f]
           (prune-db! (:lipas/db @system-atom))
           (f))})

;; ========================================
;; Job System Test Helpers
;; ========================================

(defn get-job-by-id
  "Fetch a job by ID from the database.
   Returns a map with namespaced keys (e.g., :jobs/id, :jobs/status)."
  [db id]
  (first (next-jdbc/execute! db ["SELECT * FROM jobs WHERE id = ?" id])))

(defn get-all-jobs
  "Fetch all jobs from the database ordered by created_at.
   Returns a vector of maps with namespaced keys (e.g., :jobs/id, :jobs/status)."
  [db]
  (next-jdbc/execute! db ["SELECT * FROM jobs ORDER BY created_at"]))

(defn wait-for-condition
  "Wait up to timeout-ms for condition-fn to return truthy value.
   Polls every 100ms. Returns true if condition was met, false if timed out."
  [condition-fn timeout-ms]
  (let [start-time (System/currentTimeMillis)
        end-time (+ start-time timeout-ms)]
    (loop []
      (if (condition-fn)
        true
        (if (< (System/currentTimeMillis) end-time)
          (do (Thread/sleep 100)
              (recur))
          false)))))

;; Test emailer that records sent emails
(defrecord TestEmailer [sent-emails]
  email/Emailer
  (send! [_ msg]
    (swap! sent-emails conj msg)
    {:status :sent :message-id (str "test-" (System/currentTimeMillis))}))

(defn create-test-emailer
  "Create a test emailer that records all sent emails.
   Access sent emails via (:sent-emails emailer) - returns an atom of messages."
  []
  (->TestEmailer (atom [])))

(defn create-test-dead-letter-job!
  "Create a dead letter job directly for testing dead letter management.

   Options:
   - :job-type       - Type of job (default: \"email\")
   - :payload        - Job payload (default: {:to \"test@example.com\" :template \"welcome\"})
   - :error-message  - Error message (default: \"SMTP connection failed\")
   - :acknowledged   - Boolean, if true marks as acknowledged by \"system\"
   - :acknowledged-by - If provided, marks the job as acknowledged by this user

   Returns the created dead letter job record."
  [db & [{:keys [job-type payload error-message acknowledged acknowledged-by]
          :or {job-type "email"
               payload {:to "test@example.com" :template "welcome"}
               error-message "SMTP connection failed"}}]]
  (let [ack-fn (requiring-resolve 'lipas.jobs.db/acknowledge-dead-letter!)
        get-fn (requiring-resolve 'lipas.jobs.db/get-dead-letter-by-id)
        original-job {:id 999
                      :type job-type
                      :payload payload
                      :status "processing"
                      :priority 100
                      :attempts 3
                      :max_attempts 3
                      :run_at (str (java.time.Instant/now))
                      :created_at (str (java.time.Instant/now))
                      :updated_at (str (java.time.Instant/now))}
        dlj (first
              (next-jdbc/execute!
                db
                ["INSERT INTO dead_letter_jobs (original_job, error_message)
                VALUES (?::jsonb, ?) RETURNING id"
                 (j/generate-string original-job)
                 error-message]))
        dlj-id (:dead_letter_jobs/id dlj)
        ;; Support both :acknowledged (boolean) and :acknowledged-by (string)
        ack-user (or acknowledged-by (when acknowledged "system"))]
    (when ack-user
      (ack-fn db {:id dlj-id :acknowledged_by ack-user}))
    (get-fn db {:id dlj-id})))

;;; ES field-path checks ;;;

(defn sample-prop-filter
  "A property filter that restricts something, shaped like the map search UI
   builds it for a prop of `prop-def`'s data-type
   (lipas.ui.search.views/add-property-filter)."
  [prop-def]
  (case (:data-type prop-def)
    "numeric" {:type :range :min 1 :max 10}
    "boolean" {:type :boolean :value true}
    "string" {:type :string :text "x"}
    ("enum" "enum-coll") {:type :enum :values [(-> prop-def :opts keys first)]}))

(defn mapped-fields
  "Set of field paths (strings) an index mapping from
   `lipas.backend.search/mappings` defines, sub-fields included — e.g.
   `\"name\"` and `\"name.keyword\"`. Handles both the flat dotted keys of
   the generated sports-site mapping and nested `:properties` objects."
  [index-mapping]
  (letfn [(walk [prefix props]
            (mapcat (fn [[k v]]
                      (let [path (str prefix (name k))]
                        (concat [path]
                                (map #(str path "." (name %)) (keys (:fields v)))
                                (when (:properties v)
                                  (walk (str path ".") (:properties v))))))
                    props))]
    (set (walk "" (get-in index-mapping [:mappings :properties])))))

(def ^:private field-keyed-clauses
  "Query clauses and decay functions whose map keys are the fields queried."
  #{:term :terms :range :wildcard :prefix :match :match_phrase
    :geo_bounding_box :geo_shape :geo_distance :exp :gauss :linear})

(defn- sort-fields
  "Fields of an ES `:sort` value: `{field opts}` entries, or the field keys
   of a `_geo_distance` sort (the ones holding a point, not an option)."
  [sort]
  (for [entry (if (sequential? sort) sort [sort])
        :when (map? entry)
        [k v] entry
        field (if (= :_geo_distance k)
                (keep (fn [[gk gv]] (when (map? gv) gk)) v)
                [k])]
    field))

(defn query-fields
  "Set of field paths (strings) an ES request body references: field keys
   of term/terms/range/wildcard/geo/decay clauses, every `:field` value
   (exists, aggregations), `:sort` fields and the `:fields` of
   `simple_query_string` with boosts stripped. Those may be `*` patterns;
   check them with `unmapped-fields`."
  [body]
  (let [acc (atom #{})]
    (clojure.walk/postwalk
      (fn [x]
        (when (map? x)
          (doseq [[k v] x]
            ;; A `{:terms {:field ...}}` is an aggregation, not a query —
            ;; its field is picked up by the `:field` branch below.
            (when (and (field-keyed-clauses k) (map? v) (not (contains? v :field)))
              (swap! acc into (map name (keys v))))
            (when (and (= :field k) (or (string? v) (keyword? v)))
              (swap! acc conj (name v)))
            (when (= :sort k)
              (swap! acc into (map name (sort-fields v))))
            (when (and (= :simple_query_string k) (map? v))
              (swap! acc into (map #(str/replace (name %) #"\^[\d.]+$" "")
                                   (:fields v))))))
        x)
      body)
    @acc))

(defn unmapped-fields
  "Fields `body` references (see `query-fields`) that `mapped` (see
   `mapped-fields`) doesn't have. A `*` pattern counts as mapped when it
   matches at least one mapped field. ES matches an unmapped path silently
   with zero hits, so tests assert this is empty."
  [mapped body]
  (set (remove (fn [field]
                 (if (str/includes? field "*")
                   (let [re (re-pattern (str/join ".*" (map #(java.util.regex.Pattern/quote %)
                                                            (str/split field #"\*" -1))))]
                     (some #(re-matches re %) mapped))
                   (contains? mapped field)))
               (query-fields body))))
