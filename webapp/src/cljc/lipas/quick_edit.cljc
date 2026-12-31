(ns lipas.quick-edit
  "Applies the edits made in the search results table (\"quick edit\") to a
  sports site.

  The table's rows are flat, keyed by `data-keys`. `apply-edits` puts them
  back to their places in the site's latest revision."
  (:require [clojure.string :as str]))

(def data-keys
  "The columns of the search results table that can be edited."
  [:name :name-localized.se :name-localized.en :marketing-name :www
   :phone-number :email :owner :admin :type.type-code
   :renovation-years :construction-year :location.address :location.postal-code
   :location.postal-office :location.city.city-code])

(defn- kw->path [kw]
  (-> kw name (str/split #"\.") (->> (mapv keyword))))

(defn- major-renovation? [renovation]
  (= "major-renovation" (:type renovation)))

(defn- shown-renovation-years
  "The years the table shows: `lipas.backend.core/compute-renovation-years`."
  [site]
  (into (set (:renovation-years site))
        (comp (filter major-renovation?) (map :year))
        (:renovations site)))

(defn- set-renovation-years
  "Makes `years` the site's major renovation years. `:renovations` is the
  source of truth, and `:renovation-years` is computed from it. Renovations
  whose year stays are left as they are, with their descriptions."
  [site years]
  (let [years (set years)
        kept (remove #(and (major-renovation? %) (not (years (:year %))))
                     (:renovations site))
        covered (into #{} (comp (filter major-renovation?) (map :year)) kept)
        added (for [year years
                    :when (not (covered year))]
                {:year year :type "major-renovation"})]
    (-> site
        (dissoc :renovation-years)
        (assoc :renovations (vec (sort-by :year (concat kept added)))))))

(defn apply-edits
  "`site` (a revision) with the values of the table row `row`. A value that
  was cleared is nil in the result."
  [site row]
  (reduce
    (fn [site k]
      (cond
        (not (contains? row k)) site

        (= :renovation-years k)
        (if (= (set (k row)) (shown-renovation-years site))
          site
          (set-renovation-years site (k row)))

        :else (assoc-in site (kw->path k) (k row))))
    site
    data-keys))
