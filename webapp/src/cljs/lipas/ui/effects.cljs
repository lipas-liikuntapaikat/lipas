(ns lipas.ui.effects
  (:require ["file-saver" :as filesaver]
            [lipas.ui.config :as config]
            [lipas.ui.lazy :as lazy]
            [lipas.ui.routes :as routes]
            [re-frame.core :as rf]))

;; Debounce state - maps debounce keys to timeout IDs
(defonce ^:private debounce-timeouts (atom {}))

(rf/reg-fx ::dispatch-debounce
  (fn [[id event-vec delay]]
    ;; Cancel any previous timeout with the same ID
    (when-let [timeout-id (@debounce-timeouts id)]
      (js/clearTimeout timeout-id))
    ;; Schedule new dispatch and track timeout ID
    (swap! debounce-timeouts assoc id
           (js/setTimeout
             (fn []
               (rf/dispatch event-vec)
               (swap! debounce-timeouts dissoc id))
             delay))))

(rf/reg-fx ::stop-debounce
  (fn [id]
    ;; Cancel debounced dispatch
    (when-let [timeout-id (@debounce-timeouts id)]
      (js/clearTimeout timeout-id)
      (swap! debounce-timeouts dissoc id))))

(rf/reg-fx ::reset-scroll!
  (fn  [_]
    (js/window.scrollTo 0 0)))

(defn- with-element
  "Calls `f` with the element of DOM id `id` once the render that may have
   just shown it has run: the frame Reagent renders in, then past React's
   effects, where a closing MUI dialog gives the focus back to the button
   that opened it. An element not there yet (a lazy module still loading)
   is waited for, up to 3 s."
  [id f]
  (js/requestAnimationFrame
    (fn []
      (letfn [(attempt [tries]
                (if-let [el (js/document.getElementById id)]
                  (f el)
                  (when (pos? tries)
                    (js/setTimeout #(attempt (dec tries)) 100))))]
        (js/setTimeout #(attempt 30) 50)))))

(rf/reg-fx ::scroll-into-view!
  ;; The element with this DOM id to the top of its scroll container (timed
  ;; as ::focus!, so a closing dialog's focus doesn't scroll back to the
  ;; button it was opened from).
  (fn [id]
    (with-element id #(.scrollIntoView % #js {:block "start"}))))

(rf/reg-fx ::focus!
  ;; Moves the keyboard focus to the element with this DOM id.
  (fn [id]
    (with-element id #(.focus % #js {:preventScroll true}))))

(rf/reg-fx ::copy-to-clipboard!
  (fn [text]
    (-> (js/navigator.clipboard.writeText text)
        (.catch #(js/console.error "Copy to clipboard failed:" %)))))

(rf/reg-fx ::write-clipboard!
  ;; Like ::copy-to-clipboard!, but tells how it went: the browser may not
  ;; let the page use the clipboard, or not have one (e.g. without https).
  (fn [{:keys [text on-success on-failure]}]
    (if-let [^js clipboard (.-clipboard js/navigator)]
      (.then (.writeText clipboard text)
             #(rf/dispatch on-success)
             #(rf/dispatch on-failure))
      (rf/dispatch on-failure))))

(rf/reg-fx ::download-excel!
  ;; zipcelx (+ jszip) lives in the lazy :xlsx module; first export pays
  ;; a short module fetch, later ones call straight through.
  (fn [config]
    (lazy/load! :xlsx #((deref (:xlsx lazy/modules)) config))))

(rf/reg-fx ::save-as!
  (fn [{:keys [blob filename]}]
    (filesaver/saveAs blob filename)))

(rf/reg-fx ::request-geolocation!
  (fn  [cb]
    (when-let [geolocation (-> js/navigator .-geolocation)]
      (.getCurrentPosition geolocation cb))))

(rf/reg-fx ::navigate!
  (fn [args]
    (apply routes/navigate! args)))

(rf/reg-fx ::open-link-in-new-window!
  (fn [url]
    (.open js/window url)))

(rf/reg-fx :tracker/page-view!
  (fn [[path]]
    #_(println "Track!" path)
    (when-not config/debug?
      ;; Matomo records location.href unless told otherwise, and every emailed
      ;; link carries a credential in ?token= (magic login, password reset,
      ;; registration, email change). Tracking the URL without it keeps those
      ;; out of the analytics database. setCustomUrl sticks, so heartbeats and
      ;; link clicks that follow use it too.
      (let [url (js/URL. (.-href js/location))]
        (.delete (.-searchParams url) "token")
        (.push (.-_paq js/window) #js ["setCustomUrl" (.toString url)])
        (.push (.-_paq js/window) #js ["trackPageView" (str path)])))))

(rf/reg-fx :tracker/event!
  (fn [[category action k v]]
    #_(println "Event!" category action k v)
    (when-not config/debug?
      (.push (.-_paq js/window) #js ["trackEvent" category action k v]))))

(rf/reg-fx :tracker/search!
  (fn [[k category results-count]]
    #_(println "Search!" k category results-count)
    (when-not config/debug?
      (.push (.-_paq js/window) #js ["trackSiteSearch" k category results-count]))))

(def dimensions
  {"user-type" 1})

(rf/reg-fx :tracker/set-dimension!
  (fn [[k v]]
    #_(println "Custom dimension!" k v)
    (if-let [id (dimensions (name k))]
      (.push (.-_paq js/window) #js ["setCustomDimension" id v])
      (println "Unknown dimension" k))))

#_(def variables {})

#_(re-frame/reg-fx
    :tracker/set-variable!
    (fn [[k v scope]]
      #_(println "Custom variable!" k v scope)
      (if-let [idx (variables (name k))]
        (.push (.-_paq js/window) #js ["setCustomVariable" idx (name k) (name v) (name scope)])
        (println "Unknown variable" k))))
