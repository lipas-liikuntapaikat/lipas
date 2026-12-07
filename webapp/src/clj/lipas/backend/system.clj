(ns lipas.backend.system
  (:require [clojure.pprint :refer [pprint]]
            [integrant.core :as ig]
            [lipas.backend.config :as config]
            [lipas.backend.db.db :as db]
            [lipas.backend.email :as email]
            [lipas.backend.handler :as handler]
            [lipas.backend.org :as org]
            [lipas.backend.search :as search]
            [nrepl.server :as nrepl]
            [ring.adapter.jetty :as jetty]
            [taoensso.timbre :as log]))

(defmethod ig/init-key :lipas/db [_ db-spec]
  (if (:dev db-spec)
    (do
      (println "Setting up db in dev mode (no pooling)")
      db-spec)
    (do
      (println "Setting up db with connection pool")
      (db/setup-connection-pool db-spec))))

(defmethod ig/halt-key! :lipas/db [_ pool]
  (when-not (and (map? pool) (:dev pool))
    (db/stop-connection-pool pool)))

(defmethod ig/init-key :lipas/emailer [_ config]
  (email/->SMTPEmailer config))

(defmethod ig/init-key :lipas/search [_ config]
  (let [client (search/create-cli config)
        indices (:indices config)]

    ;; Ensure indices exist
    (when (:create-indices config true)
      (doseq [[group m] indices
              [_k index-name] m]
        (println "Ensuring index" index-name "exists")
        (if-not (search/index-exists? client index-name)
          (let [mappings (get-in search/mappings [group] {})]
            (println "Creating index" index-name "with mappings:")
            (pprint mappings)
            (search/create-index! client index-name mappings))
          ;; An existing site or LOI index may predate fields added to its
          ;; mapping since: add them so saves work before the next reindex.
          (when-let [put-fields! (case group
                                   :sports-site search/put-added-fields!
                                   :lois search/put-lois-fields!
                                   nil)]
            (try
              (put-fields! client index-name)
              (catch Exception e
                (log/warn e "Could not add new fields to the mapping of" index-name)))))))

    {:client client
     :indices indices
     :mappings search/mappings}))

(defmethod ig/halt-key! :lipas/search [_ search]
  ;; Close the ES client so its connection pool and I/O-reactor threads are
  ;; released on halt/reset instead of leaking until the JVM exits.
  (some-> search :client search/close-cli))

(defmethod ig/init-key :lipas/mailchimp [_ config]
  config)

(defmethod ig/init-key :lipas/app [_ config]
  (handler/create-app config))

(defmethod ig/init-key :lipas/server [_ {:keys [app port]}]
  ;; :max-idle-time bumped from the adapter default (200000) to match nginx's
  ;; /api proxy_read_timeout (300s). Long-running synchronous one-time ops (e.g.
  ;; org site-reclaim, which is ~350ms/site) hold the connection idle the whole
  ;; time, so the connection idle timeout is the real ceiling — keep it aligned
  ;; with nginx so neither hop kills the request before the other.
  (jetty/run-jetty app {:port port :join? false :max-idle-time 300000}))

(defmethod ig/halt-key! :lipas/server [_ server]
  (.stop server))

(defmethod ig/init-key :lipas/nrepl [_ {:keys [port bind]}]
  (nrepl/start-server :port port :bind bind))

(defmethod ig/halt-key! :lipas/nrepl [_ server]
  (nrepl/stop-server server))

(defmethod ig/init-key :lipas/open-ai [_ _config])

(defmethod ig/halt-key! :lipas/open-ai [_ _m])

(defmethod ig/init-key :lipas/gemini [_ _config])

(defmethod ig/halt-key! :lipas/gemini [_ _m])

(defmethod ig/init-key :lipas/ptv [_ config]
  (let [db (:db config)
        get-config-fn (fn [ptv-org-id]
                        (if-let [org (org/get-org-by-ptv-org-id db ptv-org-id)]
                          (:ptv-data org)
                          (do
                            (log/warn "No LIPAS org found for PTV org-id" ptv-org-id)
                            nil)))]
    (-> config
        (dissoc :db) ; Remove db from config as we don't need to carry it around
        (assoc :tokens (atom {})
               :get-config-by-ptv-org-id-fn get-config-fn))))

(defmethod ig/halt-key! :lipas/ptv [_ _m])

(defn mask [_s]
  "[secret]")

(defn start-system!
  ([]
   (start-system! config/system-config))
  ([config]
   (let [system (ig/init config)]
     (prn "System started with config:")
     (pprint (-> config
                 (update-in [:lipas/db :password] mask)
                 (update-in [:lipas/emailer :pass] mask)
                 (update-in [:lipas/search :pass] mask)
                 (update-in [:lipas/mailchimp :api-key] mask)
                 (update-in [:lipas/app :accessibility-register :secret-key] mask)
                 (update-in [:lipas/app :mml-api :api-key] mask)))
     system)))

(def current-system (atom nil))

(defn stop-system! [system]
  (ig/halt! system))

(defn -main [& args]
  (let [mode (first args)]
    (case mode
      "server"
      (do
        (log/set-min-level! :info)
        (println "Starting LIPAS server...")
        (reset! current-system (start-system! config/system-config)))

      "worker"
      (do
        (log/set-min-level! :info)
        (println "Starting LIPAS worker...")
        (require 'lipas.jobs.system)
        (let [start-worker! (resolve 'lipas.jobs.system/start-worker-system!)]
          (reset! current-system (start-worker!))
          (.addShutdownHook (Runtime/getRuntime)
                            (Thread. #((resolve 'lipas.jobs.system/stop-worker-system!) @current-system) "shutdown-hook"))))

      ;; Default to server for backward compatibility
      (do
        (println "No mode specified, defaulting to server...")
        (println "Usage: java -jar backend.jar [server|worker]")
        (reset! current-system (start-system! config/system-config))))))
