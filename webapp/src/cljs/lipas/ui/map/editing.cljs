(ns lipas.ui.map.editing
  (:require ["ol-ext/interaction/DrawHole$default" :as DrawHole]
            ["ol/Feature$default" :as Feature]
            ["ol/events/condition" :as events-condition]
            ["ol/extent" :as extent]
            ["ol/geom/Polygon$default" :as Polygon]
            ["ol/interaction/Draw$default" :as Draw]
            ["ol/interaction/Interaction$default" :as Interaction]
            ["ol/interaction/Modify$default" :as Modify]
            ["ol/interaction/Select$default" :as Select]
            ["ol/interaction/Snap$default" :as Snap]
            ["ol/proj" :as proj]
            [lipas.distance :as distance]
            [lipas.polygon-checks :as polygon-checks]
            [lipas.route-join :as route-join]
            [lipas.ui.map.events :as events]
            [lipas.ui.map.styles :as styles]
            [lipas.ui.map.utils :as map-utils]
            [lipas.ui.utils :refer [==>] :as utils]
            [re-frame.core :as rf]))

(defn clear-edits!
  [{:keys [layers] :as map-ctx}]
  (let [^js layer (-> layers :overlays :edits)]
    (-> layer .getSource .clear)
    map-ctx))

;; The snap interaction must be added after the Modify and Draw
;; interactions in order for its map browser event handlers to be
;; fired first. Its handlers are responsible of doing the snapping.
(defn enable-snapping!
  [{:keys [^js lmap layers] :as map-ctx}]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        snap (Snap. #js {:source source
                         :pixelTolerance 5})]
    (.addInteraction lmap snap)
    (assoc-in map-ctx [:interactions :snap] snap)))

