(ns lipas.ui.map.ruler
  "Measuring distances on the map: click two or more points and see the
  length of each side and the total.

  The ruler works on top of whatever the map is doing (browsing, drawing,
  editing). While it is on, the interactions under it get no map events, so
  they neither react nor lose anything, not even a half-drawn feature."
  (:require ["ol/Feature$default" :as Feature]
            ["ol/geom/LineString$default" :as LineString]
            ["ol/geom/MultiPoint$default" :as MultiPoint]
            ["ol/geom/Point$default" :as Point]
            ["ol/style/Circle$default" :as Circle]
            ["ol/style/Fill$default" :as Fill]
            ["ol/style/Stroke$default" :as Stroke]
            ["ol/style/Style$default" :as Style]
            ["ol/style/Text$default" :as Text]
            [lipas.distance :as distance]
            [lipas.ui.map.events :as events]
            [lipas.ui.map.utils :as map-utils]
            [lipas.ui.utils :refer [==>]]))

(def ^:private color "#1a1a1a")

(def ^:private min-side-px
  "The length of a side shorter than this on the screen isn't shown: the
  labels would cover the line and each other."
  45)

(defn- line-styles [dash]
  #js [(Style. #js {:stroke (Stroke. #js {:color "rgba(255,255,255,0.9)" :width 6})})
       (Style. #js {:stroke (Stroke. #js {:color color :width 2.5 :lineDash dash})})])

(def ^:private side-styles (line-styles nil))
(def ^:private open-side-styles (line-styles #js [8 6]))

(def ^:private points-style
  (Style. #js {:image (Circle. #js {:radius 5
                                    :fill (Fill. #js {:color "white"})
                                    :stroke (Stroke. #js {:color color :width 2.5})})}))

(defn- label-style [text total?]
  (Style. #js {:zIndex (if total? 2 1)
               :text (Text. #js {:text text
                                 :font (if total? "bold 15px sans-serif" "14px sans-serif")
                                 :offsetY (if total? -24 0)
                                 :overflow true
                                 :fill (Fill. #js {:color (if total? "white" color)})
                                 :backgroundFill (Fill. #js {:color (if total? color "rgba(255,255,255,0.92)")})
                                 :backgroundStroke (Stroke. #js {:color color :width 1})
                                 :padding #js [4 6 3 6]})}))

(defn- wgs84 [coord]
  (js->clj (map-utils/epsg3067->wgs84 coord)))

(defn- ->feature [geom style]
  (doto (Feature. #js {:geometry geom})
    (.setStyle style)))

(defn- features
  "What to draw for the measurement: its points, sides, the side still
  following the pointer, and the lengths."
  [{:keys [points pointer locale total-label]}]
  (let [all (cond-> points pointer (conj pointer))
        sides (map vector all (rest all))
        end (last all)]
    (concat
      (for [[i side] (map-indexed vector sides)]
        (->feature (LineString. (into-array side))
                   (if (and pointer (= i (dec (count sides))))
                     open-side-styles
                     side-styles)))
      (when (seq points)
        [(->feature (MultiPoint. (into-array points)) points-style)])
      (for [side sides
            :let [line (LineString. (into-array side))
                  style (label-style (distance/length-label
                                       (distance/length-m (map wgs84 side)) locale)
                                     false)]]
        (->feature (Point. (.getCoordinateAt line 0.5))
                   (fn [_ resolution]
                     (when (<= min-side-px (/ (.getLength line) resolution))
                       style))))
      (when (< 1 (count sides))
        [(->feature (Point. end)
                    (label-style (str total-label " "
                                      (distance/length-label
                                        (distance/length-m (map wgs84 all)) locale))
                                 true))]))))

(defn- on-last-point?
  "Whether the click `e` hits the last of `points`, which ends the
  measurement. So does a double-click, whose second click does that."
  [^js e points]
  (when-let [point (peek points)]
    (let [^js px (.-pixel e)
          ^js p (.getPixelFromCoordinate (.-map e) point)
          touch? (= "touch" (.. e -originalEvent -pointerType))]
      (<= (Math/hypot (- (aget p 0) (aget px 0)) (- (aget p 1) (aget px 1)))
          (if touch? 20 8)))))

(defn- click [{:keys [points ended?] :as state} ^js e]
  (cond
    (or ended? (empty? points)) (assoc state :points [(.-coordinate e)] :ended? false :pointer nil)
    (on-last-point? e points) (cond-> (assoc state :pointer nil)
                                (< 1 (count points)) (assoc :ended? true))
    :else (-> state
              (update :points conj (.-coordinate e))
              (assoc :pointer nil))))

(defn- drop-last-point [{:keys [points] :as state}]
  (assoc state :points (if (seq points) (pop points) []) :ended? false :pointer nil))

(defn- navigate!
  "Gives the map event `e` to the interactions that move the map, as
  OpenLayers does: from the last one to the first, until one keeps it."
  [navigation e]
  (loop [[^js interaction & others] (reverse navigation)]
    (when (and interaction (.handleEvent interaction e))
      (recur others))))

(defn- create
  [{:keys [^js lmap navigation]} labels]
  (let [state (atom (merge {:points [] :ended? false :pointer nil} labels))
        source* (atom nil)
        redraw! (fn []
                  (when-let [^js source @source*]
                    (.clear source)
                    (.addFeatures source (into-array (features @state)))))
        ;; Before the listeners of the interactions under the ruler, e.g.
        ;; editing/start-drawing!, and instead of them.
        on-key (fn [^js e]
                 (when-not (or (map-utils/editable-target? e)
                               (some-> (.-target e) (.closest ".MuiModal-root")))
                   (case (.-key e)
                     "Escape" (do (.stopPropagation e)
                                  (==> [::events/set-ruler false]))
                     "Backspace" (do (.stopPropagation e)
                                     (.preventDefault e)
                                     (swap! state drop-last-point)
                                     (redraw!))
                     nil)))
        interaction
        (map-utils/->overlay-interaction
          {:on-event
           (fn [^js e source]
             (reset! source* source)
             (case (.-type e)
               "click" (do (swap! state click e)
                           (redraw!))
               "pointermove" (let [{:keys [points ended?]} @state]
                               (when-not (or (.-dragging e) ended? (empty? points))
                                 (swap! state assoc :pointer (.-coordinate e))
                                 (redraw!)))
               nil)
             ;; The map can still be moved and zoomed, but nothing else
             ;; under the ruler hears about the event.
             (navigate! navigation e)
             false)
           :on-toggle
           (fn [on?]
             (set! (.. lmap getViewport -style -cursor) (if on? "crosshair" ""))
             (if on?
               (.addEventListener js/document "keydown" on-key true)
               (.removeEventListener js/document "keydown" on-key true)))})]
    {:interaction interaction
     :labels labels}))

(defn- put-on-top!
  "Interactions get events from the last one added to the first."
  [^js lmap interaction]
  (let [^js interactions (.getInteractions lmap)]
    (when-not (identical? interaction (.item interactions (dec (.getLength interactions))))
      (.remove interactions interaction)
      (.push interactions interaction))))

(defn update-ruler!
  "Turns the ruler on when `labels` (see subs/ruler) are given and off when
  they are nil. To be called after every other change to the map as well:
  the interactions those add must stay under the ruler."
  [{:keys [^js lmap ruler] :as map-ctx} labels]
  (let [stale? (and ruler (not= labels (:labels ruler)))
        _ (when stale? (.removeInteraction lmap (:interaction ruler)))
        ruler (if (and ruler (not stale?))
                ruler
                (when labels (create map-ctx labels)))]
    (when ruler
      (put-on-top! lmap (:interaction ruler)))
    (assoc map-ctx :ruler ruler)))
