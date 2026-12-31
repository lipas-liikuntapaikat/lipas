(ns lipas.ui.requires-test
  "Requires that look unused but aren't. Without them the interface compiles
  and lints clean, and breaks when it runs."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]))

(def ^:private core-names
  "Names in cljs.core that a component can have too. If the component isn't
  required, `[:> Box ...]` means cljs.core/Box: no warning, broken view."
  #{"Box" "List" "Symbol" "Keyword" "Delay" "Atom" "Var" "Range" "Cons"
    "Empty" "Reduced" "Volatile" "MultiFn" "Namespace" "Repeat" "Iterate"
    "Cycle"})

(defn- read-ns [source]
  (read-string {:read-cond :allow :features #{:cljs}} source))

(defn- libspecs [ns-form]
  (->> ns-form
       (filter seq?)
       (filter (comp #{:require :require-macros} first))
       (mapcat rest)
       (map #(if (sequential? %) % [%]))))

(defn- names-bound [ns-form]
  (set (for [[_lib & {:keys [as refer rename]}] (libspecs ns-form)
             nm (concat [as] (when (sequential? refer) refer) (vals rename))
             :when nm]
         (str nm))))

(def ^:private sources
  (delay
    (->> [(io/file "src/cljs") (io/file "src/cljc")]
         (mapcat file-seq)
         (filter #(re-find #"\.clj[cs]$" (.getName %)))
         (map (fn [f]
                (let [source (slurp f)
                      ns-form (read-ns source)]
                  {:file (str f) :source source :ns (second ns-form) :form ns-form}))))))

(deftest components-named-like-core-vars-are-required-test
  (is (< 200 (count @sources)) "finds the interface's sources")
  (doseq [{:keys [file source form]} @sources
          :let [used (->> (re-seq #"\[:>\s+([A-Za-z]+)[\s\]]" source)
                          (map second)
                          (filter core-names)
                          set)]
          :when (seq used)]
    (is (empty? (set/difference used (names-bound form)))
        (str file " uses these without requiring them"))))

;; Its callers in lipas.ui.map.views are discarded with #_.
(def ^:private unused-on-purpose
  '#{lipas.ui.sports-sites.football.subs lipas.ui.sports-sites.football.views})

(def ^:private in-base-module
  "What views in several lazily loaded modules share, see the requires of
  lipas.ui.events. Reached only from a lazy module, they'd be missing until
  the user happens to open it."
  '#{lipas.ui.reports.events
     lipas.ui.search.events
     lipas.ui.search.subs
     lipas.ui.sports-sites.activities.subs
     lipas.ui.sports-sites.events
     lipas.ui.sports-sites.subs})

(def ^:private requires
  (delay (into {} (for [{:keys [ns form]} @sources]
                    [ns (filter symbol? (map first (libspecs form)))]))))

(defn- loaded-from [entries]
  (loop [seen #{} [n & more] entries]
    (cond
      (nil? n) seen
      (seen n) (recur seen more)
      :else (recur (conj seen n) (concat (@requires n) more)))))

(deftest shared-namespaces-are-in-the-base-module-test
  (let [loaded (loaded-from '[lipas.ui.core])]
    (doseq [ns in-base-module]
      (is (contains? loaded ns) (str ns " isn't reached from lipas.ui.core")))))

(deftest namespaces-registering-events-are-loaded-test
  (testing "every namespace with re-frame registrations is reached from an
           entry point of the build"
    (let [modules (-> (slurp "shadow-cljs.edn")
                      (->> (edn/read-string {:default (fn [_ v] v)}))
                      (get-in [:builds :app :modules]))
          entries (for [{:keys [entries init-fn]} (vals modules)
                        entry (cond-> (vec entries) init-fn (conj (symbol (namespace init-fn))))]
                    entry)
          loaded (loaded-from entries)]
      (is (seq entries))
      (doseq [{:keys [file source ns]} @sources
              :when (and (re-find #"(?m)^\(rf/reg-" source)
                         (not (unused-on-purpose ns)))]
        (is (contains? loaded ns) (str file " is never loaded"))))))