(defn- hole-at
  "The hole of `features` at `coord`, as {:feature :ring-idx :geom}, or nil.
  The smallest one, when an area inside a hole has a hole of its own."
  [features coord]
  (->> (for [^js f features
             :let [^js geom (.getGeometry f)]
             :when (= "Polygon" (.getType geom))
             ;; ring 0 is the area's outer edge
             ring-idx (range 1 (.getLinearRingCount geom))
             :let [hole (Polygon. #js [(.getCoordinates (.getLinearRing geom ring-idx))])]
             :when (.intersectsCoordinate hole coord)]
         {:feature f :ring-idx ring-idx :geom hole})
       (sort-by (fn [{:keys [^js geom]}] (.getArea geom)))
       first))

(defn- delete-target
  "What a click at the map event `e` would delete: a hole, as `hole-at`
  gives it, or a whole feature, as {:feature :geom}. An area inside a hole
  goes before the hole, and the hole before the edge of the area it is in."
  [^js layer ^js e]
  (let [coord (.-coordinate e)
        ;; topmost first
        hits (.getFeaturesAtPixel (.-map e) (.-pixel e)
                                  #js {:layerFilter #(identical? layer %)})
        ->target (fn [^js f] {:feature f :geom (.getGeometry f)})]
    (or (some (fn [^js f]
                (let [^js geom (.getGeometry f)]
                  (when (and (= "Polygon" (.getType geom))
                             (.intersectsCoordinate geom coord))
                    (->target f))))
              hits)
        (hole-at (.getFeatures (.getSource layer)) coord)
        (some-> (first hits) ->target))))

(defn enable-delete!
  "A click deletes a whole feature, or fills the hole it is in, after a
  confirmation. What it would delete is shown in red."
  [{:keys [^js lmap layers] :as map-ctx} on-delete]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        interaction
        (map-utils/->overlay-interaction
          {:style styles/delete-target-style
           :on-event
           (fn [^js e ^js overlay-source]
             (when (#{"pointermove" "singleclick"} (.-type e))
               (let [{:keys [^js feature ^js geom ring-idx] :as target} (delete-target layer e)]
                 (.clear overlay-source)
                 (when target
                   (.addFeature overlay-source (Feature. (.clone geom))))
                 (when (and target (= "singleclick" (.-type e)))
                   (==> [(if ring-idx
                           ::events/confirm-remove-hole
                           ::events/confirm-remove-segment)
                         (fn []
                           (.clear overlay-source)
                           (if ring-idx
                             (let [^js area (.getGeometry feature)]
                               (.setCoordinates area (.filter (.getCoordinates area)
                                                              (fn [_ring i] (not= i ring-idx)))))
                             (.removeFeature source feature))
                           (on-delete (map-utils/->geoJSON-clj (.getFeatures source))))]))))
             true)})]
    (.addInteraction lmap interaction)
    (assoc-in map-ctx [:interactions :delete] interaction)))

(defn enable-splitting!
  "A click cuts a line in two. `on-split` is called with the geometries and
  with which part became which (see `lipas.route-parts`)."
  [{:keys [^js lmap layers] :as map-ctx} geoms on-split]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        _ (.clear source)
        features (-> geoms clj->js map-utils/->ol-features)
        _ (.addFeatures source features)
        split (Select. #js {:layers #js [layer]
                            :style styles/hover-style})]
    (.addInteraction lmap split)
    (.on split "select"
         (fn [^js e]
           (let [^js f (first (.-selected e))
                 euref (.. e -mapBrowserEvent -coordinate)
                 wgs (proj/toLonLat euref "EPSG:3067")
                 halves (some-> f (map-utils/split-at-coords wgs))]
             (.clear (.getFeatures split))
             (when halves
               ;; in the place of the one that was split
               (let [fs (into-array (mapcat #(if (identical? f %) halves [%]) (.getFeatures source)))]
                 (.clear source)
                 (.addFeatures source fs)
                 (on-split (map-utils/->geoJSON-clj (.getFeatures source))
                           {(.getId f) (mapv (fn [^js half] (.getId half)) halves)}))))))
    (-> map-ctx
        map-utils/enable-edits-hover!
        (assoc-in [:interactions :split] split))))

(defn enable-highlighting!
  [{:keys [layers] :as map-ctx}
   {:keys [selected-features]}]
  (let [^js edits-layer (-> layers :overlays :edits)
        edits-source (.getSource edits-layer)
        ^js highlights-layer (-> layers :overlays :highlights)
        highlights-source (.getSource highlights-layer)]

    #_(println "ENABLE HIGHLIGHTING")

    (-> highlights-source .clear)

    (doseq [fid selected-features]
      (when-let [f (.getFeatureById edits-source fid)]
        (.addFeature highlights-source (.clone f))))

    (-> map-ctx
        #_(map-utils/enable-edits-hover!))))

(def ^:private same-spot-px
  "Clicks this close to each other, in pixels, are on the same spot."
  5)

(defn start-drawing-hole!
  [{:keys [^js lmap layers] :as map-ctx} on-modifyend]
  (let [^js layer (-> layers :overlays :edits)
        draw-hole (DrawHole. #js {:layers #js [layer]
                                   ;; as in start-drawing!
                                  :snapTolerance same-spot-px})
        source (.getSource layer)]
    (.addInteraction lmap draw-hole)
    (.on draw-hole "drawend"
         (fn [_]
           (on-modifyend (map-utils/->geoJSON-clj (.getFeatures source)))))
    (assoc-in map-ctx [:interactions :draw-hole] draw-hole)))

(defn start-editing!
  [{:keys [^js lmap layers] :as map-ctx} geoJSON-feature on-modifyend]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        _ (.clear source)
        features (-> geoJSON-feature clj->js map-utils/->ol-features)
        _ (.addFeatures source features)
        modify (Modify. #js {:source source})
        hover (Select. #js {:layers #js [layer]
                            :style #js [styles/editing-hover-style styles/vertices-style]
                            :condition (fn [^js evt]
                                             ;; Without this check modify
                                             ;; control doesn't work properly
                                             ;; and linestrings / polygons
                                             ;; can't be edited
                                         (if (.-dragging evt)
                                           false
                                           (events-condition/pointerMove evt)))})]

    (.addInteraction lmap modify)
    (.addInteraction lmap hover)

    (.on modify "modifyend"
         (fn [_]

           (let [fixed (-> source .getFeatures map-utils/fix-features)]

             (.clear source)
             (.addFeatures source fixed)

             (-> source
                 .getFeatures
                 map-utils/->geoJSON-clj
                 on-modifyend))))

    (-> map-ctx
        (assoc-in [:interactions :modify] modify)
        (assoc-in [:interactions :hover] hover)
        ;;(map-utils/fit-to-extent! (.getExtent source))
        enable-snapping!)))

(defn start-editing-site!
  [{:keys [layers] :as map-ctx} lipas-id geoms on-modifyend]
  (let [^js layer (-> layers :overlays :vectors)
        source (.getSource layer)
        features (map-utils/find-features-by-lipas-id map-ctx lipas-id)
        geoms (map-utils/strip-z geoms)]
    ;; Remove from original source so we won't display duplicate when
    ;; feature is added to :edits layer.
    (.forEach features
              (fn [f]
                (.removeFeature source f)))
    (start-editing! map-ctx geoms on-modifyend)))

(defn- sketch-clicks
  "The positions clicked so far for the feature Draw is drawing. Its
  geometry also has the pointer position, and a polygon's the closing one."
  [^js sketch]
  (let [geom (.getGeometry sketch)
        coords (js->clj (.getCoordinates geom))]
    (case (.getType geom)
      "Polygon" (drop-last 2 (first coords))
      "LineString" (drop-last 1 coords)
      [])))

(def ^:private finishable-points
  "Distinct points a feature needs before a double-click may finish it."
  {"Polygon" 3 "LineString" 2})

(defn- on-spot? [^js lmap ^js px coord]
  (let [^js p (.getPixelFromCoordinate lmap (clj->js coord))]
    (<= (Math/hypot (- (aget p 0) (aget px 0)) (- (aget p 1) (aget px 1)))
        same-spot-px)))

(defn- double-click-zoom
  "An interaction that makes a double-click on one spot zoom in while
  drawing, as it does elsewhere on the map, when the feature drawn so far
  would have too few distinct points to be finished. Otherwise Draw takes the
  double-click and finishes the feature, as before. Draw swallows
  double-clicks, so people trying to zoom kept adding points on the same
  spot, until the fourth one finished a polygon without area (2026-11,
  lipas-ids 621743-621746).

  OpenLayers calls any two clicks within 250 ms a double-click, wherever
  they are: two quick clicks on different spots place two points, as before.

  Must be added after `draw`, so that it sees the event first."
  [^js draw sketch geom-type]
  (Interaction.
    #js {:handleEvent
         (fn [^js e]
           (let [^js s @sketch]
             (if-not (and s (= "dblclick" (.-type e)))
               true
               (let [^js lmap (.-map e)
                     clicks (vec (sketch-clicks s))
                     ;; the double-click's own clicks: the last ones, on its spot
                     own (count (take-while #(on-spot? lmap (.-pixel e) %) (reverse clicks)))
                     before (subvec clicks 0 (- (count clicks) own))]
                 (if (and (>= own 2)
                          (< (inc (count (distinct before)))
                             (finishable-points geom-type 2)))
                   (let [^js view (.getView lmap)]
                     ;; Drop the points the double-click added; Draw aborts
                     ;; the sketch when no point is left.
                     (dotimes [_ own]
                       (.removeLastPoint draw))
                     ;; At the maximum zoom, animating would only pan.
                     (when (< (.getZoom view) (.getMaxZoom view))
                       (.animate view #js {:zoom (inc (.getZoom view))
                                           :anchor (.-coordinate e)
                                           :duration 250}))
                     false)
                   true)))))}))

(defn- drawing-keys
  "Backspace removes the last point of the feature being drawn, Esc drops
  the feature."
  [^js draw]
  (fn [^js e]
    (when-not (map-utils/editable-target? e)
      (case (.-key e)
        "Backspace" (do (.preventDefault e)
                        (.removeLastPoint draw))
        "Escape" (.abortDrawing draw)
        nil))))

(defn- polygon-problem
  "Why the polygon `f` just drawn is broken, or nil (see lipas.polygon-checks)."
  [^js f]
  (-> (map-utils/->geoJSON-clj #js [f])
      (get-in [:features 0 :geometry :coordinates])
      polygon-checks/problem))

(defn start-drawing!
  [{:keys [^js lmap layers]
    :as map-ctx} geom-type on-draw-end]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        ;; No :source, so that Draw doesn't add what it draws: drawend
        ;; decides, and leaves out broken polygons.
        ;; A click this close to the last point (or a polygon's first one)
        ;; finishes the feature. 0 would mean OpenLayers' default, 12 px,
        ;; which ended drawings when points were placed close to each other.
        draw (Draw. #js {:snapTolerance same-spot-px
                         :type geom-type})
        sketch (atom nil)
        on-key (drawing-keys draw)
        sketch-done! (fn [_]
                       (reset! sketch nil)
                       (.removeEventListener js/document "keydown" on-key))
        double-click (double-click-zoom draw sketch geom-type)]

    (.addInteraction lmap draw)
    (.addInteraction lmap double-click)
    (.on draw "drawstart"
         (fn [^js e]
           (reset! sketch (.-feature e))
           (.addEventListener js/document "keydown" on-key)))
    ;; Also fires when the interaction is removed mid-sketch.
    (.on draw "drawabort" sketch-done!)
    (.on draw "drawend"
         (fn [^js e]
           (sketch-done! e)
           (let [f (.-feature e)]
             (if-let [problem (when (= "Polygon" geom-type) (polygon-problem f))]
               ;; Clicks, not an area: say so, and keep drawing.
               (==> [::events/polygon-not-added problem])
               (let [_ (.setId f (str (random-uuid)))
                     fs (.getFeatures source)
                     _ (.push fs f)
                     fixed (map-utils/fix-features fs)]

                 (.clear source)
                 (.addFeatures source fixed)

                 (-> source
                     .getFeatures
                     map-utils/->geoJSON-clj
                     on-draw-end))))))

    (-> map-ctx
        (assoc-in [:interactions :draw] draw)
        (assoc-in [:interactions :draw-double-click] double-click)
        map-utils/clear-markers!
        enable-snapping!)))

(defn refresh-edits!
  [{:keys [layers] :as map-ctx}
   {:keys [lipas-id geoms]}]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        features (-> geoms clj->js map-utils/->ol-features)]

    ;; Remove existing features
    (doseq [f (.getFeatures source)]
      (.removeFeature source f))

    ;; Add geoms from props
    (.addFeatures source features)
    (==> [::events/update-geometries lipas-id geoms])
    (==> [:lipas.ui.map.events/continue-editing])
    (map-utils/fit-to-extent! map-ctx (.getExtent source))))

