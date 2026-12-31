(ns lipas.ui.sports-sites.save
  "What the interface does to a sports site between loading it and saving
  it. Pure and shared (.cljc), so the backend tests can check that a save
  changes only what the user changed: a revision that has silently lost
  fields looks just like an edit.

  The re-frame events that use these are in lipas.ui.sports-sites.events,
  lipas.ui.map.events and lipas.ui.search.events."
  (:require [clojure.walk :as walk]
            [lipas.quick-edit :as quick-edit]
            [lipas.route-parts :as route-parts]
            [lipas.utils :as utils]))

(defn set-field [db path value]
  ;; False should be assoced, but nil should remove the property
  (if (some? value)
    (assoc-in db path value)
    (if-let [base-path (butlast path)]
      (update-in db (into [] base-path) dissoc (last path))
      (dissoc db path))))

(defn remove-ids [m]
  (not-empty (map #(dissoc % :id) m)))

(defn ->indexed-map [coll]
  (when coll
    (into {} (map-indexed (fn [idx item]
                            [idx
                             (if (map? item)
                               (assoc item :id idx)
                               item)])
                          coll))))

(defn <-indexed-map [m]
  (->> m vals remove-ids (remove empty?) (into []) not-empty))

(defn same-year? [ts1 ts2]
  (= (subs (str ts1) 0 4)
     (subs (str ts2) 0 4)))

(defn based-on
  "Which version of the site an edit of `rev` starts from. The backend
  refuses the save if the site has a newer one by then
  (`lipas.backend.core/save-sports-site!`)."
  [rev]
  (select-keys rev [:event-date :status]))

(defn- newest-rev
  "The newest of the revisions loaded, whatever the user's clock says."
  [history]
  (->> (keys history)
       (sort utils/reverse-cmp)
       first
       (get history)))

(defn make-revision
  ([site]
   (make-revision site (utils/timestamp)))
  ([site event-date]
   (let [prev-rev (newest-rev (merge (:history site) (:edits site)))
         new-rev  (assoc prev-rev
                         :event-date event-date
                         :based-on (based-on prev-rev))]
     (if (same-year? (:event-date prev-rev) event-date)
       new-rev
       (-> new-rev
           (dissoc :energy-consumption
                   :energy-consumption-monthly
                   :visitors
                   :visitors-monthly))))))

(defn clean
  "Removes nil values and empty entries recursively from maps."
  [m]
  (walk/postwalk
    (fn [x]
      (cond
        (map? x) (not-empty (into {} (filter (comp some? val)) x))
        (and (coll? x) (empty? x)) nil
        :else x))
    m))

(defn ensure-fids
  [fcoll]
  (update fcoll :features (fn [fs]
                            (map (fn [f]
                                   (assoc f :id (or (:id f) (str (random-uuid)))))
                                 fs))))

(defn- cleanup-geoms [activity]
  (cond-> activity
    (seq (:routes activity))
    (update :routes (fn [routes]
                      (map (fn [route]
                             (-> route
                                 (dissoc :geometries)
                                 (update :fids #(keep identity %))))
                           routes)))))

(defn make-saveable [sports-site]
  (-> sports-site

      ;; :renovations is the source of truth; :renovation-years is
      ;; recomputed by the backend's enrichment shim.
      (dissoc :renovation-years)

      (update-in [:location :geometries :features] vec)

      ;; Swimming pools
      (update-in [:pools]  <-indexed-map)
      (update-in [:saunas] <-indexed-map)
      (update-in [:slides] <-indexed-map)

      ;; Ice stadiums
      (update-in [:rinks] <-indexed-map)

      ;; Fields
      (update-in [:fields] <-indexed-map)

      ;; Circumstances -> locker rooms
      (update-in [:locker-rooms] <-indexed-map)

      ;; Circumstances -> audits
      (update-in [:audits] <-indexed-map)

      ;; Add status=active to each activity key the site has
      ;; The form doesn't currently validate this required key is set, so
      ;; add the default value before save.
      ;;
      ;; Also, cleanup geometries under routes, since they're
      ;; duplicates from :location :geometries and can be dereferenced
      ;; using :fids
      (cond->
        (:activities sports-site)
        (update :activities (fn [activities]
                              (into (empty activities)
                                    (map (fn [[k v]]
                                           [k (update (cleanup-geoms v) :status #(or % "active"))])
                                         (route-parts/with-only-routes-complete
                                           activities
                                           (-> sports-site :location :geometries))))))

        (:ptv sports-site)
        (update :ptv dissoc :error))

      clean))

(defn- ensure-route-ids
  "Ensure all routes in activities have an :id field"
  [activities]
  (when activities
    (update-vals
      activities
      (fn [activity]
        (cond-> activity
          (:routes activity)
          (update :routes (partial mapv #(update % :id (fn [id] (or id (str (random-uuid))))))))))))

(defn- complete-only-routes [{:keys [activities location] :as sports-site}]
  (cond-> sports-site
    activities
    (assoc :activities (route-parts/with-only-routes-complete activities (:geometries location)))))

(defn make-editable [sports-site]
  (-> sports-site

      ;; Geoms
      (update-in [:location :geometries] ensure-fids)

      ;; Swimming pools
      (update-in [:pools]  ->indexed-map)
      (update-in [:saunas] ->indexed-map)
      (update-in [:slides] ->indexed-map)

      ;; Ice Stadiums
      (update-in [:rinks] ->indexed-map)

      ;; Fields
      (update-in [:fields] ->indexed-map)

      ;; Locker rooms
      (update-in [:locker-rooms] ->indexed-map)

      ;; Audits
      (update-in [:audits] ->indexed-map)

      ;; Activities routes
      (update :activities ensure-route-ids)
      complete-only-routes))

(defn backup->editable
  "The site of a backup, i.e. an edit saved as JSON, ready to be edited. The
  keys of its indexed maps have become keywords."
  [backup]
  (let [->coll (fn [m]
                 (if (map? m)
                   (->> m (sort-by (comp parse-long name key)) vals)
                   m))]
    (make-editable
      (reduce (fn [site k] (cond-> site (k site) (update k ->coll)))
              backup
              [:pools :saunas :slides :rinks :fields :locker-rooms :audits]))))

(defn keep-declared-props
  "`sports-site` with only the :properties its type declares in `types`
  (type-code -> type, lipas.data.types/all).

  The schema is the truth: a property the type doesn't declare, be it a
  legacy one or one of the type the site had before, goes on the next save.
  Its old value stays in the earlier revisions."
  [types sports-site]
  (let [declared (-> sports-site :type :type-code types :props keys)]
    (update sports-site :properties select-keys declared)))

(defn edit->revision
  "The revision to save from `edit`, the site as edited in the form (see
  `make-editable`)."
  [types edit event-date]
  (cond-> (->> (make-saveable edit)
               (keep-declared-props types))
    true (assoc :event-date event-date)
    ;; as reviewed: make-saveable's clean would drop the :service-ids []
    ;; of a location without connections, and the backend then skips
    ;; comparing them
    (:reviewed edit) (assoc :reviewed (:reviewed edit))))

(defn new-site->revision
  "The first revision to save from `data`, a new site as filled in the
  form."
  [types data event-date]
  (-> (keep-declared-props types (make-saveable data))
      (assoc :event-date event-date)))

(defn quick-edit->revision
  "The revision to save when a row of the search results table is edited from
  `original-row` to `row`. `site` is the site in app-db, with its history."
  [types site original-row row event-date]
  (let [rev (make-revision site event-date)]
    (->> (quick-edit/changes rev original-row row)
         (quick-edit/apply-edits rev)
         (keep-declared-props types)
         clean)))
