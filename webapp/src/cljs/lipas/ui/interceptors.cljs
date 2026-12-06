(ns lipas.ui.interceptors
  (:require [lipas.ui.local-storage :as local-storage]
            [lipas.ui.utils :as utils]
            [re-frame.core :as rf]))

(def check-token
  (rf/->interceptor
    :id      ::check-token
    :before  (fn [context]
               (let [expired? (some-> (local-storage/ls-get :login-data)
                                      :token
                                      utils/jwt-expired?)]
                 (if expired?
                   ;; Stop the event (the rest of the chain, the handler
                   ;; included): the session is renewed first, which makes
                   ;; the event again, or it ends.
                   (-> context
                       (assoc :queue [])
                       (assoc-in [:effects :dispatch]
                                 [:lipas.ui.login.events/session-expired
                                  (rf/get-coeffect context :event)]))
                   context)))))