(defn simplify-edits!
  [{:keys [layers] :as map-ctx}
   {:keys [geoms simplify]}]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        tolerance (map-utils/simplify-scale (:tolerance simplify))
        geoms (map-utils/simplify geoms tolerance)
        features (-> geoms clj->js map-utils/->ol-features)]

    ;; Remove existing features
    (doseq [f (.getFeatures source)]
      (.removeFeature source f))

    ;; Add geoms from props
    (.addFeatures source features)

    map-ctx))

(defn set-view-only-edit-mode!
  [{:keys [layers] :as map-ctx} {:keys [geoms]}]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        _ (.clear source)
        features (-> geoms clj->js map-utils/->ol-features)]

    (.addFeatures source features)

    map-ctx))

;; Joining two parts of a route ;;

(defn- join-overlay-features
  "What joining the selected parts would make: the parts in their own
  colours, and the straight line needed between them."
  [geoms {first-id :first :keys [choices locale]}
   {:keys [first-coords second-coords first-to-second? details joint gap-m] :as preview}]
  (let [props #(:properties (route-join/feature geoms %))
        direction (some #(when (= :travel-direction (:key %)) %) details)
        ->line (fn [coords travel-direction style]
                 (doto (map-utils/->ol-feature
                         (clj->js {:type "Feature"
                                   :geometry {:type "LineString" :coordinates coords}
                                   :properties {:travel-direction travel-direction}}))
                   (.setStyle style)))
        ->part (fn [part number coords joined-end]
                 (->line coords
                         (if direction
                           (get direction (get choices :travel-direction part))
                           (:travel-direction (props first-id)))
                         (styles/join-part-style-fn part number joined-end)))]
    (if preview
      (cond-> [(->part :first 1 first-coords (if first-to-second? :end :start))
               (->part :second 2 second-coords (if first-to-second? :start :end))]
        (pos? gap-m)
        (conj (->line joint nil (.concat (styles/measured-line-styles #js [8 6])
                                         #js [(styles/length-label-style
                                                (distance/length-label gap-m locale) true)]))))
      (when-let [f (route-join/feature geoms first-id)]
        [(->line (-> f :geometry :coordinates)
                 (-> f :properties :travel-direction)
                 (styles/join-part-style-fn :first 1 nil))]))))

