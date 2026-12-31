(ns lipas.i18n.utils
  (:require
    #?(:clj [clojure.edn :as edn])
    #?(:clj [clojure.java.io :as io])
    [clojure.string :as str]))

(def top-level-keys
  [:accessibility
   :actions
   :analysis
   :confirm
   :data-users
   :dimensions
   :disclaimer
   :duration
   :error
   :feedback
   :general
   :help
   :home-page
   :ice
   :lipas-in-numbers
   :lipas.admin
   :lipas.bulk-operations
   :lipas.floorball
   :lipas.ice-stadium.rinks
   :lipas.location
   :lipas.org
   :lipas.org.ptv
   :lipas.properties
   :lipas.sports-site
   :lipas.sports-site.images
   :lipas.swimming-pool.facilities
   :lipas.swimming-pool.pool
   :lipas.swimming-pool.pools
   :lipas.swimming-pool.slides
   :lipas.user
   :lipas.user.permissions
   :lipas.user.permissions.roles
   :login
   :loi
   :map
   :map.address-search
   :map.basemap
   :map.demographics
   :map.import
   :map.join
   :map.overlay
   :map.resolve-address
   :map.ruler
   :map.tools
   :map.tools.simplify
   :menu
   :newsletter
   :notifications
   :open-data
   :partners
   :physical-units
   :pool-structures
   :pool-types
   :ptv
   :ptv.actions
   :ptv.audit
   :ptv.audit.status
   :ptv.double-link
   :ptv.preview
   :ptv.review
   :ptv.service
   :ptv.tools.ai
   :ptv.tools.generate-services
   :ptv.wizard
   :register
   :reminders
   :reports
   :reset-password
   :retkikartta
   :search
   :service-notices
   :sport
   :sports-site.elevation-profile
   :stats
   :stats-metrics
   :status
   :swim
   :time
   :type
   :units
   :user
   :utp])

(defn safe-filename
  "Converts a keyword name to a safe filename by replacing dots with underscores"
  [filename]
  (str/replace filename "." "_"))

#?(:clj
   ;; Resolve shadow.resource/slurp-resource once, serialized. deftranslations
   ;; expands concurrently for i18n.fi/se/en under shadow's parallel release
   ;; compile; a bare (requiring-resolve ...) per call races on the half-loaded
   ;; namespace and throws "unbound fn: #'shadow.resource/slurp-resource" on a
   ;; cold build. The delay forces a single, ordered load and never runs on the
   ;; JVM (which takes the plain-slurp path below).
   (def ^:private slurp-resource!
     (delay (requiring-resolve 'shadow.resource/slurp-resource))))

#?(:clj
   (defmacro deftranslations
     "Defines a translations map at compile time by loading all EDN files.

     When expanded by the ClojureScript compiler, reads files via
     shadow.resource/slurp-resource so shadow-cljs records them as
     compilation inputs of the consuming namespace and invalidates its
     cache when they change. On the JVM side plain slurp is used and
     shadow/cljs compiler namespaces are never loaded."
     [lang]
     (let [cljs? (some? (:ns &env))
           translations-map
           (reduce
             (fn [m kw]
               (let [safe-name (safe-filename (name kw))
                     path (str "lipas/i18n/" lang "/" safe-name ".edn")
                     resource (io/resource path)]
                 (if resource
                   (let [content (edn/read-string
                                   (if cljs?
                                     (@slurp-resource! &env path)
                                     (slurp resource)))]
                     (assoc m kw content))
                   (do
                     (println "WARNING: Missing translation file:" path)
                     m))))
             {}
             top-level-keys)]
       `(def ~'translations '~translations-map))))
