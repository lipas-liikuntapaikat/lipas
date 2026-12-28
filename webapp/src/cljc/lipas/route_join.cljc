(ns lipas.route-join
  "Joining two parts (LineString features) of a route into one.

  The parts are joined at their closest ends, never in the middle. The first
  part keeps its id, its direction and its place among the features; the
  second one is reversed when needed and disappears into the first. What
  refers to the second part by its id must then refer to the first: see
  `join-references`."
  (:require [lipas.distance :as distance]))

(def same-spot-m
  "Ends closer than this are on the same spot: coordinates have about this
  precision."
  0.1)

(def ^:private end-pairs
  "[end-of-first end-of-second], the ones that reverse nothing first."
  [[:end :start] [:start :end] [:end :end] [:start :start]])

(defn- end-position [end coords]
  (case end
    :start (first coords)
    :end (peek coords)))

(defn- same-dimensions
  "`coords` without elevations if some of them have none. A line that has
  elevations here and there would break everything computed from them."
  [coords]
  (if (apply = (map count coords))
    coords
    (mapv #(subvec % 0 2) coords)))

(defn plan
  "How to join the part with `second-coords` to the one with `first-coords`:

  :coordinates       of the joined part
  :first-coords,
  :second-coords     of the parts, in the direction of the joined part
  :first-to-second?  whether the joined part starts from the first part
  :reversed?         whether the second part had to be reversed
  :joint             the ends that are joined, [from to]
  :gap-m             length of the straight line needed between them, 0 when
                     they are on the same spot"
  [first-coords second-coords]
  (let [a (mapv vec first-coords)
        b (mapv vec second-coords)
        distance (fn [[a-end b-end]]
                   (distance/distance-m (end-position a-end a) (end-position b-end b)))
        ;; to the centimetre, so that rounding doesn't decide between ends
        ;; that are equally close, e.g. those of a loop. sort-by is stable.
        [a-end b-end :as ends] (first (sort-by #(Math/round (* 100.0 (distance %))) end-pairs))
        gap-m (distance ends)
        gap? (<= same-spot-m gap-m)
        first-to-second? (= :end a-end)
        reversed? (= a-end b-end)
        b (if reversed? (vec (rseq b)) b)]
    {:coordinates (same-dimensions
                    (cond
                      (and first-to-second? gap?) (into a b)
                      first-to-second? (into a (rest b))
                      gap? (into b a)
                      :else (into (pop b) a)))
     :first-coords a
     :second-coords b
     :first-to-second? first-to-second?
     :reversed? reversed?
     :joint (if first-to-second?
              [(peek a) (first b)]
              [(peek b) (first a)])
     :gap-m (if gap? gap-m 0)}))

;;; Details ;;;

(def detail-keys
  "Feature properties that describe one part of a route."
  [:travel-direction :itrs-technical :route-part-difficulty])

(defn- flip [travel-direction]
  (get {"start-to-end" "end-to-start"
        "end-to-start" "start-to-end"} travel-direction travel-direction))

(defn differing-details
  "The details the parts don't agree on, in the order of `detail-keys`:

  :first, :second  the parts' values; travel directions in terms of the
                   joined part, so reversed with the second part. nil when
                   a part doesn't have the detail.

  Joining needs a decision on each, also when only one part has it: it would
  come to cover the other part too, or be lost. That goes for ITRS values
  also when the user has no :itrs/edit privilege: accepted, see docs/itrs.md."
  [first-props second-props {:keys [reversed?]}]
  (for [k detail-keys
        :let [a (not-empty (get first-props k))
              b (cond-> (not-empty (get second-props k))
                  (and reversed? (= :travel-direction k)) flip)]
        :when (not= a b)]
    {:key k
     :first a
     :second b}))

(defn undecided
  "The differing `details` nobody has decided on yet. `choices` maps the keys
  of details to the part, :first or :second, whose value the joined part
  gets."
  [details choices]
  (remove #(get choices (:key %)) details))

;;; Features ;;;

(defn feature [fcoll id]
  (some #(when (= id (:id %)) %) (:features fcoll)))

(defn preview
  "What joining the features `first-id` and `second-id` of `fcoll` would
  do: `plan` and :details, or nil if they aren't both there."
  [fcoll first-id second-id]
  (let [a (feature fcoll first-id)
        b (feature fcoll second-id)]
    (when (and a b (not= first-id second-id))
      (let [plan (plan (-> a :geometry :coordinates) (-> b :geometry :coordinates))]
        (assoc plan :details (vec (differing-details (:properties a) (:properties b) plan)))))))

(defn- join-properties [first-props second-props details choices]
  (reduce (fn [props {:keys [key] :as detail}]
            (if-let [value (get detail (get choices key))]
              (assoc props key value)
              (dissoc props key)))
          (merge second-props first-props)
          details))

(defn join
  "`fcoll` with the feature `second-id` joined to `first-id`. `choices` as in
  `undecided`, which must have nothing left."
  [fcoll first-id second-id choices]
  (let [{:keys [coordinates details]} (preview fcoll first-id second-id)
        second-props (:properties (feature fcoll second-id))]
    (update fcoll :features
            (fn [fs]
              (into []
                    (comp (remove #(= second-id (:id %)))
                          (map (fn [f]
                                 (if (= first-id (:id f))
                                   (-> f
                                       (assoc-in [:geometry :coordinates] coordinates)
                                       (update :properties join-properties second-props details choices))
                                   f))))
                    fs)))))

;;; References ;;;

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
                                    (cond-> route
                                      (seq fids) (assoc :fids (f fids [activity-k id]))))
                                  routes))))]))
        activities))

