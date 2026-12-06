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
;; asks before the URL changes; Back and Forward have changed it already,
;; so it is put back while the user decides.

(defonce ^:private shown-path*
  ;; The location of the last navigation that went through: path, query
  ;; and fragment, as reitit reads them.
  (atom nil))

(defn- location-path []
  (str (.. js/window -location -pathname)
       (.. js/window -location -search)
       (.. js/window -location -hash)))

(defn- pathname [path]
  (some-> path (str/split #"[?#]") first))

(defn- asks-to-leave?
  "Whether going to `path` needs the user's consent: it leaves the page
   (a query or a fragment of its own doesn't) and edits are unsaved."
  [path]
  (and (not= (pathname path) (pathname @shown-path*))
       (unsaved/must-ask?)))

(declare on-navigate)

(defn- push-path!
  "Goes to `path` (with its query and fragment) as reitit does on a link."
  [path]
  (.pushState js/window.history nil "" path)
  (on-navigate (match-by-path path)))

(defn navigate!
  ([path]
   (navigate! path nil))
  ([path & args]
   (cond (and (string? path) (or (str/starts-with? path "http")
                                 (str/starts-with? path "tel:")
                                 (str/starts-with? path "mailto:")))
         ;; External link. Leaving the page, the browser asks itself while
         ;; edits are unsaved (unsaved/start-unload-guard!).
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

(defn on-navigate [new-match]
  (let [current-path (utils/current-path)]
    (cond
      ;; Fix deprecated url with hash
      (str/starts-with? current-path "/#")
      (set! js/window.location.href (-> (utils/current-path) (subs 2)))

      ;; Back or Forward away from unsaved edits: the browser shows the
      ;; new URL already. Put the shown page's URL back (pushed, so a
      ;; further Back asks again) and go if the user agrees.
      (asks-to-leave? (location-path))
      (let [target (location-path)]
        (.pushState js/window.history nil "" @shown-path*)
        (unsaved/ask-to-leave! #(push-path! target)))

      :else
      ;; Lazy routes carry a shadow.lazy loadable in :view. Load its
      ;; module before ::navigated so the route's controllers dispatch
      ;; into registered event handlers. While loading, the previous
      ;; view stays rendered.
      (let [token (swap! nav-token* inc)
            view (-> new-match :data :view)]
        (reset! shown-path* (location-path))
        (if (and (lazy/loadable? view) (not (lazy/ready? view)))
          (lazy/load! view #(when (= token @nav-token*)
                              (==> [:lipas.ui.events/navigated new-match])))
          (==> [:lipas.ui.events/navigated new-match]))))))

(defn init! []
  (rfe/start!
    routes
    on-navigate
    {:use-fragment false
     :ignore-anchor-click? ignore-anchor-click?}))

(comment
  (require '[reitit.core :as reitit])
  (reitit/route-names routes))
