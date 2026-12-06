(ns lipas.ui.core
  (:require [day8.re-frame.http-fx]
            [lipas.ui.config :as config]
            [lipas.ui.effects]
            [lipas.ui.events :as events]
            [lipas.ui.help.events :as help-events]
            [lipas.ui.interceptors]
            [lipas.ui.local-storage]
            [lipas.ui.project-devtools :as project-devtools]
            [lipas.ui.routes :as routes]
            [lipas.ui.unsaved :as unsaved]
            [lipas.ui.utils :refer [==>] :as utils]
            [lipas.ui.views :as views]
            [re-frame.core :as rf]
            [reagent.dom.client :as rdomc]))

(def dev-backend-url "http://localhost:8091/api")

(defn dev-setup []
  (when config/debug?
    (enable-console-print!)
    (==> [::events/set-backend-url dev-backend-url])
    (println "dev mode, backend-url:" dev-backend-url)))

(defn qa-setup []
  (when-not (utils/prod?)
    (==> [::events/show-test-version-disclaimer])))

(defonce react-root (rdomc/create-root (.getElementById js/document "app")))

(defn ^:dev/after-load mount-root []
  (rf/clear-subscription-cache!)
  (project-devtools/start!)
  (routes/init!)
  (rdomc/render react-root [:f> views/main-panel]))

(defn init []
  (rf/dispatch-sync [::events/initialize-db])
  ;; Sync so the ?ohje= deep-link param is read before the router's
  ;; root-route redirect can rewrite the URL.
  (rf/dispatch-sync [::help-events/init])
  (dev-setup)
  (qa-setup)
  (unsaved/start-unload-guard!)
  (mount-root)

  ;; TODO remove after platform migration
  #_(when (utils/prod?)
      (re-frame/dispatch [::show-service-break-disclaimer])))

;; TODO remove after platform migration
#_(re-frame/reg-event-db
    ::show-service-break-disclaimer
    (fn [db _]
      (assoc db :active-disclaimer "Lipas-järjestelmän alustan päivitystöistä johtuva käyttökatko maanantaina 26.8. klo 18.00 – 20.00. Lipas-sovellus ja rajapinnat eivät ole tällöin käytettävissä.")))
