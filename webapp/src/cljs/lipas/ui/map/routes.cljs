(ns lipas.ui.map.routes
  "Route definitions only — the map views/events live in the lazy :map
   module, loaded by lipas.ui.routes/on-navigate before controllers run."
  (:require [lipas.schema.sports-sites :as sports-sites-schema]
            [lipas.ui.lazy :as lazy]
            [lipas.ui.utils :refer [==>]]))

(def routes
  ["liikuntapaikat"
   {:name      :lipas.ui.routes/map
    :tr-key    :sport/headline
    :view      lazy/map-view
    :hide-nav? true}

   [""
    {:name :lipas.ui.routes.map/map
     :controllers
     [{:start
       (fn [_]
         (==> [:lipas.ui.map.events/show-sports-site* nil]))}
      ;; A link to a view of the map (lipas.view-link)
      {:identity
       (fn [match]
         (not-empty (:query-params match)))
       :start
       (fn [params]
         (when params
           (==> [:lipas.ui.map.events/open-view-link params])))}]}]

   ["/loi/:loi-id"
    {:name       :lipas.ui.routes.map/loi-view
     :parameters {:path [:map [:loi-id :string]]}
     :controllers
     [{:identity
       (fn [match]
         (-> match :parameters :path :loi-id))
       :start
       (fn [loi-id]
         (let [on-success [:lipas.ui.map.events/show-loi* loi-id]]
           (==> [:lipas.ui.loi.events/get loi-id on-success])))}]}]

   ["/:lipas-id"
    {:name       :lipas.ui.routes.map/details-view
     :parameters {:path [:map [:lipas-id #'sports-sites-schema/lipas-id]]}
     :controllers
     [{:identity
       (fn [match]
         (-> match :parameters :path :lipas-id))
       :start
       (fn [lipas-id]
         (let [on-success
               [[:lipas.ui.map.events/show-sports-site* lipas-id]
                #_[:lipas.ui.accessibility.events/get-statements lipas-id]
                ;; Not sure if zooming is good UX-wise...
                [:lipas.ui.map.events/zoom-to-site lipas-id]
                ;; Trigger search to reveal also sites nearby
                [:lipas.ui.search.events/submit-search]]]
           (==> [:lipas.ui.sports-sites.events/get lipas-id on-success])))}]}]])
