(ns lipas.route-parts
  "The references activity routes have to the parts of a route (`:fids`, the
  ids of the features they consist of), and the undo history that keeps them
  in step with the features on the map.

  The map keeps the undo history of an edit as

  :undo-stack, :redo-stack   geometries before and after the current ones
  :changes                   those of the changes where parts came, went or
                             became others, oldest first

  The stacks don't have the references, so a change, undoing it and redoing
  it all have to change them here. Whether a change is in effect is known
  from its place in the stack (`:depth`), not from which parts there are."
  (:require [lipas.schema.common :as common]
            [malli.core :as m]))

;; What a change did to the parts is told as {id [ids it became]}:
;;
;; {"b" []}               b was removed
;; {"a" ["a"] "b" ["a"]}  b was joined to a
;; {"a" ["a" "c"]}        a was split in two
;;
;; Turned around, with the parts that came from nothing, it tells what
;; undoing the change does (`origins`).

(defn- ids [fcoll]
  (into #{} (keep :id) (:features fcoll)))

(defn- with-removed
  "`became` with the parts that disappeared without becoming anything."
  [became old-ids new-ids]
  (into (or became {})
        (comp (remove #(or (new-ids %) (contains? became %)))
              (map (fn [id] [id []])))
        old-ids))

(defn- origins [became old-ids new-ids]
  (let [origins (reduce (fn [m [old new]] (update m new (fnil conj []) old))
                        {}
                        (for [[old news] became, new news] [old new]))]
    (into origins
          (comp (remove #(or (old-ids %) (contains? origins %)))
                (map (fn [id] [id []])))
          new-ids)))

(defn- update-fids
  "Calls `f` with the fids, the key and the id of every route of `activities`."
  [activities f]
  (into (empty activities)
        (map (fn [[activity-k activity]]
               [activity-k
                (cond-> activity
                  (seq (:routes activity))
                  (update :routes
                          (fn [routes]
                            (mapv (fn [{:keys [id fids] :as route}]
                                    (let [new-fids (f fids [activity-k id])]
                                      (cond-> route
                                        (not (and (empty? fids) (empty? new-fids)))
                                        (assoc :fids new-fids))))
                                  routes))))]))
        activities))

(defn- route-fids
  "{[activity-key route-id] fids}"
  [activities]
  (into {}
        (for [[activity-k {:keys [routes]}] activities
              {:keys [id fids]} routes]
          [[activity-k id] fids])))

(defn- convert
  "`activities` with their routes' references changed as `to` tells. `from`
  is the same turned around. When going back to where the routes have been,
  `here` and `there` are their `route-fids` last time on either side: a route
  that is as it was here becomes what it was there. One that has been changed
  since then keeps its changes."
  [activities {:keys [to from here there]}]
  (update-fids
    activities
    (fn [fids route-k]
      (let [had (get there route-k)
            ;; Of the parts it was made of, those the route had. If none,
            ;; all: leaving them out would lose a stretch the route does have.
            convert-id (fn [id]
                         (let [new-ids (get to id [id])]
                           (or (seq (filter (set had) new-ids)) new-ids)))
            ;; e.g. a removed part comes back to the routes that had it
            returning (filter #(= [] (get from %)) had)
            new-fids (into [] (comp cat (distinct)) [(mapcat convert-id fids) returning])]
        (cond
          (and (contains? here route-k) (= (set fids) (set (get here route-k)))) had
          (= (set fids) (set new-fids)) fids
          :else new-fids)))))

(defn change
  "The history and the activities, as [history activities], when `old-geoms`
  (nil if there were none) become `new-geoms`. `became` tells which parts
  became which, as above. What was removed needn't be told."
  [{:keys [undo-stack] :as history} activities old-geoms new-geoms became]
  (if (and old-geoms (= (:features old-geoms) (:features new-geoms)))
    ;; nothing to undo
    [history activities]
    (let [old-ids (ids old-geoms)
          new-ids (ids new-geoms)
          became (with-removed became old-ids new-ids)
          origins (origins became old-ids new-ids)
          new-activities (convert activities {:to became :from origins})
          history (-> history
                      ;; what had been undone can't be redone any more
                      (assoc :redo-stack '())
                      (update :changes #(into [] (remove :undone?) %)))]
      [(cond-> history
         old-geoms (update :undo-stack conj old-geoms)
         (and old-geoms (or (seq became) (seq origins)))
         (update :changes conj {:depth (count undo-stack)
                                :became became
                                :origins origins
                                :before (route-fids activities)
                                :after (route-fids new-activities)
                                :undone? false}))
       new-activities])))

(defn- undo-change [activities {:keys [became origins before after] :as change}]
  (let [new-activities (convert activities {:to origins :from became :here after :there before})]
    [(assoc change :undone? true :before (route-fids new-activities) :after (route-fids activities))
     new-activities]))

(defn- redo-change [activities {:keys [became origins before after] :as change}]
  (let [new-activities (convert activities {:to became :from origins :here before :there after})]
    [(assoc change :undone? false :before (route-fids activities) :after (route-fids new-activities))
     new-activities]))

(defn sync-references
  "Does to the references what undoing or redoing did to the geometries,
  i.e. to the stacks of `history`. Returns [history activities]."
  [{:keys [undo-stack changes] :as history} activities]
  (let [in-effect? #(< (:depth %) (count undo-stack))
        step (fn [f applies?]
               (fn [[changes activities] i]
                 (let [change (nth changes i)]
                   (if (applies? change)
                     (let [[change activities] (f activities change)]
                       [(assoc changes i change) activities])
                     [changes activities]))))
        indices (range (count changes))
        ;; the last one is undone first
        undone (reduce (step undo-change #(not (or (:undone? %) (in-effect? %))))
                       [(vec changes) activities]
                       (reverse indices))
        [changes activities] (reduce (step redo-change #(and (:undone? %) (in-effect? %)))
                                     undone
                                     indices)]
    [(cond-> history (seq changes) (assoc :changes changes)) activities]))

(defn imported
  "`features` of a file with ids that can be saved and that none of
  `existing-features` has. A file made from the same site keeps its ids, so
  that the activity routes still have their parts after replacing them."
  [features existing-features]
  (first
    (reduce (fn [[features taken] {:keys [id] :as feature}]
              (let [id (if (and (m/validate common/feature-id id) (not (taken id)))
                         id
                         (str (random-uuid)))]
                [(conj features (assoc feature :id id)) (conj taken id)]))
            [[] (into #{} (map :id) existing-features)]
            features)))
