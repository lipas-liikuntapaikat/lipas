(ns lipas.ui.service-notices.subs
  (:require [lipas.ui.lazy :as lazy]
            [re-frame.core :as rf]))

(rf/reg-sub ::dismissed
  (fn [db _]
    (get-in db [:service-notices :dismissed] #{})))

(rf/reg-sub ::front-page?
  :<- [:lipas.ui.subs/current-route]
  (fn [route _]
    (= :lipas.ui.routes/front-page (-> route :data :name))))

;; Every map route (site, LOI, ...) shares the map view.
(rf/reg-sub ::map-view?
  :<- [:lipas.ui.subs/current-route]
  (fn [route _]
    (= lazy/map-view (-> route :data :view))))

(rf/reg-sub ::visible
  :<- [::dismissed]
  :<- [::front-page?]
  :<- [::map-view?]
  (fn [[dismissed front-page? map-view?] _]
    ;; One `(when <who should see it> :notice-id)` per notice, in display
    ;; order.
    (->> [(when (or front-page? map-view?) :lvv-transfer)]
         (remove nil?)
         (remove dismissed)
         vec)))
