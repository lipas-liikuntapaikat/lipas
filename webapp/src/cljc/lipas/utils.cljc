(ns lipas.utils
  (:require
    [camel-snake-kebab.core :as csk]
    [camel-snake-kebab.extras :as csk-extras]
    [clojure.string :as str]
    [clojure.walk :as walk]
    [malli.core :as m]
    #?(:cljs [cljs.reader :refer [read-string]])
    #?(:cljs [goog.string :as gstring])
    #?(:cljs [goog.string.format])))

(defn ->sortable-name [s]
  (if (nil? s)
    ""
    (-> s
        (str/lower-case)
        (str/replace #"(\"|\(|\))" ""))))

;; Values users type into a mandatory free-text field they have nothing to put
;; in: "-", "--", ".", "-,-". Deliberately conservative — only punctuation and
;; whitespace, so "x" or "Ei" (which might be real content) are left alone.
(def ^:private placeholder-text-re
  #"[\s\-\u2010-\u2015._,;:/\\?!*+#\"'()\[\]<>|~^`&%$@]+")

(defn ->sortable-text
  "Sort key for a user-entered free-text field: the value trimmed, or nil when
  it carries nothing sortable — blank, or punctuation-only placeholder text.

  Sorting on the raw value puts those rows at the top in ascending order, where
  they read as a block of empty cells above the real data, while rows that
  simply have no value at all sort to the bottom. Returning nil here leaves the
  field out of the indexed document, so both kinds of empty end up in the same
  place. The stored document is untouched — `-` is a legal address and stays
  one; this only decides where the row sorts."
  [s]
  (when (string? s)
    (let [t (str/trim s)]
      (when-not (or (str/blank? t)
                    (re-matches placeholder-text-re t))
        t))))

(defn ->slug
  "URL-friendly slug from a title: lowercase, ä/å→a ö→o, whitespace→-,
   other non-alphanumerics dropped. Returns \"\" for blank input."
  [s]
  (-> (or s "")
      (str/lower-case)
      (str/replace #"[äå]" "a")
      (str/replace #"ö" "o")
      (str/replace #"[^a-z0-9\s-]" "")
      (str/trim)
      (str/replace #"\s+" "-")
      (str/replace #"-+" "-")))

(defn index-by
  ([idx-fn coll]
   (index-by idx-fn identity coll))
  ([idx-fn value-fn coll]
   (into {} (map (juxt idx-fn value-fn)) coll)))

(defn- gensym-number [sym]
  (parse-long (re-find #"\d+$" (name sym))))

(defn index-in-order
  "Indexes the maps of `coll` by a new `:id` symbol, in a map that keeps
  their order. A map added with a later `(gensym)` as its id comes last. An
  ordinary map loses the order once it has more than 8 entries."
  [coll]
  (into (sorted-map-by #(compare (gensym-number %1) (gensym-number %2)))
        (map (fn [m] (let [id (gensym)] [id (assoc m :id id)])))
        coll))

(def this-year #?(:cljs (.getFullYear (js/Date.))
                  :clj  (.getYear (java.time.LocalDate/now))))

(defn this-year? [x]
  (= (str x) (str this-year)))

(defn timestamp
  "Returns current timestamp in \"2018-07-11T09:38:06.370Z\" format.
  Always UTC."
  []
  #?(:cljs (.toISOString (js/Date.))
     :clj  (.toString (java.time.Instant/now))))

(defn ->ISO-timestamp
  "Converts timestamps from old LIPAS to ISO string format.
  Example: '2018-12-01 00:00:00.000' => '2018-12-01T00:00:00.000Z'
  "
  [s]
  (when (not-empty s)
    (-> (take 23 s) str/join (str/replace " " "T") (str "Z"))))

(defn ->old-lipas-timestamp
  "Converts timestamps from ISO string format to old LIPAS format.
  Example: '2018-12-01T00:00:00.000Z' => '2018-12-01 00:00:00.000'"
  [s]
  (when (not-empty s)
    (-> s (subs 0 23) (str/replace "T" " "))))

(defn zero-left-pad
  [s len]
  (let [format-fn #?(:clj format
                     :cljs gstring/format)]
    (format-fn (str "%0" len "d") s)))

(defn remove-nils [m]
  (into {} (remove (comp nil? second) m)))

(defn clean
  "Removes nil values and empty {} entries recursively from maps."
  [m]
  (walk/postwalk
    (fn [x]
      (cond
        (map? x) (not-empty (into {} (filter (comp some? val)) x))
        :else x))
    m))

(defn ->number [s]
  (try
    (let [x (read-string s)]
      (when (number? x) x))
    #?(:cljs (catch :default _ex
               nil)
       :clj  (catch Exception _ex
               nil))))

(defn ->int [x]
  (cond
    (number? x) (int x)
    (string? x) (when-let [num (->number x)]
                  (int num))))

(defn ->uuid [s]
  #?(:clj (java.util.UUID/fromString s)
     :cljs (uuid s)))

(defn ->uuid-safe [x]
  (cond
    (uuid? x)   x
    (string? x) (try (->uuid x) #?(:cljs (catch :default _ex
                                           nil)
                                   :clj  (catch Exception _e
                                           nil)))
    :else nil))

(defn ->bool [x]
  #?(:clj (java.lang.Boolean/parseBoolean (str x))
     :cljs (= "true" (-> x str str/lower-case))))

(defn gen-uuid []
  #?(:clj (java.util.UUID/randomUUID)
     :cljs (random-uuid)))

;;; Simple statistics ;;;

;; https://github.com/clojure-cookbook/clojure-cookbook

(defn mean [coll]
  (let [sum (apply + coll)
        count (count coll)]
    (if (pos? count)
      (/ sum count)
      0)))

(defn median [coll]
  (when-not (empty? coll)
    (let [sorted (sort coll)
          cnt (count sorted)
          halfway (quot cnt 2)]
      (if (odd? cnt)
        (nth sorted halfway) ; (1)
        (let [bottom (dec halfway)
              bottom-val (nth sorted bottom)
              top-val (nth sorted halfway)]
          (mean [bottom-val top-val]))))))

(defn mode [coll]
  (when-not (empty? coll)
    (let [freqs (frequencies coll)
          occurrences (group-by val freqs)
          modes (last (sort occurrences))
          modes (->> modes
                     val
                     (map key))]
      modes)))

(defn simple-stats [coll]
  {:count  (count coll)
   :sum    (reduce + coll)
   :mean   (double (mean coll))
   :median (median coll)
   :mode   (mode coll)})

(defn validate-noisy [schema data]
  (when-not (m/validate schema data)
    (println (m/explain schema data)))
  (m/validate schema data))

(defn all-valid? [schema data]
  (every? true? (map (partial validate-noisy schema) data)))

;; From Stackoverflow https://bit.ly/2wslBqY
(defn deep-merge [a b]
  (merge-with
    (fn [x y]
      (cond (map? y)    (deep-merge x y)
            (vector? y) (concat x y)
            :else       y))
    a b))

(defn csv-data->maps [csv-data]
  (map zipmap
       (->> (first csv-data) ;; First row is the header
            repeat)
       (rest csv-data)))

(defn +safe [& args]
  (when-let [valid-args (not-empty (filter number? args))]
    (apply + valid-args)))

(defn get-in-path [m s]
  (let [ks (map keyword (str/split s #"\."))]
    (get-in m ks)))

(defn join [coll]
  (str/join "," coll))

(def content-type
  {:xlsx "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
   :csv  "text/csv"
   :json "application/json"})

(defn ->kebab-case-keywords [m]
  (csk-extras/transform-keys csk/->kebab-case m))

(defn ->camel-case-keywords [m]
  (csk-extras/transform-keys csk/->camelCase m))

(defn ->snake-case-keywords [m]
  (csk-extras/transform-keys csk/->snake_case m))

(def trim (fnil str/trim ""))
(def sreplace (fnil str/replace ""))

 ;; (prn {:ts1     ts1 :ts2 ts2
 ;;       :update? (> (compare ts1 ts2) 0)})
(defn filter-newer [m1 ts-fn1 m2 ts-fn2]
  (select-keys m1 (filter (fn [k]
                            (let [ts1 (-> k m1 ts-fn1)
                                  ts2 (-> k m2 ts-fn2)]
                              (> (compare ts1 ts2) 0)))
                          (keys m1))))

(defn mapv-indexed [& args]
  (into [] (apply map-indexed args)))

(defn reverse-cmp [a b]
  (compare b a))

(defn make-field-sorter
  "Builds a sort-key fn that orders map entries by the position of their
  key in `ks`. Intended to be used with `reverse-cmp`:

    (sort-by (make-field-sorter [:a :b]) reverse-cmp {:b 2 :a 1})

  Keys missing from `ks` sort last."
  [ks]
  (let [lookup (->> ks (reverse) (map-indexed (fn [idx k] [k idx])) (into {}))]
    (fn [[k _]]
      (get lookup k -1))))

(defn str-matches? [s x]
  (-> x str str/lower-case (str/includes? s)))

(defn ->prefix-map [m prefix]
  (reduce
    (fn [res [k v]]
      (assoc res (keyword (str prefix (name k))) v))
    {}
    m))

(defn regenerate-route-ids
  "Regenerates :id for all routes in activities map.
  Used when copying/duplicating sports sites to ensure unique route IDs."
  [activities]
  (when activities
    (reduce-kv
      (fn [acc activity-k activity-v]
        (if-let [routes (:routes activity-v)]
          (assoc-in acc [activity-k :routes]
                    (mapv #(assoc % :id (str (gen-uuid))) routes))
          (assoc acc activity-k activity-v)))
      {}
      activities)))

(defn localized
  "Pick `locale` from a localized {:fi ... :se ... :en ...} map, falling
   back fi → en → se when the requested language is missing or blank."
  [locale m]
  (when m
    (or (not-empty (get m locale))
        (not-empty (:fi m))
        (not-empty (:en m))
        (not-empty (:se m)))))

(defn display-name
  "Sports site name in `locale`, falling back to the mandatory Finnish
  `:name` when a localized name doesn't exist. Unlike `localized` this
  never falls back to another translation."
  [site locale]
  (or (not-empty (get-in site [:name-localized locale]))
      (:name site)))

(defn- letter? [c]
  (let [s (str c)]
    (not= (str/upper-case s) (str/lower-case s))))

(defn- name-part?
  "Letters, optionally joined by single hyphens (`anna-liisa`)."
  [s]
  (every? #(and (seq %) (every? letter? %)) (str/split s #"-" -1)))

(defn- capitalize-name [s]
  (->> (str/split s #"-")
       (map str/capitalize)
       (str/join "-")))

(defn guess-names-from-email
  "Guess `{:firstname .. :lastname ..}` from a `firstname.lastname@domain`
  address, or nil when the local part doesn't have that shape. Both or
  neither: a one-word local part (`pekka@`, `kirjaamo@`, `mvirtanen@`) is
  more often a shared mailbox or a mangled name than a first name, so it's
  not guessed. Trailing digits are dropped (`matti.virtanen2`) and middle
  parts ignored (`matti.j.virtanen`); the first and last parts must each be
  at least two letters."
  [email]
  (when (string? email)
    (let [local (-> email (str/split #"@") first str/lower-case
                    (str/replace #"\d+$" ""))
          parts (str/split local #"\." -1)]
      (when (and (<= 2 (count parts))
                 (every? name-part? parts))
        (let [first-name (first parts)
              last-name  (last parts)]
          (when (and (<= 2 (count first-name))
                     (<= 2 (count last-name)))
            {:firstname (capitalize-name first-name)
             :lastname  (capitalize-name last-name)}))))))
