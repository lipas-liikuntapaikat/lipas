(ns lipas.ui.sports-sites.activities.events
  (:require [ajax.core :as ajax]
            [lipas.utils :as utils]
            [re-frame.core :as rf]))

(rf/reg-event-fx ::add-route
  (fn [{:keys [db]} [_ lipas-id]]
    {:db (-> db
             (assoc-in [:sports-sites :activities :mode] :add-route)
             (assoc-in [:sports-sites :activities :selected-route-id] (str (random-uuid))))
     :fx [[:dispatch
           [:lipas.ui.map.events/start-editing lipas-id :selecting "LineString"]]]}))

(rf/reg-event-fx ::finish-route
  (fn [{:keys [db]} _]
    {:db (assoc-in db [:sports-sites :activities :mode] :route-details)
     :fx []}))

(rf/reg-event-fx ::clear
  (fn [{:keys [db]} _]
    {:db (-> db
             (assoc-in [:sports-sites :activities :mode] :default)
             (assoc-in [:sports-sites :activities :selected-route-id] nil)
             (assoc-in [:sports-sites :activities :route-view] nil))}))

;; Changes made in the form of an activity's only route. It has every part of
;; the site (see subs/routes): the ones there are now, not when the form was
;; opened, as parts can be added, joined and removed on the map meanwhile.
(rf/reg-event-fx ::edit-only-route
  (fn [{:keys [db]} [_ lipas-id activity-k route]]
    (let [edit     (get-in db [:sports-sites lipas-id :editing])
          features (get-in edit [:location :geometries :features])]
      ;; Never in place of several routes
      (when-not (next (get-in edit [:activities activity-k :routes]))
        {:dispatch [:lipas.ui.sports-sites.events/edit-field lipas-id [:activities activity-k :routes]
                    [(assoc route :fids (into #{} (map :id) features))]]}))))

(rf/reg-event-fx ::finish-route-details
  (fn [{:keys [db]} [_ {:keys [fids route id lipas-id activity-k]}]]
    (let [edits                (get-in db [:sports-sites lipas-id :editing])
          current-routes       (get-in edits [:activities activity-k :routes] [])
          current-routes-by-id (utils/index-by :id current-routes)

          mode       (if (get current-routes-by-id id) :update :add)
          new-routes (condp = mode
                       :add    (conj current-routes
                                     (assoc route :fids fids :id id))
                       :update (-> current-routes-by-id
                                   (assoc id (assoc route :fids fids))
                                   vals
                                   vec))]
      {:db (-> db
               (assoc-in [:sports-sites :activities :mode] :default)
               (assoc-in [:sports-sites :activities :selected-route-id] nil))
       :fx [[:dispatch [:lipas.ui.map.events/continue-editing :view-only]]
            [:dispatch [:lipas.ui.sports-sites.events/edit-field lipas-id [:activities activity-k :routes]
                        new-routes]]]})))

(rf/reg-event-fx ::cancel-route-details
  (fn [{:keys [db]} _]
    {:db (assoc-in db [:sports-sites :activities :mode] :default)
     :fx [[:dispatch [:lipas.ui.map.events/continue-editing]]]}))

(rf/reg-event-fx ::select-route
  (fn [{:keys [db]} [_ lipas-id {:keys [fids id]}]]
    {:db (-> db
             (assoc-in [:sports-sites :activities :mode] :route-details)
             (assoc-in [:sports-sites :activities :selected-route-id] id))
     :fx [[:dispatch [:lipas.ui.map.events/highlight-features (set fids)]]
          [:dispatch [:lipas.ui.map.events/start-editing lipas-id :selecting "LineString"]]]}))

(rf/reg-event-fx ::delete-route
  (fn [{:keys [db]} [_ lipas-id activity-k route-id]]
    (let [current-routes       (get-in db [:sports-sites lipas-id :editing :activities activity-k :routes] [])
          current-routes-by-id (utils/index-by :id current-routes)
          new-routes           (-> (dissoc current-routes-by-id route-id) vals vec)]
      {:db (-> db
               (assoc-in [:sports-sites :activities :mode] :default))
       :fx [[:dispatch [:lipas.ui.map.events/continue-editing]]
            [:dispatch [:lipas.ui.sports-sites.events/edit-field lipas-id [:activities activity-k :routes]
                        new-routes]]
            [:dispatch [:lipas.ui.map.events/clear-highlight]]]})))

(rf/reg-event-fx ::upload-utp-image
  (fn [{:keys [db]} [_ files lipas-id cb]]
    (let [file      (aget files 0)
          form-data (doto (js/FormData.)
                      (.append "filename" (or (aget file "name") ""))
                      (.append "lipas-id" lipas-id)
                      (.append "file" file))
          token     (-> db :user :login :token)]
      {:http-xhrio
       {:method          :post
        :uri             (str (:backend-url db) "/actions/upload-utp-image")
        :headers         {:Authorization (str "Token " token)}
        :body            form-data
        :response-format (ajax/transit-response-format)
        :on-success      [::upload-utp-image-success cb]
        :on-failure      [::upload-utp-image-failure]}})))

(rf/reg-event-fx ::upload-utp-image-success
  (fn [{:keys [_db]} [_ cb resp]]
    (cb resp)
    {}))

(rf/reg-event-fx ::upload-utp-image-failure
  (fn [{:keys [db]} _]
    (let [tr           (:translator db)
          notification {:message  (tr :notifications/save-failed)
                        :success? false}]
      {:dispatch [:lipas.ui.events/set-active-notification notification]})))

(rf/reg-event-fx ::select-route-view
  (fn [{:keys [db]} [_ v]]
    {:db (assoc-in db [:sports-sites :activities :route-view] v)}))
