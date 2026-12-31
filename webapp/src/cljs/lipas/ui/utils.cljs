(ns lipas.ui.utils
  (:require [cemerick.url :as url] ;;[clojure.data :as data]
            [clojure.reader :refer [read-string]]
            [clojure.string :as str]
            [goog.crypt.base64 :as b64]
            [goog.date :as gdate]
            [goog.labs.userAgent.browser :as gbrowser]
            [lipas.hosts :as hosts]
            [lipas.schema.sports-sites :as sports-site-schema]
            [lipas.ui.sports-sites.save :as save]
            [lipas.utils :as utils]
            [malli.core :as m]
            [re-frame.core :as rf]))

(def <== (comp deref rf/subscribe))
(def ==> rf/dispatch)

;; Moved to lipas.ui.sports-sites.save (.cljc), where the backend tests
;; can load them. Aliased here for existing callers.
(def set-field save/set-field)
(def ensure-fids save/ensure-fids)
(def clean save/clean)
(def make-revision save/make-revision)
(def make-editable save/make-editable)
(def backup->editable save/backup->editable)
(def make-saveable save/make-saveable)

(defn next-id [_db _path]
  (gensym))

(defn save-entity [db path entity]
  (let [id (or (:id entity) (next-id db path))]
    (assoc-in db (conj path id) (assoc entity :id id))))

(def index-by utils/index-by)

(defn localize-field [tr k prefix m]
  (if (k m)
    (update m k #(tr (keyword prefix %)))
    m))

(defn resolve-year [timestamp]
  (read-string (reduce str (take 4 (str timestamp)))))

(def this-year (.getFullYear (js/Date.)))

(defn this-year? [x]
  (= (str x) (str this-year)))

(defn timestamp []
  (.toISOString (js/Date.)))

(defn ->begin-of-year [year]
  (str year "-01-01T00:00:00.000Z"))

(defn ->end-of-year [year]
  (str year "-12-31T23:59:59.999Z"))

(def reverse-cmp utils/reverse-cmp)

(defn latest-by-year [history]
  (let [by-year (group-by resolve-year (keys history))]
    (reduce-kv (fn [res k v]
                 (assoc res k (first (sort reverse-cmp v))))
               {}
               by-year)))

(defn- data-exists? [year history]
  (some (complement nil?)
        (vals (select-keys (get history year)
                           [:electricity-mwh
                            :heat-mwh
                            :water-m3
                            :cold-mwh]))))

(defn make-energy-consumption-year-list
  "Highlights years where there exists any energy consumption data."
  [history]
  (let [history (index-by :year history)]
    (for [y    (range 2000 (inc this-year))
          :let [data-exists? (data-exists? y history)]]
      {:label (if data-exists?
                (str y " " "✓")
                (str y))
       :value y})))

(defn some-energy-data-exists? [{:keys [energy-consumption
                                        energy-consumption-monthly]}]
  (or (:electricity-mwh energy-consumption)
      (:heat-mwh energy-consumption)
      (:water-m3 energy-consumption)
      (:cold-mwh energy-consumption)
      (not-empty (vals energy-consumption-monthly))))

(defn energy-consumption-history [{:keys [history]}]
  (let [by-year (latest-by-year history)
        entries (select-keys history (vals by-year))]
    (->> entries
         vals
         (filter some-energy-data-exists?)
         (map #(assoc (:energy-consumption %)
                      :year (resolve-year (:event-date %)))))))

(defn some-visitor-data-exists? [{:keys [visitors visitors-monthly]}]
  (or (:total-count visitors)
      (:spectators visitors)
      (not-empty (vals visitors-monthly))))

(defn visitors-history [{:keys [history]}]
  (let [by-year (latest-by-year history)
        entries (select-keys history (vals by-year))]
    (->> entries
         vals
         (filter some-visitor-data-exists?)
         (map #(assoc (:visitors %)
                      :year (resolve-year (:event-date %)))))))

(defn find-revision [{:keys [history]} year]
  (let [latest-by-year (latest-by-year history)
        timestamp      (get latest-by-year year)]
    (get history timestamp)))

(defn latest-edit [edits]
  (let [latest (first (sort reverse-cmp (keys edits)))]
    (get edits latest)))

(defn- make-comparable [rev]
  (-> rev
      (dissoc :event-date)
      clean))

(defn different? [rev1 rev2]
  (let [rev1 (make-comparable rev1)
        rev2 (make-comparable rev2)]
    ;; (prn (data/diff rev1 rev2))
    (not= rev1 rev2)))

(defn latest? [rev history]
  (let [event-date  (:event-date rev)
        event-dates (conj (keys history) event-date)]
    (= event-date (first (sort reverse-cmp event-dates)))))

(defn ->basic-auth
  "Creates base64 encoded Authorization header value"
  [{:keys [username password]}]
  (str "Basic " (b64/encodeString (str username ":" password))))

(comment
  (->basic-auth {:username "kissa" :password "koira"}))

