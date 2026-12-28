(ns lipas.ui.map.styles
  (:require ["ol/geom/MultiPoint$default" :as MultiPoint]
            ["ol/geom/Point$default" :as Point]
            ["ol/style/Circle$default" :as Circle]
            ["ol/style/Fill$default" :as Fill]
            ["ol/style/Icon$default" :as Icon]
            ["ol/style/RegularShape$default" :as RegularShape]
            ["ol/style/Stroke$default" :as Stroke]
            ["ol/style/Style$default" :as Style]
            ["ol/style/Text$default" :as Text]
            [goog.color :as gcolor]
            [goog.color.alpha :as gcolora]
            [lipas.data.activities :as activities]
            [lipas.data.status :as status]
            [lipas.data.styles :as styles]
            [lipas.ui.mui :as mui]
            [lipas.ui.svg :as svg]))

(defn ->marker-style [opts]
  (Style. #js {:image (Icon. #js {:src (str "data:image/svg+xml;charset=utf-8,"
                                            (-> opts
                                                svg/->marker-str
                                                js/encodeURIComponent))
                                  :anchor #js [0.5 0.85]
                                  :offset #js [0 0]})}))

(defn ->school-style [opts]
  (Style. #js {:image (Icon. #js {:src (str "data:image/svg+xml;charset=utf-8,"
                                            (-> opts
                                                svg/->school-str
                                                js/encodeURIComponent))
                                  :anchor #js [0.0 0.0]
                                  :offset #js [0 0]})}))

;; The selected-site pin is indigo with a white outline
;; (readable on aerials too); the other pin follows the salmon highlight.
(def blue-marker-style (->marker-style {:color mui/primary :stroke "#fff"}))
(def red-marker-style (->marker-style {:color mui/highlight :stroke mui/primary}))
(def default-stroke (Stroke. #js {:color "#3399CC" :width 3}))
(def default-fill (Fill. #js {:color "rgba(255,255,0,0.4)"}))
(def hover-stroke (Stroke. #js {:color "rgba(255,0,0,0.4)"
                                :width 3.5}))

;; Draw circles to all LineString and Polygon vertices
(def vertices-style
  (Style. #js {:image (Circle. #js {:radius 5
                                    :stroke (Stroke. #js {:color mui/primary})
                                    :fill (Fill. #js {:color mui/highlight2})})
               :geometry (fn [^js f]
                           (let [geom-type (-> f .getGeometry .getType)
                                 coords (case geom-type
                                          "Polygon" (-> f
                                                        .getGeometry
                                                        .getCoordinates
                                                        js->clj
                                                        (as-> $ (mapcat identity $))
                                                        clj->js)
                                          "LineString" (-> f .getGeometry .getCoordinates)
                                          nil)]
                             (when coords
                               (MultiPoint. coords))))}))

(def edit-style
  (Style. #js {:stroke (Stroke. #js {:width 3
                                     :color "blue"})
               :fill default-fill
               :image (Circle. #js {:radius 7
                                    :fill (Fill. #js {:color "rgba(255,255,0,0.85)"})
                                    :stroke default-stroke})}))

(def highlight-style
  (Style. #js {:stroke (Stroke. #js {:width 15
                                     :color "rgba(235,61,52,0.8)"})
               :fill default-fill}))

(def heatmap-highlight-style
  (Style. #js {:stroke (Stroke. #js {:width 3
                                     :color "rgba(0,0,0,0.9)" ; Black border for contrast
                                     })
               :zIndex 1000}))

(def heatmap-highlight-inner-style
  (Style. #js {:stroke (Stroke. #js {:width 3
                                     :color "rgba(255,255,255,1)" ; White inner border
                                     })
               :zIndex 1001}))

(def hover-style
  (Style. #js {:stroke hover-stroke
               :fill default-fill
               :image (Circle. #js {:radius 7
                                    :fill default-fill
                                    :stroke hover-stroke})}))

(def editing-hover-style
  (Style. #js {:stroke hover-stroke
               :fill (Fill. #js {:color "rgba(255,255,0,0.2)"})
               :image (Circle. #js {:radius 7
                                    :fill default-fill
                                    :stroke hover-stroke})}))