(def join-panel-id "join-panel")
(def drawer-id "map-drawer")

(def min-map-width-beside-join-panel
  "On narrower screens the map is seen below the panel."
  280)

(defn- covered-until
  "How far from its left edge the map is covered by the element `id`."
  [^js lmap id]
  (let [^js area (.getBoundingClientRect (.getTargetElement lmap))
        ^js element (some-> (.getElementById js/document id) .getBoundingClientRect)]
    (if (and element
             ;; the drawer is above the map when it's closed
             (< (.-top area) (.-bottom element)))
      (max 0 (- (.-right element) (.-left area)))
      0)))

(defn- show-joint!
  "Moves the map to the place where two parts would be joined, unless it is
  already in view beside the panel (join-views/panel), or below it on a
  narrow screen."
  [{:keys [^js lmap] :as map-ctx} {:keys [joint]}]
  (let [[width height] (.getSize lmap)
        panel-right (covered-until lmap join-panel-id)
        [top right bottom left :as padding]
        (if (<= min-map-width-beside-join-panel (- width panel-right))
          [80 60 100 (+ 40 panel-right)]
          [(* 0.65 height) 40 100 (+ 40 (covered-until lmap drawer-id))])
        coords (map #(map-utils/wgs84->epsg3067 (clj->js (take 2 %))) joint)
        in-view? (fn [coord]
                   (let [[x y] (.getPixelFromCoordinate lmap coord)]
                     (and (< left x (- width right))
                          (< top y (- height bottom)))))]
    (if (every? in-view? coords)
      map-ctx
      (map-utils/fit-to-extent! map-ctx
                                (extent/boundingExtent (into-array coords))
                                {:padding padding :maxZoom 14}))))

(defn set-joining-mode!
  "Clicks select the parts to join; the rest is up to join-views/panel."
  [{:keys [^js lmap layers] :as map-ctx} {:keys [geoms join] :as mode}]
  (let [^js layer (-> layers :overlays :edits)
        preview (route-join/preview geoms (:first join) (:second join))
        parts (juxt :first :second)
        interaction
        (map-utils/->overlay-interaction
          {:features (join-overlay-features geoms join preview)
           :on-event
           (fn [^js e _]
             (when (= "singleclick" (.-type e))
               (when-let [^js f (first (.getFeaturesAtPixel
                                         (.-map e) (.-pixel e)
                                         #js {:hitTolerance 5
                                              :layerFilter #(identical? layer %)}))]
                 (==> [::events/select-join-part (.getId f)])))
             true)})]
    (.addInteraction lmap interaction)
    (-> map-ctx
        (set-view-only-edit-mode! mode)
        map-utils/enable-edits-hover!
        (assoc-in [:interactions :join] interaction)
        (cond->
          (and preview (not= (parts join) (parts (-> map-ctx :mode :join))))
          (show-joint! preview)))))

;; Adding new feature collection ;;

(defn set-adding-mode!
  [map-ctx {:keys [problems geoms geom-type undo-geoms] :as mode}]
  (let [map-ctx (-> map-ctx
                    map-utils/clear-interactions!
                    map-utils/clear-problems!
                    map-utils/enable-marker-hover!
                    (map-utils/show-problems! problems))
        on-modify (fn [f] (==> [::events/update-new-geom f]))
        old-sm (-> map-ctx :mode :sub-mode)]
    (case (:sub-mode mode)
      :drawing (start-drawing! map-ctx geom-type
                               (fn [f] (==> [::events/new-geom-drawn f])))
      :editing (-> map-ctx
                   (cond->
                     (nil? old-sm) (map-utils/fit-to-fcoll! geoms))
                   (start-editing! geoms on-modify))
      ;; Undoing comes back to these modes: draw the geoms anew
      :deleting (-> map-ctx
                    (set-view-only-edit-mode! mode)
                    (enable-delete! on-modify))
      :drawing-hole (-> map-ctx
                        (set-view-only-edit-mode! mode)
                        (start-drawing-hole! on-modify))
      :splitting (enable-splitting! map-ctx geoms (fn [f became]
                                                    (==> [::events/update-new-geom f became])))
      :joining (set-joining-mode! map-ctx mode)
      :simplifying (simplify-edits! map-ctx mode)
      :undo (or (==> [::events/undo-done "new" undo-geoms]) map-ctx)
      ;; back to :editing, which draws the geoms anew
      :importing (do (==> [::events/imported-geoms-shown])
                     (map-utils/fit-to-fcoll! map-ctx geoms))
      :finished (map-utils/show-feature! map-ctx geoms))))

(defn update-adding-mode!
  [map-ctx {:keys [problems] :as mode}]
  (let [old-mode (:mode map-ctx)
        map-ctx (-> map-ctx
                    map-utils/clear-problems!
                    (map-utils/show-problems! problems))]

    (cond-> map-ctx
      (or (not= (:sub-mode mode) (:sub-mode old-mode))
          (= :joining (:sub-mode mode)))
      (set-adding-mode! mode)

      (= :simplifying (:sub-mode mode))
      (simplify-edits! mode))))

;; Editing existing feature collection ;;

(defn continue-editing!
  [{:keys [layers] :as map-ctx} on-modifyend]
  (let [^js layer (-> layers :overlays :edits)
        fs (-> layer .getSource .getFeatures map-utils/->geoJSON-clj)]
    (-> map-ctx
        clear-edits!
        (start-editing! fs on-modifyend))))

(defn undo-edits!
  [{:keys [layers] :as map-ctx}
   {:keys [lipas-id undo-geoms]}]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        features (-> undo-geoms clj->js map-utils/->ol-features)]

    (doseq [f (.getFeatures source)]
      (.removeFeature source f))

    (.addFeatures source features)
    (==> [::events/undo-done lipas-id undo-geoms])
    map-ctx))

(defn set-travel-direction-edit-mode!
  [{:keys [layers ^js lmap] :as map-ctx} {:keys [geoms]}]
  (let [^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        _ (.clear source)
        features (-> geoms clj->js map-utils/->ol-features)
        hover (Select. #js {:layers #js [layer]
                            :condition events-condition/pointerMove
                            :style styles/line-direction-hover-style-fn})
        select (Select. #js {:layers #js [layer]
                             :style styles/line-direction-hover-style-fn})]

    (.on select "select" (fn [^js e]
                           (let [selected (.-selected e)]
                             (when (not-empty selected)
                               (let [^js f (first selected)
                                     fid (.getId f)
                                     lipas-id (.get f "lipas-id")]
                                 (==> [::events/toggle-travel-direction lipas-id fid]))))))

    (.addInteraction lmap hover)
    (.addInteraction lmap select)

    (doseq [^js f features]
      (.setStyle f styles/line-direction-style-fn))

    (.addFeatures source features)

    (-> map-ctx
        (assoc-in [:interactions :travel-direction-select] select)
        (assoc-in [:interactions :travel-direction-hover] hover))))

