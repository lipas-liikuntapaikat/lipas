(ns lipas.view-link-test
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.data.admins :as admins]
            [lipas.data.cities :as cities]
            [lipas.data.owners :as owners]
            [lipas.data.prop-types :as prop-types]
            [lipas.data.status :as status]
            [lipas.data.types :as types]
            [lipas.view-link :as sut]
            [ring.util.codec :as codec]))

(def visitor
  {:visible-statuses (disj (set (keys status/statuses)) "incorrect-data")
   :default-statuses #{"active" "out-of-service-temporarily"}})

(def admin
  {:visible-statuses (set (keys status/statuses))
   :default-statuses #{"active" "out-of-service-temporarily" "planned"}})

(defn- params
  "The app db always has statuses, the default ones to begin with"
  [view opts]
  (sut/->params (update view :filters #(merge {:statuses (:default-statuses opts)} %)) opts))

(defn query [view opts]
  (sut/->query (params view opts)))

(defn parse
  "As the frontend router does"
  [query]
  (let [decoded (codec/form-decode query)]
    (if (map? decoded) (update-keys decoded keyword) {})))

(defn open [query opts]
  (sut/<-params (parse query) opts))

;;; Generated views ;;;

(defn- group-of [k coll by-key]
  (gen/fmap (fn [g] (set (map k g))) (gen/elements (vals (group-by by-key coll)))))

(defn- codes-gen [k coll by-key]
  (gen/such-that
    not-empty
    (gen/fmap (partial apply set/union)
              (gen/tuple (gen/fmap set (gen/vector (gen/elements (map k coll)) 0 40))
                         (gen/one-of [(gen/return #{}) (group-of k coll by-key)])))))

(defn- keys-gen [m]
  (gen/not-empty (gen/set (gen/elements (keys m)))))

(def text-gen
  (gen/such-that not-empty
                 (gen/fmap #(str/trim (apply str %))
                           (gen/vector (gen/one-of [gen/char-alphanumeric
                                                    (gen/elements "åäöÅÄÖšž &=?#%+,;:/\"'<>-.")])
                                       1 50))
                 100))

(def number-gen
  (gen/one-of [(gen/choose 0 100000)
               (gen/fmap #(/ % 100.0) (gen/choose 1 100000))]))

(defn- prop-filter-gen [{:keys [data-type opts]}]
  (case data-type
    "numeric" (gen/let [low number-gen
                        high number-gen
                        parts (gen/elements [[:min] [:max] [:min :max]])]
                (into {:type :range} (select-keys {:min low :max high} parts)))
    "boolean" (gen/hash-map :type (gen/return :boolean) :value gen/boolean)
    "string" (gen/hash-map :type (gen/return :string) :text text-gen)
    ("enum" "enum-coll") (gen/hash-map :type (gen/return :enum)
                                       :values (gen/fmap (comp vec sort) (keys-gen opts)))))

(def prop-filters-gen
  (gen/let [ks (gen/not-empty (gen/set (gen/elements (keys prop-types/all)) {:max-elements 5}))
            vs (apply gen/tuple (map (comp prop-filter-gen prop-types/all) ks))]
    (zipmap ks vs)))

(defn- some-of
  "Maps with any of the keys of `m`"
  [m]
  (gen/let [ks (gen/set (gen/elements (keys m)))]
    (apply gen/hash-map (mapcat #(find m %) ks))))

(defn filters-gen [{:keys [visible-statuses default-statuses]}]
  (some-of {:type-codes (codes-gen :type-code (vals types/active) :main-category)
            :city-codes (codes-gen :city-code cities/active :province-id)
            :admins (keys-gen admins/all)
            :owners (keys-gen owners/all)
            :construction-year-min (gen/choose 1800 2030)
            :construction-year-max (gen/choose 1800 2030)
            :geometry-types (gen/not-empty (gen/set (gen/elements ["Point" "LineString" "Polygon"])))
            :bounding-box? (gen/return true)
            :statuses (gen/such-that #(not= default-statuses %)
                                     (gen/not-empty (gen/set (gen/elements visible-statuses))))
            :properties-filters prop-filters-gen}))

(defn view-gen [opts]
  (gen/let [position (gen/hash-map :center (gen/hash-map
                                             :lat (gen/fmap #(/ % 1e5) (gen/choose 5600000 7600000))
                                             :lon (gen/fmap #(/ % 1e5) (gen/choose 100000 5000000)))
                                   :zoom (gen/fmap #(/ % 100.0) (gen/choose 0 1500)))
            filters (filters-gen opts)
            more (some-of {:string text-gen
                           :results-view (gen/return :table)
                           :basemap (gen/elements [:maastokartta :ortokuva])})]
    (cond-> (merge position more)
      (seq filters) (assoc :filters filters))))

(defn- comparable
  "9 and 9.0 are the same zoom"
  [view]
  (update view :zoom double))

(defspec link-opens-the-same-view 300
  (prop/for-all [view (view-gen visitor)]
                (= (comparable view) (comparable (open (query view visitor) visitor)))))

(defspec link-opens-the-same-view-for-admins 100
  (prop/for-all [view (view-gen admin)]
                (= (comparable view) (comparable (open (query view admin) admin)))))

(defspec link-is-a-valid-url 100
  (prop/for-all [view (view-gen admin)]
                (let [url (java.net.URI. (str "https://lipas.fi/liikuntapaikat?" (query view admin)))]
                  (nil? (.getFragment url)))))

(defspec link-survives-in-a-text 200
  ;; Punctuation at the end isn't taken as a part of the link
  (prop/for-all [view (view-gen admin)]
                (let [q (query view admin)]
                  (and (re-find #"\d$" q)
                       (not (re-find #"[!'()<>\"\s]" q))))))

;;; The format: links made earlier must stay the same and keep working ;;;

(deftest format-test
  (let [view {:center {:lat 62.241470001 :lon 25.7472}
              :zoom 9.0
              :string "uimaranta järvi"
              :filters {:type-codes [3220 3230 3240 3210 3250 1110]
                        :city-codes #{179 992}
                        :statuses ["active"]
                        :admins #{"city-sports" "state"}
                        :owners #{"city"}
                        :construction-year-min 1990
                        :construction-year-max 2020
                        :bounding-box? true
                        :properties-filters
                        {:free-use? {:type :boolean :value true}
                         :area-m2 {:type :range :min 100 :max 2000.5}
                         :route-length-km {:type :range :max 5}
                         :surface-material {:type :enum :values ["sand" "grass"]}
                         :surface-material-info {:type :string :text "tekonurmi, uusi"}}}
              :results-view :table
              :basemap :ortokuva}
        link (str "q=uimaranta%20j%C3%A4rvi"
                  "&types=sub-3200,1110&cities=179,992&admins=city-sports,state&owners=city"
                  "&year-min=1990&year-max=2020&map-area=true&statuses=active"
                  "&prop.area-m2=100..2000.5&prop.free-use%3F=true&prop.route-length-km=..5"
                  "&prop.surface-material=grass,sand"
                  "&prop.surface-material-info=tekonurmi,%20uusi"
                  "&view=table&basemap=ortokuva"
                  "&lat=62.24147&lon=25.7472&zoom=9")]
    (is (= link (query view visitor)))
    (is (= (-> view
               (assoc-in [:center :lat] 62.24147)
               (assoc :zoom 9)
               (update-in [:filters :type-codes] set)
               (update-in [:filters :statuses] set)
               (assoc-in [:filters :properties-filters :surface-material :values] ["grass" "sand"]))
           (open link visitor)))))

(deftest only-what-differs-from-defaults-test
  (let [untouched {:center {:lat 65 :lon 25}
                   :zoom 2
                   :string nil
                   :filters {:statuses (:default-statuses admin)
                             :type-codes #{}
                             :city-codes nil
                             :bounding-box? false
                             :edit-permission? false
                             ;; Added in the UI but not filled in
                             :properties-filters {:toilet? {:type :boolean :value nil}
                                                  :area-m2 {:type :range}
                                                  :surface-material {:type :enum :values []}
                                                  :surface-material-info {:type :string :text ""}}}
                   :results-view :list
                   :basemap :taustakartta}]
    (is (= ["lat" "lon" "zoom"] (map first (params untouched admin))))
    (testing "the default statuses are those of the user"
      (is (= [["statuses" "active,out-of-service-temporarily,planned"]]
             (drop-last 3 (params untouched visitor)))))))

(deftest filters-for-the-sender-only-test
  (is (= "" (query {:filters {:edit-permission? true :some-new-filter #{"x"}}} admin)))
  (is (nil? (open "edit-permission%3F=true&edit-permission=true" admin))))

(deftest statuses-test
  (testing "no statuses means any that the opener may see"
    (doseq [none [nil [] #{}]]
      (is (= "statuses=all" (query {:filters {:statuses none}} admin))))
    (is (= {:filters {:statuses (:visible-statuses visitor)}} (open "statuses=all" visitor)))
    (is (contains? (-> (open "statuses=all" admin) :filters :statuses) "incorrect-data")))
  (testing "a status hidden from the opener is left out"
    (is (= {:filters {:statuses #{"active"}}}
           (open "statuses=active,incorrect-data" visitor)))
    (is (nil? (open "statuses=incorrect-data" visitor)))
    (is (= {:filters {:statuses #{"incorrect-data"}}}
           (open "statuses=incorrect-data" admin)))))

(deftest groups-test
  (let [codes #(-> (open % visitor) :filters :type-codes)]
    (is (= (set (map :type-code (types/by-main-category 1000))) (codes "types=main-1000")))
    (is (= (set (map :type-code (types/by-sub-category 1200))) (codes "types=sub-1200")))
    (is (= #{7000} (codes "types=7000")))
    (testing "a category with one type left out isn't the category"
      (is (= "types=main-2000,sub-1100"
             (query {:filters {:type-codes (concat (codes "types=main-2000") (codes "types=sub-1100"))}}
                    visitor)))
      (is (= "types=3210,3220,3230,3240"
             (query {:filters {:type-codes (disj (codes "types=sub-3200") 3250)}} visitor))))))

(deftest length-test
  (let [length #(count (query {:center {:lat 62.24147 :lon 25.74727}
                               :zoom 9.58
                               :filters %}
                              visitor))
        all-types (keys types/active)
        all-cities (map :city-code cities/active)]
    (testing "everything"
      (is (< (length {:type-codes all-types :city-codes all-cities}) 400)))
    (testing "everything but one of each category and province"
      (is (< (length {:type-codes (mapcat (comp rest #(map :type-code %)) (vals types/by-sub-category))
                      :city-codes (mapcat (comp rest #(map :city-code %)) (vals cities/by-province-id))})
             2000)))
    (testing "150 municipalities from here and there"
      (is (< (length {:city-codes (take-nth 2 all-cities)}) 700)))))

(deftest codes-no-longer-in-use-test
  (testing "a link to a merged municipality doesn't show the whole country"
    (is (= {:city-codes #{4}} (:filters (open "cities=4" visitor)))))
  (testing "nor one of a retired type all the sites"
    (is (= {:type-codes #{205}} (:filters (open "types=205" visitor))))))

(deftest years-test
  (testing "only years that can be read back"
    (is (= "year-min=1990" (query {:filters {:construction-year-min 1990
                                             :construction-year-max 20200}}
                                  visitor)))))

;;; Broken links ;;;

(deftest garbage-test
  (testing "nothing valid"
    (doseq [q ["" "?" "&&&" "foo=bar" "utm_source=x&ohje=haku/rajaus"
               "lat=62.2" "lat=abc&lon=25" "lat=NaN&lon=NaN" "lat=0&lon=0" "lat=91&lon=1e3"
               "lat=62,2&lon=25,7" "zoom=9" "zoom=-1"
               "types=" "types=,,," "types=9999,abc,main-,main-9,sub-x,-1"
               "types=1110;cities=179" "cities=province-99,0,1e3"
               "statuses=ACTIVE,%27%20OR%201=1" "admins=constructor" "owners=__proto__"
               "year-min=abc" "year-max=-5" "year-min=20200"
               "map-area=yes" "view=list" "view=<script>" "basemap=javascript:alert(1)"
               "prop.=1" "prop.nope=1" "prop.toilet%3F=maybe" "prop.area-m2=5" "prop.area-m2=a..b"
               "prop.area-m2=.." "prop.surface-material=lava" "q=" "q=%20%00%0A"]]
      (is (nil? (open q visitor)) q)))
  (testing "the valid rest is used"
    (is (= {:center {:lat 62.2 :lon 25.7}
            :zoom sut/default-zoom
            :filters {:type-codes #{1110}
                      :properties-filters {:area-m2 {:type :range :min 5}}}}
           (open "lat=62.2&lon=25.7&zoom=x&types=1110,9999&cities=9999&prop.area-m2=5..x&x=y"
                 visitor))))
  (testing "zoom stays within the map's"
    (is (= 15 (:zoom (open "lat=62&lon=25&zoom=99" visitor))))
    (is (= 0 (:zoom (open "lat=62&lon=25&zoom=-3" visitor)))))
  (testing "a name with a slash isn't another parameter"
    (is (nil? (open "utm/q=foo" visitor))))
  (testing "a long value isn't slow to read"
    (is (nil? (deref (future (sut/<-params {:prop.area-m2 (str (apply str (repeat 100000 ".")) "\n")} visitor))
                     2000 :too-slow))))
  (testing "a parameter given many times"
    (is (= #{1110} (-> (sut/<-params {:types ["1110" "1120"]} visitor) :filters :type-codes))))
  (testing "text"
    (is (= sut/max-text-length (count (:string (sut/<-params {:q (apply str (repeat 100000 "a"))} visitor)))))
    (is (= "a b" (:string (sut/<-params {:q "\u0000 a\n b\uD83C "} visitor))))))

(defspec any-params-give-a-valid-view 500
  (let [names (into ["lat" "lon" "zoom" "q" "types" "cities" "statuses" "admins" "owners" "year-min"
                     "year-max" "map-area" "view" "basemap" "prop." "prop.x"]
                    (map #(str "prop." (name %)))
                    (keys prop-types/all))]
    (prop/for-all [params (gen/map (gen/fmap keyword (gen/elements names))
                                   (gen/one-of [gen/string gen/string-ascii gen/nat
                                                (gen/return nil) (gen/vector gen/string)
                                                (gen/fmap str gen/small-integer)
                                                (gen/fmap #(str/join ".." %) (gen/vector gen/nat 0 3))
                                                (gen/fmap #(str/join "," %) (gen/vector gen/nat 0 3))]))]
                  (let [view (sut/<-params params visitor)]
        ;; What was understood makes a link of its own
                    (= (some-> view :filters)
                       (some-> view (query visitor) (open visitor) :filters))))))