(defn- join-fids [fids first-id second-id]
  (if (some #{second-id} fids)
    (into [] (comp (map #(if (= second-id %) first-id %)) (distinct)) fids)
    fids))

(defn join-references
  "`activities` with their routes' references to `second-id` changed to
  `first-id`. A route that had only one of the parts gets the whole joined
  one: it can't have a part of a part, and leaving it out would lose the
  stretch the route does have (see `partial-routes`)."
  [activities first-id second-id]
  (update-fids activities (fn [fids _] (join-fids fids first-id second-id))))

(defn route-fids
  "{[activity-key route-id] fids}, for `split-references`."
  [activities]
  (into {}
        (for [[activity-k {:keys [routes]}] activities
              {:keys [id fids]} routes
              :when (seq fids)]
          [[activity-k id] fids])))

(defn split-references
  "Undoes `join-references`, given the `route-fids` before it. A route
  changed since then keeps its changes; where it has the joined part, it
  gets the parts it had, or both if it had neither."
  [activities fids-before first-id second-id]
  (update-fids
    activities
    (fn [fids route-k]
      (let [before (get fids-before route-k)
            parts (or (seq (filter #{first-id second-id} before))
                      [first-id second-id])]
        (if (and before (= (set fids) (set (join-fids before first-id second-id))))
          before
          (into [] (comp (mapcat #(if (= first-id %) parts [%])) (distinct)) fids))))))

(defn partial-routes
  "The activity routes that have only one of the parts, as
  {:route-name :part (:first or :second)}. An activity's only route is
  taken to have every part of the site (activities.subs/routes)."
  [activities first-id second-id]
  (for [{:keys [routes]} (vals activities)
        :when (next routes)
        {:keys [route-name fids]} routes
        :let [parts (keep {first-id :first second-id :second} fids)]
        :when (= 1 (count (distinct parts)))]
    {:route-name route-name :part (first parts)}))

;;; Undo history ;;;

;; The map keeps the undo history of an edit as
;;
;; :undo-stack, :redo-stack   geometries before and after the current ones
;; :joins                     the joins among those changes, oldest first
;;
;; The stacks don't have the references to the parts, so undoing and redoing
;; a join has to change them here. Whether a join is in effect is known from
;; its place in the stack, not from which parts there are: the second part
;; is also missing before it was drawn.

(defn forget-redo
  "`history` after a new change: what had been undone can't be redone."
  [history]
  (-> history
      (assoc :redo-stack '())
      (update :joins #(into [] (remove :undone?) %))))

(defn add-join
  "`history` when `second-id` is about to be joined to `first-id`.
  `activities` are the ones before it."
  [history activities first-id second-id]
  (-> (forget-redo history)
      (update :joins conj {:first-id first-id
                           :second-id second-id
                           :depth (count (:undo-stack history))
                           :fids-before (route-fids activities)
                           :undone? false})))

(defn- undo-join [activities {:keys [first-id second-id fids-before]}]
  (split-references activities fids-before first-id second-id))

(defn- redo-join [activities {:keys [first-id second-id]}]
  (join-references activities first-id second-id))

(defn sync-joins
  "Does to the references what undoing or redoing did to the geometries.
  Returns [history activities]."
  [{:keys [undo-stack joins] :as history} activities]
  (let [in-effect? #(< (:depth %) (count undo-stack))
        ;; the last one is undone first
        activities (->> (rseq (vec joins))
                        (remove #(or (:undone? %) (in-effect? %)))
                        (reduce undo-join activities))
        [joins activities] (reduce
                             (fn [[joins activities] join]
                               (if (and (:undone? join) (in-effect? join))
                                 ;; routes may have changed since it was undone
                                 [(conj joins (assoc join
                                                     :undone? false
                                                     :fids-before (route-fids activities)))
                                  (redo-join activities join)]
                                 [(conj joins (assoc join :undone? (not (in-effect? join))))
                                  activities]))
                             [[] activities]
                             joins)]
    [(cond-> history (seq joins) (assoc :joins joins)) activities]))