(defn set-route-part-difficulty-edit-mode
  [{:keys [layers ^js lmap] :as map-ctx} {:keys [geoms]}]
  (let [tr #_(:translator @db/app-db) (constantly :fi)
        ^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        _ (.clear source)
        features (-> geoms clj->js map-utils/->ol-features)
        hover (Select. #js {:layers #js [layer]
                            :condition events-condition/pointerMove
                            :style (fn [feature]
                                     (styles/route-part-difficulty-style-fn feature tr true false))})
        select (Select. #js {:layers #js [layer]
                             :style (fn [feature]
                                      (styles/route-part-difficulty-style-fn feature tr true true))})

        popup-overlay (-> map-ctx :overlays :popup)]

    (.on select "select" (fn [^js e]
                           (let [selected (.-selected e)]
                             (if (seq selected)
                               (let [^js f (first selected)
                                     fid (.getId f)
                                     lipas-id (.get f "lipas-id")
                                     coords (.. f (getGeometry) (getCoordinateAt 0.5))]
                                 ;; TODO: Store the pos also to re-frame and control OL popup pos from React
                                 (.setPosition popup-overlay coords)
                                 (rf/dispatch [::events/show-popup
                                               {:type :route-part-difficulty
                                                :placement "top"
                                                :data {:lipas-id lipas-id
                                                       :fid fid}}]))
                               ;; Close popup on clicks outside of the Feature
                               (rf/dispatch [::events/show-popup nil])))))

    (.addInteraction lmap hover)
    (.addInteraction lmap select)

    (doseq [^js f features]
      (.setStyle f (fn [f]
                     (styles/route-part-difficulty-style-fn f tr false false))))

    (.addFeatures source features)

    (-> map-ctx
        (assoc-in [:interactions :route-part-difficulty-select] select)
        (assoc-in [:interactions :route-part-difficulty-hover] hover))))