(def delete-target-style
  "What a click with the delete tool would delete."
  (Style. #js {:stroke (Stroke. #js {:color "rgba(220,0,0,0.9)" :width 4})
               :fill (Fill. #js {:color "rgba(220,0,0,0.35)"})}))

(defn ->rgba [hex alpha]
  (when (and hex alpha)
    (let [rgb (gcolor/hexToRgb hex)
          rgba (doto rgb (.push alpha))]
      (gcolora/rgbaArrayToRgbaStyle rgba))))

(defn- lighten
  "Fades a colour towards white. Transparency would show the casing through
  a route's line, and hide the points of closed sites on aerial photos."
  [hex factor]
  (-> hex gcolor/hexToRgb (gcolor/lighten factor) gcolor/rgbArrayToHex))

(defn- ->casing-style
  "A dark line under a route's coloured line. Its z-index is below every
  route's, so it never cuts across another line where routes meet."
  [{:keys [alpha width line-dash]}]
  (Style. #js {:stroke (Stroke. #js {:color (str "rgba(0,0,0," alpha ")")
                                     :width width
                                     :lineDash line-dash})
               :zIndex 198}))

(defn ->symbol-style
  [m & {hover? :hover selected? :selected planned? :planned planning? :planning
        closed? :closed zoomed-out? :zoomed-out}]
  (let [on-top? (or selected? hover?)
        faded? (and closed? (not on-top?))
        fill-alpha (case (:shape m)
                     "polygon" (cond
                                 faded? 0.15
                                 hover? 0.3
                                 :else 0.2)
                     0.85)
        ;; Closed points stay pale also when hovered or selected
        fill-lighten (case (:shape m)
                       "polygon" (when faded? 0.4)
                       (when closed? 0.55))
        fill-color (cond-> (-> m :fill :color)
                     fill-lighten (lighten fill-lighten)
                     true (->rgba fill-alpha))
        fill (Fill. #js {:color fill-color})
        stroke-alpha (case (:shape m)
                       "polygon" (if faded? 0.8 0.6)
                       ;; Opaque, or the casing would darken the colour
                       "linestring" 1
                       0.9)

        stroke-width (-> m :stroke :width)
        stroke-hover-width (* 2 stroke-width)
        stroke-color (cond-> (-> m :stroke :color)
                       (and faded? (= "linestring" (:shape m))) (lighten 0.45)
                       true (->rgba stroke-alpha))
        stroke-black (Stroke. #js {:color "#00000"
                                   :width 1})

        stroke-planned (Stroke. #js {:color "#b1b7c4"
                                     :lineDash #js [2 20]
                                     ; :lineDashOffset 1
                                     :width (case (:shape m)
                                              ("polygon") 7
                                              ("linestring") 9
                                              ("circle") 5
                                              ("square") 4)})

        stroke-planning (Stroke. #js {:color "#ee00ee"
                                      :lineDash #js [2 20]
                                      ; :lineDashOffset 1
                                      :width (case (:shape m)
                                               ("polygon") 7
                                               ("linestring") 9
                                               ("circle") 5
                                               ("square") 4)})

        ;; Closed sites are dashed, and solid when hovered or selected:
        ;; the other way around than the others
        stroke-dash (if closed?
                      (when faded? #js [6 7])
                      (when on-top? #js [2 8]))
        line-width (if on-top? stroke-hover-width stroke-width)
        stroke (Stroke. #js {:color stroke-color
                             :lineDash stroke-dash
                             :width line-width})
        casing (when (= "linestring" (:shape m))
                 (->casing-style {:alpha (cond
                                           faded? 0.45
                                           on-top? 0.5
                                           zoomed-out? 0.5
                                           :else 0.75)
                                  :width (+ line-width 1.5)
                                  :line-dash (when faded? stroke-dash)}))
        line-dash (case (:shape m)
                    ("square") #js [1 4]
                    #js [2 5])
        line-cap (case (:shape m)
                   ("square") "square"
                   "round")
        stroke-width (case (:shape m)
                       ("square") 2
                       3)
        style (Style. #js {:stroke stroke
                           :fill fill
                           :zIndex (condp = (:shape m)
                                     "polygon" (if on-top? 100 99)
                                     "linestring" (if on-top? 200 199)
                                     (if on-top? 300 299))
                           :image
                           (when-not (#{"polygon" "linestring"} (:shape m))
                             (let [stroke (cond
                                            planning? (Stroke. #js {:color "#ee00ee"
                                                                    :width stroke-width
                                                                    :lineCap line-cap
                                                                    :lineDash line-dash})
                                            planned? (Stroke. #js {:color "black"
                                                                   :width stroke-width
                                                                   :lineCap line-cap
                                                                   :lineDash line-dash})
                                            hover? hover-stroke
                                            closed? (Stroke. #js {:color "rgba(0,0,0,0.8)"
                                                                  :width 1.5
                                                                  :lineDash #js [4 3]})
                                            :else stroke-black)
                                   radius (cond
                                            hover? 8
                                            planning? 7
                                            planned? 7
                                            :else 7)]
                               (case (:shape m)
                                 ("square") (RegularShape. #js {:fill fill
                                                                :stroke stroke
                                                                :points 4
                                                                :radius (inc (inc radius))
                                                                :angle (/ js/Math.PI 4)})
                                          ;; Default
                                 (Circle. #js {:radius radius
                                               :fill fill
                                               :stroke stroke}))))})
        ;; The dots go under the line, but on a route's casing
        dots-z-index (if (= "linestring" (:shape m)) 198.5 0)
        planned-stroke (Style. #js {:stroke stroke-planned
                                    :zIndex dots-z-index})

        planning-stroke (Style. #js {:stroke stroke-planning
                                     :zIndex dots-z-index})]

    (into-array
      (remove nil?
              [casing
               style
               (cond
                 selected? blue-marker-style
                 planning? planning-stroke
                 planned? planned-stroke)]))))