(defn decode-jwt-payload [s]
  (-> s
      (str/split #"\.")
      second
      (b64/decodeString true)
      js/JSON.parse
      (js->clj :keywordize-keys true)))

(defn jwt-expired?
  "`s` is a jwt-token as string"
  [s]
  (let [now (-> (js/Date.) .getTime (/ 1000))
        exp (-> s decode-jwt-payload :exp)]
    (> now exp)))

(defn join-pretty [coll]
  (str/join ", " coll))

;; TODO used only in legacy energy consumption view
;; Should be removed
(defn valid? [sports-site]
  (m/validate sports-site-schema/sports-site sports-site))

(defn mobile? [width]
  (case width
    ("xs" "sm") true
    false))

(defn base-url []
  (let [m (-> js/window .-location .-href url/url)
        {:keys [protocol host port]} m]
    (str protocol "://"
         host
         (when-not (#{80 443 -1 nil ""} port) (str ":" port)))))

(defn domain []
  (-> js/window .-location .-href url/url :host))

(defn current-path []
  (let [url (-> js/window .-location .-href url/url)]
    (if-let [anchor (:anchor url)]
      (str "/#" anchor)
      (:path url))))

(defn parse-token [s]
  (-> s
      url/url
      :query
      (get "token")))

(defn prod?
  "True when the app runs under a production host name. Exact match, see
  `lipas.hosts/production-hosts`."
  []
  (hosts/production-host? (.. js/window -location -hostname)))

(defn year-labels-map [start end]
  (->> (range start (inc end))
       (map (juxt identity str))
       (into {})))

(defn truncate-size-category [s]
  (when (string? s)
    (-> s
        (str/split #"(<|>)")
        first
        (str/trim))))

(defn ->excel-row [headers m]
  (reduce
    (fn [res [k _]]
      (let [v (get m k)]
        (conj res {:value v
                   :type  (if (number? v)
                            "number"
                            "string")})))
    [] headers))

(defn ->excel-data [headers coll]
  (let [header-row (->excel-row headers (into {} headers))]
    (into [header-row]
          (mapv (partial ->excel-row headers) coll))))

(comment
  (->excel-data [[:kissa "Kissa"] [:kana "Kana"]]
                [{:kissa "koira" :kana 12}])
  (->excel-row [[:kissa "Kissa"] [:kana "Kana"]]
               (into {} [[:kissa "Kissa"] [:kana "Kana"]])))

(defn ie? []
  (gbrowser/isIE))

(defn add-to-db
  [db {:keys [lipas-id event-date] :as rev}]
  (let [new-db (assoc-in db [:sports-sites lipas-id :history event-date] rev)]
    (if (latest? rev (get-in db [:sports-sites lipas-id :history]))
      (assoc-in new-db [:sports-sites lipas-id :latest] event-date)
      new-db)))

(defn ->feature
  [{:keys [lipas-id name type] :as site}]
  (let [type-code (-> type :type-code)]
    (-> site
        :location
        :geometries
        (update-in [:features]
                   #(map-indexed (fn [_idx f]
                                   (-> f
                                       (assoc-in [:id] (or (:id f) (str (random-uuid))))
                                       (assoc-in [:properties :name] name)
                                       (assoc-in [:properties :lipas-id] lipas-id)
                                       (assoc-in [:properties :type-code] type-code)))
                                 %)))))

(defn iso-date-time-string?
  [s]
  (not (js/isNaN (.getTime (js/Date. s)))))

(defn ->short-date [s]
  (-> s (str/split #"T") first))

(defn ->human-date [s]
  (-> s
      (str/split #"T")
      first
      (str/split "-")
      reverse
      (->> (str/join "."))))

(defn ->human-date-time-at-user-tz [s]
  (when (iso-date-time-string? s)
    (let [gd (gdate/DateTime.fromIsoString s)]
      (str (->human-date (.toIsoString gd true))
           " "
           (.toIsoTimeString gd)))))

(defn navigate!
  ([path]
   (navigate! path :comeback? false))
  ([path & {:keys [comeback?]}]
   (when comeback?
     (==> [:lipas.ui.login.events/set-comeback-path (current-path)]))
   (==> [:lipas.ui.events/navigate path])))

(def check-mark "✓")

(defn link? [x]
  (and (string? x)
       (or
         (str/starts-with? x "http")
         (str/starts-with? x "www"))))

(defn link-strict? [x]
  (and (string? x) (str/starts-with? x "http")))

(defn truncate [s]
  (if (> (count s) 30)
    (str (subs s 0 27) "...")
    s))

(defn display-value [v & {:keys [empty links?]
                          :or   {empty  ""
                                 links? true}}]
  (cond
    (link? v)  (if links? [:a {:href v} (truncate v)] v)
    (coll? v)  (if (empty? v) empty (str/join ", " v))
    (true? v)  check-mark
    (false? v) empty
    (nil? v)   empty
    :else      v))

(defn ->mailto [{:keys [email subject body]}]
  (str "mailto:" email "?" (url/map->query {:subject subject :body body})))

(defn days-from-today
  "The user's local date `n` days from today, as \"yyyy-mm-dd\"."
  [n]
  (let [d   (js/Date.)
        _   (.setDate d (+ (.getDate d) n))
        pad #(.padStart (str %) 2 "0")]
    (str (.getFullYear d) "-" (pad (inc (.getMonth d))) "-" (pad (.getDate d)))))

(defn round-safe
  ([x]
   (round-safe x 2))
  ([x precision]
   (when (number? x)
     (.toFixed x precision))))

(defn vec-remove
  "Remove item at index idx from vector v."
  [v idx]
  (into (subvec v 0 idx) (subvec v (inc idx))))