(defn set-itrs-segment-edit-mode
  [{:keys [layers ^js lmap] :as map-ctx} {:keys [geoms]}]
  (let [tr #_(:translator @db/app-db) (constantly :fi)
        ^js layer (-> layers :overlays :edits)
        source (.getSource layer)
        _ (.clear source)
        features (-> geoms clj->js map-utils/->ol-features)
        hover (Select. #js {:layers #js [layer]
                            :condition events-condition/pointerMove
                            :style (fn [feature]
                                     (styles/itrs-segment-style-fn feature tr true false))})
        select (Select. #js {:layers #js [layer]
                             :style (fn [feature]
                                      (styles/itrs-segment-style-fn feature tr true true))})

        popup-overlay (-> map-ctx :overlays :popup)]

    (.on select "select" (fn [^js e]
                           (let [selected (.-selected e)]
                             (if (seq selected)
                               (let [^js f (first selected)
                                     fid (.getId f)
                                     lipas-id (.get f "lipas-id")
                                     coords (.. f (getGeometry) (getCoordinateAt 0.5))]
                                 ;; TODO: Store the pos also to re-frame and control OL popup pos from React
                                 (.setPosition popup-overlay coords)
                                 (rf/dispatch [::events/show-popup
                                               {:type :itrs-segment
                                                :placement "top"
                                                :data {:lipas-id lipas-id
                                                       :fid fid}}]))
                               ;; Close popup on clicks outside of the Feature
                               (rf/dispatch [::events/show-popup nil])))))

    (.addInteraction lmap hover)
    (.addInteraction lmap select)

    (doseq [^js f features]
      (.setStyle f (fn [f]
                     (styles/itrs-segment-style-fn f tr false false))))

    (.addFeatures source features)

    (-> map-ctx
        (assoc-in [:interactions :itrs-segment-select] select)
        (assoc-in [:interactions :itrs-segment-hover] hover))))

