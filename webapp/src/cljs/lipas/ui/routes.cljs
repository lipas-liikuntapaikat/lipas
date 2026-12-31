(ns lipas.ui.routes
  (:require [clojure.string :as str]
            [lipas.ui.admin.routes :as admin]
            [lipas.ui.email-change.routes :as email-change]
            [lipas.ui.forgot-password.routes :as forgot-password]
            [lipas.ui.front-page.routes :as front-page]
            [lipas.ui.lazy :as lazy]
            [lipas.ui.login.routes :as login]
            [lipas.ui.map.routes :as lmap]
            [lipas.ui.org.routes :as org]
            [lipas.ui.register.routes :as register]
            [lipas.ui.stats.routes :as stats]
            [lipas.ui.unsaved :as unsaved]
            [lipas.ui.user.routes :as user]
            [lipas.ui.utils :refer [==>] :as utils]
            [reitit.coercion.malli :as rcm]
            [reitit.frontend :as rf]
            [reitit.frontend.easy :as rfe]
            [reitit.frontend.history :as rfh]))

(defn navigate-async! [url]
  (==> [:lipas.ui.events/navigate url]))

(def root-route
  [""
   {:name ::root
    :controllers
    [{:start
      (fn [& _params]
        (navigate-async!
          (if (= "liikuntapaikat.lipas.fi" (utils/domain))
            :lipas.ui.routes.map/map
            :lipas.ui.routes/front-page)))}]}])

(def routes
  (rf/router
    ["/"
     root-route
     front-page/routes
     login/routes
     user/routes
     org/routes
     forgot-password/routes
     register/routes
     email-change/routes
     lmap/routes
     admin/routes
     stats/routes]
    {:data {:coercion rcm/coercion}}))

