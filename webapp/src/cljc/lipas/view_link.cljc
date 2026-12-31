(ns lipas.view-link
  "Links that open the map with a chosen location and search, e.g. the
  beaches of Jyväskylä:

    /liikuntapaikat?types=sub-3200&cities=179&lat=62.24147&lon=25.74727&zoom=9

  The links are put on web sites and sent to people, so ones made today have
  to work for years: parameters may be added, but not renamed or given
  another meaning. All of them are optional, and unknown ones and unknown
  values are ignored. What a link leaves out is as LIPAS has it by default,
  which `->params` counts on: it only tells what differs.

    lat, lon      the middle of the visible part of the map, in WGS84 degrees
    zoom          0–15, may have decimals; 10 when there's only lat and lon.
                  Without lat and lon the map shows what the search finds.
    q             search word
    types         type codes, `main-<code>` and `sub-<code>` for all the
                  types of a main or sub category
    cities        municipality codes, `province-<id>` for all of a province's
    statuses      `active,planned` etc., `all` for all the user may choose.
                  By default those shown to the user when nothing is chosen,
                  which are more for a logged in user than for others.
    admins        keys of lipas.data.admins
    owners        keys of lipas.data.owners
    year-min,     construction year
    year-max
    map-area      `true` to search only from the area visible on the map
    prop.<key>    a property in lipas.data.prop-types: `true` or `false`,
                  `10..20`, `10..` or `..20`, options `asphalt,grass`, or a
                  text to look for, by the property's data type
    view          `table` for the table of results
    basemap       `maastokartta` or `ortokuva`

  Many values of one parameter are separated by commas. A category or
  province stands for the types or municipalities it has when the link is
  opened. The code of a type or municipality that's no longer in use is still
  understood: without it, a link to a municipality merged into another would
  show the whole country.

  A `view` is a map of `:center` ({:lat .. :lon ..}), `:zoom`, `:string`,
  `:filters` (as in the app db's `[:search :filters]`), `:results-view` and
  `:basemap`. The filter for the sites the user may edit isn't in links: it
  means other sites to others. Neither is the one for the types of LOIs, which
  most users don't see: a link is to a search of sports sites."
  (:require [clojure.string :as str]
            [lipas.data.admins :as admins]
            [lipas.data.cities :as cities]
            [lipas.data.owners :as owners]
            [lipas.data.prop-types :as prop-types]
            [lipas.data.types :as types])
  #?(:clj (:import [java.net URLEncoder])))

(def max-zoom 15)
(def default-zoom 10)
(def max-text-length 200)

;;; Values ;;;

(defn- clean-text
  "Without control characters, and without the halves of characters outside
  the BMP, which on their own can't be in a URL."
  [s]
  (when (string? s)
    (let [ok? (fn [c]
                (let [n #?(:clj (int c) :cljs (.charCodeAt c 0))]
                  (not (or (< n 32) (<= 127 n 159) (<= 0xD800 n 0xDFFF)))))
          s (str/trim (apply str (filter ok? s)))]
      (not-empty (str/trim (subs s 0 (min max-text-length (count s))))))))

(defn- parse-number [s]
  (when (and (string? s) (re-matches #"-?\d{1,12}(\.\d{1,15})?" s))
    (if (str/includes? s ".")
      (parse-double s)
      (parse-long s))))

(defn- number->str
  "Nil if it couldn't be read back, e.g. 1e21 or a number being typed."
  [n]
  (when (number? n)
    (let [s (str n)]
      (when (parse-number s) s))))

(defn- round [n decimals]
  (let [f (reduce * (repeat decimals 10))]
    (/ (Math/round (* 1.0 n f)) (double f))))

(defn- parse-between [s low high]
  (when-let [n (parse-number s)]
    (when (<= low n high) n)))

(defn- split [s]
  (when (string? s)
    (into [] (comp (map str/trim) (remove empty?)) (str/split s #","))))

(defn- join [xs]
  (not-empty (str/join "," xs)))

;;; Types and municipalities ;;;

(def ^:private type-groups
  "From the largest: the prefix and the codes of its groups."
  [["main-" (update-vals types/by-main-category #(set (map :type-code %)))]
   ["sub-" (update-vals types/by-sub-category #(set (map :type-code %)))]])

(def ^:private city-groups
  [["province-" (update-vals cities/by-province-id #(set (map :city-code %)))]])

(defn- codes->str
  "Whole groups of `groups` by their name, as a category of types may well
  be dozens of codes, and the rest as such. `known?` tells valid codes."
  [groups known? codes]
  (loop [[[prefix id codes'] & more] (for [[prefix codes-by-id] groups
                                           [id codes'] (sort-by key codes-by-id)
                                           ;; Two codes are as short as such
                                           :when (< 2 (count codes'))]
                                       [prefix id codes'])
         left (set (filter known? codes))
         names []]
    (cond
      (nil? prefix)        (join (into names (sort left)))
      (every? left codes') (recur more (reduce disj left codes') (conj names (str prefix id)))
      :else                (recur more left names))))

(defn- str->codes [groups known? s]
  (let [codes-by-name (into {} (for [[prefix codes-by-id] groups
                                     [id codes] codes-by-id]
                                 [(str prefix id) codes]))]
    (not-empty (into #{}
                     (mapcat (fn [s]
                               (or (codes-by-name s)
                                   (filter known? [(parse-number s)]))))
                     (split s)))))

;;; Filters ;;;

(defn- keys->str [known? ks]
  (join (sort (filter known? (set ks)))))

(defn- str->keys [known? s]
  (not-empty (into #{} (filter known?) (split s))))

(defn- code-filter
  "`known` are the codes that are or have been in use."
  [groups known]
  {:->str #(codes->str groups known %)
   :<-str #(str->codes groups known %)})

(defn- key-filter [by-key]
  {:->str #(keys->str by-key %)
   :<-str #(str->keys by-key %)})

(def ^:private year-filter
  {:->str #(when (and (int? %) (<= 0 % 9999)) (str %))
   :<-str #(when (and % (re-matches #"\d{1,4}" %)) (parse-long %))})

(def ^:private simple-filters
  "Filters that don't depend on others or on the user: the parameter, the
  key in `:filters`, and conversions which give nil for nothing valid."
  [["types" :type-codes (code-filter type-groups (set (keys types/all)))]
   ["cities" :city-codes (code-filter city-groups (set (map :city-code cities/all)))]
   ["geometry-types" :geometry-types (key-filter #{"Point" "LineString" "Polygon"})]
   ["admins" :admins (key-filter admins/all)]
   ["owners" :owners (key-filter owners/all)]
   ["year-min" :construction-year-min year-filter]
   ["year-max" :construction-year-max year-filter]
   ["map-area" :bounding-box? {:->str #(when (true? %) "true")
                               :<-str #(when (= "true" %) true)}]])

(defn- statuses->str [statuses {:keys [visible-statuses default-statuses]}]
  (cond
    (empty? statuses)                   "all"
    (= (set statuses) default-statuses) nil
    :else                               (keys->str visible-statuses statuses)))

(defn- str->statuses [s {:keys [visible-statuses]}]
  (if (= "all" s)
    visible-statuses
    (str->keys visible-statuses s)))

(defn- prop-filter->str [{:keys [data-type opts]} {:keys [min max value values text]}]
  (case data-type
    "numeric"            (let [low (number->str min)
                               high (number->str max)]
                           (when (or low high)
                             (str low ".." high)))
    "boolean"            (when (boolean? value) (str value))
    "string"             (clean-text text)
    ("enum" "enum-coll") (keys->str opts values)
    nil))

(defn- str->prop-filter [{:keys [data-type opts]} s]
  (case data-type
    "numeric"            (when-let [i (str/index-of s "..")]
                           (let [low (parse-number (subs s 0 i))
                                 high (parse-number (subs s (+ i 2)))]
                             (when (or low high)
                               (cond-> {:type :range}
                                 low  (assoc :min low)
                                 high (assoc :max high)))))
    "boolean"            (case s
                           "true"  {:type :boolean :value true}
                           "false" {:type :boolean :value false}
                           nil)
    "string"             (when-let [text (clean-text s)]
                           {:type :string :text text})
    ("enum" "enum-coll") (when-let [ks (str->keys opts s)]
                           {:type :enum :values (vec (sort ks))})
    nil))

(def ^:private prop-prefix "prop.")

(defn- filters->params [filters opts]
  (concat
    (for [[param k {:keys [->str]}] simple-filters]
      [param (some-> (get filters k) ->str)])
    [["statuses" (statuses->str (:statuses filters) opts)]]
    (for [[k prop-filter] (sort-by key (:properties-filters filters))]
      [(str prop-prefix (name k)) (prop-filter->str (prop-types/all k) prop-filter)])))

(defn- params->filters [params opts]
  (let [statuses (str->statuses (params "statuses") opts)
        props (into {}
                    (for [[param s] params
                          :when (str/starts-with? param prop-prefix)
                          :let [k (keyword (subs param (count prop-prefix)))
                                prop-filter (some-> (prop-types/all k) (str->prop-filter s))]
                          :when prop-filter]
                      [k prop-filter]))]
    (cond-> (into {}
                  (for [[param k {:keys [<-str]}] simple-filters
                        :let [v (some-> (params param) <-str)]
                        :when (some? v)]
                    [k v]))
      (seq statuses) (assoc :statuses statuses)
      (seq props)    (assoc :properties-filters props))))

;;; Views ;;;

(defn ->params
  "`view` as pairs of parameter and value, both strings, for `->query`.
  The place is last: programs that make links of addresses in a text leave
  out punctuation at the end, such as that of `prop.area-m2=100..`

  `opts`:
  `:visible-statuses` the statuses the user may search by
  `:default-statuses` the ones they have when none are chosen"
  [{:keys [center zoom string filters results-view basemap]} opts]
  (let [{:keys [lat lon]} center]
    (filterv second
             (concat
               [["q" (clean-text string)]]
               (filters->params filters opts)
               [["view" (when (= :table results-view) "table")]
                ["basemap" (#{"maastokartta" "ortokuva"} (some-> basemap name))]]
               (when (and lat lon)
                 [["lat" (str (round lat 5))]
                  ["lon" (str (round lon 5))]
                  ["zoom" (some-> zoom (round 2) str (str/replace #"\.0$" ""))]])))))

(defn <-params
  "The view of `params`, a map of a URL's query parameters, or nil when it
  has none. `params` may be anything that somebody has written: the view has
  only valid values. `opts` as in `->params`, those of the user the view is
  for."
  [params opts]
  (let [params (into {}
                     (keep (fn [[k v]]
                             ;; A vector when it's many times in the URL
                             (let [v (if (sequential? v) (first v) v)]
                               ;; Not `name`: k may have a slash
                               (when (string? v) [(subs (str k) 1) v]))))
                     params)
        ;; Wider than the map, which keeps its center within its own bounds
        lat (parse-between (params "lat") 50 80)
        lon (parse-between (params "lon") -20 75)
        zoom (parse-number (params "zoom"))
        string (clean-text (params "q"))
        filters (params->filters params opts)
        basemap (#{"maastokartta" "ortokuva"} (params "basemap"))]
    (not-empty
      (cond-> {}
        (and lat lon)                (assoc :center {:lat lat :lon lon}
                                            :zoom (-> (or zoom default-zoom) (max 0) (min max-zoom)))
        string                       (assoc :string string)
        (seq filters)                (assoc :filters filters)
        (= "table" (params "view"))  (assoc :results-view :table)
        basemap                      (assoc :basemap (keyword basemap))))))

(defn- url-encode
  "Commas stay as they are: they are allowed in a query, and make long lists
  shorter and readable. Parentheses and such are encoded, as they'd get mixed
  up with those of the text a link is in."
  [s]
  (-> #?(:clj (-> (URLEncoder/encode ^String s "UTF-8")
                  (str/replace "+" "%20")
                  (str/replace "%7E" "~"))
         :cljs (-> (js/encodeURIComponent s)
                   (str/replace "!" "%21")
                   (str/replace "'" "%27")
                   (str/replace "(" "%28")
                   (str/replace ")" "%29")))
      (str/replace "%2C" ",")))

(defn ->query [params]
  (str/join "&" (for [[k v] params]
                  (str (url-encode k) "=" (url-encode v)))))