(defn loi-style [_f _resolution]
  #js [(Style. #js {:image (Circle. #js {:radius 8
                                         :stroke (Stroke. #js {:color mui/primary})
                                         :fill (Fill. #js {:color mui/highlight2})})})
       (Style. #js {:stroke (Stroke. #js {:color mui/primary})
                    :fill (Fill. #js {:color (->rgba mui/highlight 0.5)})})])

(defn loi-style-hover [_f _resolution]
  #js [(Style. #js {:image (Circle. #js {:radius 10
                                         :stroke (Stroke. #js {:color mui/primary})
                                         :fill (Fill. #js {:color mui/highlight2})})})
       (Style. #js {:stroke (Stroke. #js {:color mui/primary})
                    :fill (Fill. #js {:color (->rgba mui/highlight 0.7)})})])

(defn loi-style-selected [_f _resolution]
  (Style. #js {:image (Circle. #js {:radius 10
                                    :stroke (Stroke. #js {:color mui/gold})
                                    :fill (Fill. #js {:color mui/highlight2})})}))

(def styleset styles/symbols)

(def symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v))) {} styleset))

(def hover-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :hover true))) {} styleset))

(def selected-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :selected true))) {} styleset))

(def planned-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :planned true))) {} styleset))

(def planning-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :planning true))) {} styleset))

;; Where routes are close together their casings add up, so they are lighter
;; when a lot of them is in view.
(def zoomed-out-resolution
  "Meters per pixel. Zoom 10 is 8, and 9 is 16."
  6)

(def zoomed-out-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :zoomed-out true))) {} styleset))

(def zoomed-out-planned-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :planned true :zoomed-out true))) {} styleset))

(def zoomed-out-planning-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :planning true :zoomed-out true))) {} styleset))

(def closed-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :closed true))) {} styleset))

(def closed-hover-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :closed true :hover true))) {} styleset))

(def closed-selected-symbols
  (reduce (fn [m [k v]] (assoc m k (->symbol-style v :closed true :selected true))) {} styleset))