(defn set-editing-mode!
  ([map-ctx mode]
   (set-editing-mode! map-ctx mode false))
  ([map-ctx {:keys [lipas-id geoms geom-type sub-mode problems] :as
             mode} continue?]
   #_(println "SET EDITING MODE " (:sub-mode mode))
   (let [map-ctx (-> map-ctx
                     map-utils/clear-interactions!
                     map-utils/clear-problems!
                     map-utils/clear-population!
                     map-utils/clear-highlights!
                     map-utils/enable-marker-hover!)
         on-modifyend (fn [f]
                        (==> [::events/update-geometries lipas-id f])
                        ;; Switching back to normal :editing mode here was
                        ;; disabled; kept as a note in case it's revisited:
                        ;; (when (#{:drawing :drawing-hole :deleting :splitting} sub-mode)
                        ;;   (==> [::events/continue-editing lipas-id :editing geom-type]))
                        )]
     (case sub-mode
       :view-only (set-view-only-edit-mode! map-ctx mode)
       :drawing (start-drawing! map-ctx geom-type on-modifyend)
       :drawing-hole (start-drawing-hole! map-ctx on-modifyend) ; For polygons
       :editing (if continue?
                  (-> map-ctx
                      (continue-editing! on-modifyend)
                      (map-utils/show-problems! problems)
                      (enable-highlighting! mode))
                  (-> map-ctx
                      (start-editing-site! lipas-id geoms on-modifyend)
                      (map-utils/show-problems! problems)
                      (enable-highlighting! mode)))
       :deleting (-> map-ctx
                         ;;(continue-editing! on-modifyend)
                     (enable-delete! on-modifyend))
       :splitting (-> map-ctx
                      (enable-splitting! geoms (fn [f became]
                                                 (==> [::events/update-geometries lipas-id f became]))))
       :joining (set-joining-mode! map-ctx mode)
       :undo (undo-edits! map-ctx mode)
       :importing (refresh-edits! map-ctx mode)
       :simplifying (simplify-edits! map-ctx mode)
       :selecting (-> map-ctx
                      (enable-highlighting! mode))
       :travel-direction (-> map-ctx
                             (set-travel-direction-edit-mode! mode))
       :route-part-difficulty (-> map-ctx
                                  (set-route-part-difficulty-edit-mode mode))
       :itrs-segment (-> map-ctx
                         (set-itrs-segment-edit-mode mode))
       (do
         (js/console.warn "Unknown sub-mode: " sub-mode)
         map-ctx)))))

(defn update-editing-mode!
  [map-ctx {:keys [problems] :as mode}]
  #_(println "UPDATE EDITING MODE " (:sub-mode mode))
  (let [old-mode (:mode map-ctx)
        map-ctx (-> map-ctx
                    (enable-highlighting! mode)
                    map-utils/clear-problems!
                    (map-utils/show-problems! problems))]
    #_(println "mode" (:name mode))
    #_(println "submode" (:sub-mode mode))
    (cond
      (= :simplifying (:sub-mode mode))
      (simplify-edits! map-ctx mode)

      (= :selecting (:sub-mode mode))
      (-> map-ctx
          (set-editing-mode! mode))

      (= :simplifying (:sub-mode old-mode))
      (-> map-ctx
          (refresh-edits! mode)
          (set-editing-mode! mode :continue))

      (#{:travel-direction :joining} (:sub-mode mode))
      (set-editing-mode! map-ctx mode)

      (= :route-part-difficulty (:sub-mode mode))
      (-> map-ctx
          (set-editing-mode! mode))

      (= :itrs-segment (:sub-mode mode))
      (-> map-ctx
          (set-editing-mode! mode))

      (= (:sub-mode mode) (:sub-mode old-mode))
      map-ctx

      :else
      (set-editing-mode! map-ctx mode :continue))))