(defn match-by-path [path]
  (let [path (str/replace path #"/#" "")]
    (rf/match-by-path routes path)))

;;; Leaving unsaved edits ;;;
;; A navigation that leaves the page shown while there are unsaved edits
;; (lipas.ui.unsaved) asks first. One made in code (navigate!) or by a link
;; asks before the URL changes. Back and Forward have changed it already,
;; so the browser travels back to the shown page while the user decides,
;; and on to where they were going if they agree.

(defonce ^:private shown-path*
  ;; The location of the last navigation that went through: path, query
  ;; and fragment, as reitit reads them.
  (atom nil))

(defonce ^:private shown-key*
  ;; Its session history entry (entry-key).
  (atom nil))

(defonce ^:private travel*
  ;; Our own trip through the history, {:to key :revert? bool}: a revert
  ;; takes the browser back to the shown page's entry and shows nothing
  ;; new; the other is a leave the user agreed to.
  (atom nil))

(defn- location-path []
  (str (.. js/window -location -pathname)
       (.. js/window -location -search)
       (.. js/window -location -hash)))

;; The session history's entries are told apart by the Navigation API,
;; where the browser has it: reitit keeps no state of its own in them
;; (history.state is always nil). By key, not by place: right after a push
;; at the history's limit (50 in Chrome) the current entry's index still
;; counts the oldest entry, which the push drops.

(defn- entry-key
  "The current session history entry's key, or nil without the Navigation
   API."
  []
  (let [^js navigation (.-navigation js/window)
        ^js entry      (some-> navigation .-currentEntry)]
    (some-> entry .-key)))

(defn- has-entry? [key]
  (let [^js navigation (.-navigation js/window)]
    (boolean (some (fn [^js entry] (= key (.-key entry)))
                   (.entries navigation)))))

(defn- travel-to!
  "Takes the browser to the session history entry `key`."
  [key]
  (let [^js navigation (.-navigation js/window)
        ^js result     (.traverseTo navigation key)]
    ;; refused if the entry has gone meanwhile: no trip then
    (.catch (.-committed result) #(reset! travel* nil))
    (.catch (.-finished result) (fn [_]))))

(defn- pathname [path]
  (some-> path (str/split #"[?#]") first))

(defn- edited-site-page?
  "Whether `path` is the page of a site whose edit is open: going there
   leaves no edit (a failed save returns there)."
  [path]
  (let [match (match-by-path path)]
    (and (= :lipas.ui.routes.map/details-view (-> match :data :name))
         (unsaved/editing-site? (-> match :parameters :path :lipas-id)))))

(defn- asks-to-leave?
  "Whether going to `path` needs the user's consent: it leaves the page
   (a query or a fragment of its own doesn't), edits are unsaved, and it
   isn't the page of the site being edited."
  [path]
  (and (not= (pathname path) (pathname @shown-path*))
       (unsaved/must-ask?)
       (not (edited-site-page? path))))

(declare on-navigate)

(defn- push-path!
  "Goes to `path` (with its query and fragment) as reitit does on a link."
  [path]
  (.pushState js/window.history nil "" path)
  (on-navigate (match-by-path path)))

(defn- hold!
  "Back or Forward away from unsaved edits: the browser shows `target`
   already. Travel back to the shown page while the user decides, and on
   again if they agree, so the history stays as it was. Without the
   entries' keys, put the shown page's URL back as a new entry instead (a
   further Back asks again) and push the target."
  [target]
  (let [shown @shown-key*
        here  (entry-key)]
    (if (and shown here (not= shown here) (has-entry? shown))
      (do (reset! travel* {:to shown :revert? true})
          (travel-to! shown)
          (unsaved/ask-to-leave! (fn []
                                   (reset! travel* {:to here})
                                   (travel-to! here))))
      (do (.pushState js/window.history nil "" @shown-path*)
          (reset! shown-key* (entry-key))
          (unsaved/ask-to-leave! #(push-path! target))))))

(defn navigate!
  ([path]
   (navigate! path nil))
  ([path & args]
   (cond (and (string? path) (str/starts-with? path "http"))
         ;; External page: our question while edits are unsaved, and then
         ;; not the browser's too (unsaved/start-unload-guard!).
         (unsaved/leave-edits! (fn []
                                 (unsaved/release-page!)
                                 (set! (.-location js/window) path)))

         ;; Phone or mail app: the page stays.
         (and (string? path) (or (str/starts-with? path "tel:")
                                 (str/starts-with? path "mailto:")))
         (set! (.-location js/window) path)

         ;; Internal link
         :else
         (let [match (when (string? path) (-> path match-by-path))
               kw    (cond
                       (keyword? path) path
                       (string? path)  (-> match :data :name))
               args  (into [kw] (remove nil?) (conj args (-> match :parameters :path)))
               push! #(apply rfe/push-state args)
               target (when kw (apply rfe/href args))]
           (if (and target (asks-to-leave? target))
             (unsaved/ask-to-leave! push!)
             (push!))))))

(defn- ignore-anchor-click?
  "reitit's check of whether it follows a clicked link itself (an internal
   one), and if so, the question first while the link leaves unsaved
   edits: it is followed only if the user agrees."
  [router e el ^goog.Uri uri]
  (and (rfh/ignore-anchor-click? router e el uri)
       (let [path (str (.getPath uri)
                       (when (.hasQuery uri) (str "?" (.getQuery uri)))
                       (when (.hasFragment uri) (str "#" (.getFragment uri))))]
         (if (asks-to-leave? path)
           (do (.preventDefault e)
               (unsaved/ask-to-leave! #(push-path! path))
               false)
           true))))

;; Monotonic navigation token. A lazy-module load completing after the
;; user has already navigated elsewhere must not dispatch its (now stale)
;; ::navigated — that would overwrite current-route with an older match
;; and desync the rendered view from the URL. Every navigation bumps the
;; token; a load callback only fires if its token is still the latest.
(defonce nav-token* (atom 0))

(defn- show!
  "Shows the page of `new-match`."
  [new-match]
  ;; Lazy routes carry a shadow.lazy loadable in :view. Load its
  ;; module before ::navigated so the route's controllers dispatch
  ;; into registered event handlers. While loading, the previous
  ;; view stays rendered.
  (let [token (swap! nav-token* inc)
        view (-> new-match :data :view)]
    (reset! shown-path* (location-path))
    (reset! shown-key* (entry-key))
    (if (and (lazy/loadable? view) (not (lazy/ready? view)))
      (lazy/load! view #(when (= token @nav-token*)
                          (==> [:lipas.ui.events/navigated new-match])))
      (==> [:lipas.ui.events/navigated new-match]))))

(defn on-navigate [new-match]
  (let [current-path (utils/current-path)
        travel       @travel*
        travelled?   (and (some? travel) (= (entry-key) (:to travel)))]
    (when travelled?
      (reset! travel* nil))
    (cond
      ;; Fix deprecated url with hash
      (str/starts-with? current-path "/#")
      (set! js/window.location.href (-> (utils/current-path) (subs 2)))

      ;; Back at the shown page while the user decides (hold!)
      (and travelled? (:revert? travel))
      nil

      ;; Back or Forward away from unsaved edits
      (and (not travelled?) (asks-to-leave? (location-path)))
      (hold! (location-path))

      :else
      (show! new-match))))

(defn- decodable? [s]
  (try
    (js/decodeURIComponent s)
    true
    (catch :default _ false)))

(defn- drop-broken-params!
  "Takes query parameters with broken percent-encoding, such as the end of
  a link cut short (`q=j%C3`), off the address: the router can't read them,
  and the whole app would fail to start."
  []
  (let [^js location (.-location js/window)
        params (str/split (subs (.-search location) 1) #"&")]
    (when-not (every? decodable? params)
      (let [query (str/join "&" (filter decodable? params))]
        (.replaceState js/window.history nil ""
                       (str (.-pathname location)
                            (when (seq query) (str "?" query))
                            (.-hash location)))))))

(defn init! []
  (drop-broken-params!)
  (rfe/start!
    routes
    on-navigate
    {:use-fragment false
     :ignore-anchor-click? ignore-anchor-click?}))

(comment
  (require '[reitit.core :as reitit])
  (reitit/route-names routes))