(defn shift-likely-overlapping!
  [type-code ^js styles resolution ^js f]
  (when (#{4402 4440 4441} type-code)
    (let [delta (* resolution 4)
          copy (doto (-> f .getGeometry .clone)
                 (.translate delta delta))]
      ;; Only the lines: the marker's style is shared with other layers
      (doseq [^js style styles
              :when (.getStroke style)]
        (.setGeometry style copy)))))

(defn feature-style [f resolution]
  (let [type-code (.get f "type-code")
        status (.get f "status")
        zoomed-out? (< zoomed-out-resolution resolution)
        style (get (cond
                     (= "planning" status) (if zoomed-out? zoomed-out-planning-symbols planning-symbols)
                     (= "planned" status) (if zoomed-out? zoomed-out-planned-symbols planned-symbols)
                     (status/out-of-service status) closed-symbols
                     zoomed-out? zoomed-out-symbols
                     :else symbols)
                   type-code)]
    (shift-likely-overlapping! type-code style resolution f)
    style))

(defn feature-style-hover [f resolution]
  (let [type-code (.get f "type-code")
        style (get (if (status/out-of-service (.get f "status"))
                     closed-hover-symbols
                     hover-symbols)
                   type-code)]
    (shift-likely-overlapping! type-code style resolution f)
    style))

(defn feature-style-selected [f resolution]
  (let [type-code (.get f "type-code")
        style (get (if (status/out-of-service (.get f "status"))
                     closed-selected-symbols
                     selected-symbols)
                   type-code)]

    ;; TODO more explicit detection of feature type (loi vs sports-site)
    (if style
      (do
        (shift-likely-overlapping! type-code style resolution f)
        style)
      (loi-style-selected f resolution))))

(def arrow-icon
  (str "data:image/svg+xml;charset=utf-8,"
       (-> {:color "blue"}
           (svg/->arrow-str)
           js/encodeURIComponent)))

(def arrow-hover-icon
  (str "data:image/svg+xml;charset=utf-8,"
       (-> {:color mui/highlight}
           (svg/->arrow-str)
           js/encodeURIComponent)))

(defn line-direction-style-fn
  [^js feature resolution]
  (let [styles #js [edit-style]
        ^js geometry (.getGeometry feature)
        travel-direction (.get feature "travel-direction")
        icon-scale (min 0.75 (/ 1 (min 3 resolution)))]

    (when (and geometry travel-direction)
      (.forEachSegment geometry
                       (fn [start end]
                         (let [dx (- (first end) (first start))
                               dy (- (second end) (second start))
                               rot (Math/atan2 dy dx)
                               rot (case travel-direction
                                     "start-to-end" (- rot)
                                     "end-to-start" (+ (- rot) Math/PI))]
                           (.push styles (Style. #js {:geometry (Point. (case travel-direction
                                                                          "start-to-end" end
                                                                          "end-to-start" start))
                                                      :image (Icon. #js {:scale icon-scale
                                                                         :src arrow-icon
                                                                         :anchor #js [0.75 0.5]
                                                                         :rotation rot})})))
                         ;; Iteration stops on truthy vals but we want
                         ;; to keep going
                         false)))
    styles))

(def measure-color "#1a1a1a")

(defn measured-line-styles
  "A line whose length is shown. `dash`, if given, as in Stroke's lineDash."
  [dash]
  #js [(Style. #js {:stroke (Stroke. #js {:color "rgba(255,255,255,0.9)" :width 6})})
       (Style. #js {:stroke (Stroke. #js {:color measure-color :width 2.5 :lineDash dash})})])

(defn length-label-style
  "`total?` for a length that sums up others: set off the line, and dark."
  [text total?]
  (Style. #js {:zIndex (if total? 2 1)
               :text (Text. #js {:text text
                                 :font (if total? "bold 15px sans-serif" "14px sans-serif")
                                 :offsetY (if total? -24 0)
                                 :overflow true
                                 :fill (Fill. #js {:color (if total? "white" measure-color)})
                                 :backgroundFill (Fill. #js {:color (if total? measure-color "rgba(255,255,255,0.92)")})
                                 :backgroundStroke (Stroke. #js {:color measure-color :width 1})
                                 :padding #js [4 6 3 6]})}))

(def join-colors
  "Of the first and second part being joined, on the map and in the panel."
  {:first "#6a1b9a" :second "#c2410c"})

(defn join-part-style-fn
  "For a line being joined, marked with its `number`: near its `joined-end`,
  :start or :end, to be in view when that is, or in its middle if that is
  nil. Arrows show its travel direction, if it has one."
  [part number joined-end]
  (let [color (get join-colors part)
        line (Style. #js {:stroke (Stroke. #js {:color color :width 7})})
        image (Circle. #js {:radius 13
                            :fill (Fill. #js {:color color})
                            :stroke (Stroke. #js {:color "white" :width 2})})
        text (Text. #js {:text (str number)
                         :font "bold 15px sans-serif"
                         :offsetY 1
                         :fill (Fill. #js {:color "white"})})]
    (fn [^js feature resolution]
      (let [geom (.getGeometry feature)
            from-end (min 0.5 (/ (* 60 resolution) (max 1 (.getLength geom))))
            at (case joined-end
                 :start from-end
                 :end (- 1 from-end)
                 nil 0.5)]
        (.concat #js [line
                      (Style. #js {:zIndex 3
                                   :geometry (Point. (.getCoordinateAt geom at))
                                   :image image
                                   :text text})]
                 ;; without the line's own style
                 (.slice (line-direction-style-fn feature resolution) 1))))))

(defn line-direction-hover-style-fn
  [^js feature resolution]
  (let [styles #js [hover-style]
        geometry (.getGeometry feature)
        travel-direction (.get feature "travel-direction")
        icon-scale (min 0.75 (/ 1 (min 3 resolution)))]

    (when (and geometry travel-direction)
      (.forEachSegment geometry
                       (fn [start end]
                         (let [dx (- (first end) (first start))
                               dy (- (second end) (second start))
                               rot (Math/atan2 dy dx)
                               rot (case travel-direction
                                     "start-to-end" (- rot)
                                     "end-to-start" (+ (- rot) Math/PI))]
                           (.push styles (Style. #js {:geometry (Point. (case travel-direction
                                                                          "start-to-end" end
                                                                          "end-to-start" start))
                                                      :image (Icon. #js {:scale icon-scale
                                                                         :src arrow-hover-icon
                                                                         :anchor #js [0.75 0.5]
                                                                         :rotation rot})})))
                         ;; Iteration stops on truthy vals but we want
                         ;; to keep going
                         false)))
    styles))

(def route-part-label-style
  (Style.
    #js {:text (Text.
                 #js {:font "16px sans-serif"
                      :fill (Fill. #js {:color "#000"})
                      :backgroundFill (Fill. #js {:color "#fff"})
                      :backgroundStroke (Stroke. #js {:color "blue"
                                                      :width 4})
                      :padding #js [5 5 5 5]})}))

(defn route-part-difficulty-style-fn
  [feature tr hover? _selected?]
  (let [locale (tr)
        difficulty (if-let [x (.get feature "route-part-difficulty")]
                     (get (:label (get activities/cycling-route-part-difficulty x)) locale)
                     "-")
        label-style (.clone route-part-label-style)
        _ (.. label-style
              (getText)
              (setText (str (get activities/cycling-route-part-difficulty-label locale) ": " difficulty)))]
    (when hover?
      (.. label-style
          (getText)
          (setBackgroundStroke hover-stroke)))
    #js [(if hover? hover-style edit-style)
         label-style]))

(defn itrs-segment-style-fn
  [feature _tr hover? _selected?]
  (let [technical (if-let [x (.get feature "itrs-technical")]
                    (str "T" x)
                    "-")
        label (str "ITRS: " technical)
        label-style (.clone route-part-label-style)
        _ (.. label-style
              (getText)
              (setText label))]
    (when hover?
      (.. label-style
          (getText)
          (setBackgroundStroke hover-stroke)))
    #js [(if hover? hover-style edit-style)
         label-style]))

(def population-grid-radius
  "Population grid is 250x250m"
  (/ (* 250 (Math/sqrt 2)) 2))

(def analysis-style
  (Style. #js {:stroke (Stroke. #js {:width 3
                                     :color "blue"
                                     :lineDash #js [2 10]})}))

(defn density [n]
  (cond
    (nil? n) 0.1
    (> 10 n) 0.1
    (> 25 n) 0.2
    (> 50 n) 0.3
    (> 100 n) 0.4
    (> 250 n) 0.5
    :else 0.7))

(defn population-style3
  [f resolution]
  (let [n (.get f "vaesto")
        color (.get f "color")
        dens (density n)]
    (Style. #js {:stroke (Stroke. #js {:width 3
                                       :color color})
                 :fill (Fill. #js {:color color})
                 :image (RegularShape. #js {:radius (/ population-grid-radius resolution)
                                            :points 4
                                            :angle (/ js/Math.PI 4)
                                            :fill (Fill. #js {:color (->rgba color dens)})
                                            :stroke (Stroke. #js {:color color
                                                                  :width 2})})})))

(defn population-hover-style3
  [f resolution]
  (let [n (.get f "vaesto")
        color (.get f "color")
        dens (density n)]
    (Style. #js {:stroke (Stroke. #js {:width 3
                                       :color color})
                 :fill (Fill. #js {:color color})
                 :image (RegularShape. #js {:radius (/ population-grid-radius resolution)
                                            :points 4
                                            :angle (/ js/Math.PI 4)
                                            :fill (Fill. #js {:color (->rgba color dens)})
                                            :stroke hover-stroke})})))

(def school-colors
  {"Peruskoulut"
   {:name "Peruskoulut" :color "#C17B0D"}
   "Peruskouluasteen erityiskoulut"
   {:name "Peruskouluasteen erityiskoulut" :color "#C2923E"}
   "Lukiot"
   {:name "Lukiot" :color "#4A69C2"}
   "Perus- ja lukioasteen koulut"
   {:name "Perus- ja lukioasteen koulut" :color "#0D3BC1"}
   "Varhaiskasvatusyksikkö"
   {:name "Varhaiskasvatusyksikkö" :color "#ff40ff"}})

(defn school-style [f _resolution]
  (let [color (:color (get school-colors (.get f "type")))]
    (->school-style {:color color :width 24 :height 24})))

(defn school-hover-style [f _resolution]
  (let [color (:color (get school-colors (.get f "type")))]
    (->school-style {:color color :width 24 :height 24 :hover? true})))

(def diversity-base-color "#9D191A")
(def transparent "rgba(0,0,0,0.25)")

(def diversity-stroke "#0D3BC1")
(def diversity-hover-stroke (-> diversity-stroke
                                gcolor/hexToRgb
                                (gcolor/lighten 0.2)
                                gcolor/rgbArrayToHex))

(def diversity-colors
  (into {}
        (for [n (range 30)]
          [(- (dec 30) n)
           (-> diversity-base-color
               gcolor/hexToRgb
               (gcolor/lighten (/ n 30))
               gcolor/rgbArrayToHex)])))

(def diversity-colors-alpha
  (into {}
        (for [n (range 30)]
          [(- (dec 30) n)
           (-> diversity-base-color
               gcolor/hexToRgb
               (gcolor/lighten (/ n 30))
               gcolor/rgbArrayToHex
               (->rgba 0.7))])))

(comment
  (sort-by first diversity-colors)
  (reverse (range 30)))

(defn diversity-grid-style
  [f resolution]
  (let [diversity-idx (.get f "diversity_idx")
        color (get diversity-colors diversity-idx diversity-base-color)]
    (Style. #js {:stroke (Stroke. #js {:width 3
                                       :color color})
                 :fill (Fill. #js {:color color})
                 :image (RegularShape. #js {:radius (/ population-grid-radius resolution)
                                            :points 4
                                            :angle (/ js/Math.PI 4)
                                            :fill (Fill. #js {:color color})
                                            :stroke (Stroke. #js {:color "blue"
                                                                  :width 1})})})))

(defn diversity-grid-hover-style [f resolution]
  (let [diversity-idx (.get f "diversity_idx")
        color (get diversity-colors diversity-idx diversity-base-color)]
    (Style. #js {:stroke (Stroke. #js {:width 3
                                       :color color})
                 :fill (Fill. #js {:color color})
                 :image (RegularShape. #js {:radius (/ population-grid-radius resolution)
                                            :points 4
                                            :angle (/ js/Math.PI 4)
                                            :fill (Fill. #js {:color color})
                                            :stroke (Stroke. #js {:color "blue"
                                                                  :width 2})})})))

(defn diversity-area-style [f _resolution]
  (let [diversity-idx (js/Math.round (.get f "population-weighted-mean"))
        fill-color (get diversity-colors-alpha diversity-idx transparent)]
    (Style. #js {:stroke (Stroke. #js {:width 3
                                       :color "#0D3BC1"})
                 :fill (Fill. #js {:color fill-color})})))

(defn diversity-area-hover-style [f _resolution]
  (let [diversity-idx (js/Math.round (.get f "population-weighted-mean"))
        fill-color (get diversity-colors-alpha diversity-idx transparent)]
    (Style. #js {:stroke (Stroke. #js {:width 5
                                       :color diversity-hover-stroke})
                 :fill (Fill. #js {:color fill-color})})))
