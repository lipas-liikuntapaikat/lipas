(ns lipas.ui.map.utils
  "NOTE: make sure `lipas.ui.map.projection` is loaded first for the
  necessary side-effects to take effect.`"
  (:require ["@mapbox/togeojson" :as toGeoJSON]
            ["@turf/clean-coords$default" :as turf-clean-coords]
            ["@turf/combine$default" :as turf-combine]
            ["@turf/helpers" :refer [point]]
            ["@turf/kinks$default" :as turf-kinks]
            ["@turf/line-split$default" :as turf-line-split]
            ["@turf/meta" :as turf-meta]
            ["@turf/nearest-point-on-line$default" :as turf-nearest-point-on-line]
            ["@turf/simplify$default" :as turf-simplify]
            ["@turf/truncate$default" :as turf-truncate]
            ["ol/Feature$default" :as Feature]
            ["ol/events/condition" :as events-condition]
            ["ol/extent" :as extent]
            ["ol/format/GeoJSON$default" :as GeoJSON]
            ["ol/format/WKT$default" :as WKT]
            ["ol/geom/Circle$default" :as Circle]
            ["ol/interaction" :as interaction]
            ["ol/interaction/Interaction$default" :as Interaction]
            ["ol/layer/Vector$default" :as VectorLayer]
            ["ol/proj" :as proj]
            ["ol/source/Vector$default" :as VectorSource]
            ["shpjs" :as shp]
            [clojure.string :as str]
            [goog.array :as garray]
            [goog.string.path :as gpath]
            [lipas.schema.common :as common-schema]
            [lipas.ui.geom :as geom]
            [lipas.ui.map.projection] ;; Loaded for side-effects
            [lipas.ui.map.styles :as styles]
            [lipas.ui.utils :refer [==>] :as utils]
            [malli.core :as m]))

(def geoJSON (GeoJSON. #js {:dataProjection "EPSG:4326"
                            :featureProjection "EPSG:3067"}))

(def wkt (WKT. #js {:dataProjection "EPSG:4326"
                    :featureProjection "EPSG:3067"}))

(defn ->ol-features [geoJSON-features]
  (.readFeatures geoJSON geoJSON-features))

(defn ->ol-feature [geoJSON-feature]
  (.readFeature geoJSON geoJSON-feature))

(defn ->geoJSON [ol-features]
  (.writeFeaturesObject geoJSON ol-features))

(defn ->clj [x]
  (js->clj x :keywordize-keys true))

(defn- strip-nil-properties [feature]
  (cond-> feature
    (nil? (:properties feature)) (dissoc :properties)))

(defn ->geoJSON-clj [ol-features]
  (-> (->clj (->geoJSON ol-features))
      (update :features #(mapv strip-nil-properties %))))

(defn ->wkt [ol-feature]
  (.writeFeature wkt ol-feature))

(defn <-wkt [s]
  (.readFeature wkt s #js {:dataProjection "EPSG:4326"
                           :featureProjection "EPSG:3067"}))

(defn ->geom-coll [fcoll]
  {:type "GeometryCollection"
   :geometries (->> fcoll :features (map :geometry))})

(defn every-coord-in-wgs84-finland-bounds?
  [js-fcoll]
  (every? (fn [[lon lat]]
            (and (m/validate common-schema/map-wgs84-bounds-lon lon)
                 (m/validate common-schema/map-wgs84-bounds-lat lat)))
          (turf-meta/coordAll js-fcoll)))

(defn strip-null-geoms
  "Drops features that carry no geometry at all.

  Shapefiles may contain 'Null shape' records, which shpjs faithfully
  turns into features with a nil geometry. Turf reads `.type` off every
  geometry it visits, so a single such feature makes the whole
  collection blow up. Nothing downstream can do anything with a
  geometry-less feature anyway."
  [js-fcoll]
  (if-let [fs (aget js-fcoll "features")]
    (doto js-fcoll
      (aset "features" (garray/filter fs #(some? (aget % "geometry")))))
    js-fcoll))

(defn parse-dom [text]
  (let [parser (js/DOMParser.)]
    (.parseFromString parser text "text/xml")))

(defn- text->geoJSON [{:keys [file ext enc cb]}]
  (let [reader (js/FileReader.)
        cb (fn [e]
             (let [text (-> e .-target .-result)
                   parsed (condp = ext
                            "geojson" (js/JSON.parse text)
                            "json" (js/JSON.parse text)
                            "kml" (-> text parse-dom toGeoJSON/kml)
                            "gpx" (-> text parse-dom toGeoJSON/gpx))]
               (cb parsed)))]
    (set! (.-onload reader) cb)
    (.readAsText reader file enc)
    {}))

(defmulti file->geoJSON :ext)

(defmethod file->geoJSON "zip" [{:keys [file cb]}]
  (-> file .arrayBuffer (.then shp) (.then cb)))

(defmethod file->geoJSON "gpx" [params] (text->geoJSON params))
(defmethod file->geoJSON "kml" [params] (text->geoJSON params))
(defmethod file->geoJSON "json" [params] (text->geoJSON params))
(defmethod file->geoJSON "geojson" [params] (text->geoJSON params))
(defmethod file->geoJSON :default [params] {:unknown (:ext params)})

(defn parse-ext [file]
  (-> (or (aget file "name") "")
      gpath/extension
      str/lower-case))

(comment
  (def pf {:type "Feature"
           :geometry
           {:type "Point", :coordinates [25.635576 64.930784]}})

  (def lf {:type "LineString",
           :coordinates
           [[25.635078 64.9308]
            [25.635324 64.930785]
            [25.635576 64.930784]
            [25.635617 64.93085]]})

  (-> lf
      clj->js
      ->ol-feature
      ->wkt))

(defn simplify-scale
  "Scales given (natural) number to a usable simplification tolerance in
  degrees. The scale was found via experimentation.

  The tolerance is used as the Hausdorff distance parameter for
  Reimer-Douglas-Peucker simplification algorithm, where the tolerance
  is the maximum distance between the original and simplified curves.

  0.00001 degrees is between 4-6 meters in Finland's latitude."
  [n]
  (* 0.00001 n))

(defn simplify
  [fcoll tolerance]
  (-> fcoll
      clj->js
      (turf-simplify #js {:mutate true
                          :tolerance tolerance
                          :highQuality true})
      (->clj)))

(defn geom-coll->features [geom-coll]
  (->> geom-coll
       :geometries
       (map-indexed
         (fn [idx g]
           {:type "Feature"
            :geometry g
            :properties
            {:id (str (gensym))
             :name (str "geom-" (inc idx))}}))))

(defn normalize-geom-colls
  "Handles a special case where geometries are contained in a
  GeometryCollection. Normalizes geom coll into features with dummy
  props."
  [fcoll geom-type]
  (->> fcoll
       :features
       (filter (comp #{"GeometryCollection"} :type :geometry))
       (map :geometry)
       (mapcat geom-coll->features)
       (filter (comp #{geom-type} :type :geometry))
       (utils/index-by (comp :id :properties))))

(defn multi-geom->single-geoms
  [multi-geom geom-type props]
  (->> multi-geom
       :coordinates
       (map-indexed
         (fn [idx coords]
           {:type "Feature"
            :geometry
            {:type geom-type
             :coordinates coords}
            :properties
            (merge
              props
              {:id (str (gensym))}
              (when-let [s (:nimi props)]
                {:nimi (str s " osa " (inc idx))})
              (when-let [s (:name props)]
                {:name (str s " part " (inc idx))}))}))))

(defn normalize-multi-geoms
  "Makes an effort to convert multi-geoms into single geoms."
  [fcoll geom-type]
  (->> fcoll
       :features
       (filter (comp #{"MultiLineString" "MultiPolygon"} :type :geometry))
       (map (juxt :geometry :properties))
       (mapcat (fn [[g props]] (multi-geom->single-geoms g geom-type props)))
       (filter (comp #{geom-type} :type :geometry))
       (utils/index-by (comp :id :properties))))

(defn add-marker!
  [{:keys [layers] :as map-ctx} ^js f style]
  (let [^js marker-layer (-> layers :overlays :markers)]
    (.setStyle f style)
    (-> marker-layer .getSource (.addFeature f))
    map-ctx))

(defn show-address-marker!
  [map-ctx address]
  (let [f (.readFeature geoJSON (clj->js address))]
    (add-marker! map-ctx f styles/blue-marker-style)))

(defn show-elevation-marker!
  [map-ctx ^js elevation]
  (let [f (.readFeature geoJSON (point (.-coords elevation) elevation))]
    (add-marker! map-ctx f styles/blue-marker-style)))

(defn clear-problems! [{:keys [layers] :as map-ctx}]
  (let [^js marker-layer (-> layers :overlays :markers)]
    (-> marker-layer .getSource .clear))
  map-ctx)

(defn clear-population! [{:keys [layers] :as map-ctx}]
  (let [^js pop-layer (-> layers :overlays :population)]
    (-> pop-layer .getSource .clear))
  map-ctx)

(defn clear-highlights! [{:keys [layers] :as map-ctx}]
  (let [^js layer (-> layers :overlays :highlights)]
    (-> layer .getSource .clear))
  map-ctx)

(defn show-heatmap-hover-highlight!
  [{:keys [layers ^js view] :as map-ctx} coords]
  (let [^js layer (-> layers :overlays :highlights)
        source (.getSource layer)
        ;; Calculate radius based on current zoom level for better visual scaling
        ;; Higher zoom = smaller radius
        resolution (.getResolution view)
        radius (* 20 resolution) ; This will scale nicely with zoom
        feature (Feature. #js {:geometry (Circle. coords radius)})]
    ;; Clear previous highlights
    (.clear source)
    ;; Set the heatmap highlight style
    (.setStyle feature styles/heatmap-highlight-style)
    ;; Add new highlight
    (.addFeature source feature))
  map-ctx)

(defn show-problems!
  [map-ctx problems]
  (doseq [p (-> problems :data :features)]
    (let [f (.readFeature geoJSON (clj->js p))]
      (add-marker! map-ctx f styles/red-marker-style)))
  map-ctx)

;; Popups are rendered 'outside' OpenLayers by React so we need to
;; inform the outside world.
(defn clear-popup! [map-ctx]
  (==> [:lipas.ui.map.events/show-popup nil])
  map-ctx)

(defn update-geoms!
  [{:keys [layers] :as map-ctx} geoms]
  (let [^js vectors (-> layers :overlays :vectors)
        source (.getSource vectors)]

    ;; Remove existing features
    (.clear source)

    ;; Add new geoms
    (doseq [g geoms
            :let [fs (->ol-features g)]]
      (.addFeatures source fs))

    (assoc map-ctx :geoms geoms)))

(defn update-lois!
  [{:keys [layers] :as map-ctx} geoms]
  (let [^js lois (-> layers :overlays :lois)
        source (.getSource lois)]

    ;; Remove existing features
    (.clear source)

    ;; Add new geoms
    (doseq [g geoms
            :let [fs (->ol-features (clj->js g))]]
      (.addFeatures source fs))

    (assoc map-ctx :lois geoms)))

(defn set-basemap!
  [{:keys [layers] :as map-ctx} {:keys [opacity layer] :as _basemap}]
  (doseq [[k ^js v] (:basemaps layers)
          :let [visible? (= k layer)]]
    (.setOpacity v opacity)
    (.setVisible v visible?))
  map-ctx)

(defn set-overlays!
  [{:keys [layers] :as map-ctx} selected-overlays]
  (doseq [[k ^js v] (:overlays layers)
          :let [visible? (contains? selected-overlays k)]]
    (.setVisible v visible?))
  map-ctx)

(defn select-features!
  [{:keys [interactions] :as map-ctx} features]
  (let [^js select (-> interactions :select)]
    (doto (.getFeatures select)
      (.clear)
      (.extend features))
    map-ctx))

(defn unselect-features!
  [{:keys [interactions*] :as map-ctx}]
  (let [^js select (:select interactions*)]
    (-> select .getFeatures .clear))
  map-ctx)

(defn clear-markers! [{:keys [layers] :as map-ctx}]
  (let [^js marker-layer (-> layers :overlays :markers)]
    (-> marker-layer .getSource .clear))
  map-ctx)

(defn- enable-hover!
  [{:keys [^js lmap interactions*] :as map-ctx} k]
  (let [^js hover (k interactions*)]
    (-> hover .getFeatures .clear)
    (.addInteraction lmap hover)
    (assoc-in map-ctx [:interactions k] hover)))

(defn enable-vector-hover!
  [map-ctx]
  (enable-hover! map-ctx :vector-hover))

(defn enable-loi-hover!
  [map-ctx]
  (enable-hover! map-ctx :loi-hover))

(defn enable-marker-hover!
  [map-ctx]
  (enable-hover! map-ctx :marker-hover))

(defn enable-population-hover!
  [map-ctx]
  (enable-hover! map-ctx :population-hover))

(defn enable-schools-hover!
  [map-ctx]
  (enable-hover! map-ctx :schools-hover))

(defn enable-diversity-grid-hover!
  [map-ctx]
  (enable-hover! map-ctx :diversity-grid-hover))

(defn enable-diversity-area-hover!
  [map-ctx]
  (enable-hover! map-ctx :diversity-area-hover))

(defn enable-heatmap-hover!
  [map-ctx]
  (enable-hover! map-ctx :heatmap-hover))

(defn enable-edits-hover!
  [{:keys [^js lmap layers] :as map-ctx}]
  (let [layer (-> layers :overlays :edits)
        hover (interaction/Select. #js {:layers #js [layer]
                                        :style #js [styles/editing-hover-style styles/vertices-style]
                                        :condition events-condition/pointerMove})]
    (.addInteraction lmap hover)
    (assoc-in map-ctx [:interactions :edits-hover] hover)))

(defn editable-target?
  "Whether the keyboard event `e` belongs to a text field."
  [^js e]
  (let [^js t (.-target e)]
    (or (contains? #{"INPUT" "TEXTAREA" "SELECT"} (.-tagName t))
        (.-isContentEditable t))))

(defn ->overlay-interaction
  "An interaction with a layer of its own on top of the others, shown while
  the interaction is on the map. `features` are on it from the start.
  `on-event` gets each map event and the
  layer's source; the interactions below don't get the event if it returns
  false. `on-toggle`, if given, is called with true when the interaction is
  added to a map and with false when it is removed."
  [{:keys [style features on-event on-toggle]}]
  (let [source (VectorSource. #js {:features (into-array features)})
        layer (VectorLayer. #js {:source source
                                 :style style
                                 :updateWhileAnimating true
                                 :updateWhileInteracting true})
        interaction (Interaction. #js {:handleEvent (fn [e] (on-event e source))})]
    ;; OpenLayers calls this with the map, or with nil on removal
    (set! (.-setMap interaction)
          (fn [ol-map]
            (.call (.. Interaction -prototype -setMap) interaction ol-map)
            (.setMap layer ol-map)
            (when on-toggle (on-toggle (some? ol-map)))))
    interaction))

(defn enable-select!
  [{:keys [^js lmap interactions*] :as map-ctx}]
  (let [^js select (:select interactions*)]
    (-> select .getFeatures .clear)
    (.addInteraction lmap select)
    (assoc-in map-ctx [:interactions :select] select)))

(defn enable-diversity-area-select!
  [{:keys [^js lmap interactions*] :as map-ctx}]
  (let [^js select (:diversity-area-select interactions*)]
    (-> select .getFeatures .clear)
    (.addInteraction lmap select)
    (assoc-in map-ctx [:interactions :select] select)))

(defn find-feature-by-id
  [{:keys [layers]} fid]
  (let [^js layer (-> layers :overlays :vectors)
        source (.getSource layer)]
    (.getFeatureById source fid)))

(defn find-features-by-lipas-id
  [{:keys [layers]} lipas-id]
  (let [^js layer (-> layers :overlays :vectors)
        source (.getSource layer)
        res #js []]
    (.forEachFeature source
                     (fn [f]
                       (when (-> (.get f "lipas-id")
                                 (= lipas-id))
                         (.push res f))
                       ;; Iteration stops if truthy val is returned
                       ;; but we want to find all matching features so
                       ;; nil is returned.
                       nil))
    res))

(def finite? (complement infinite?))

(defn fit-to-extent!
  ([map-ctx extent]
   (fit-to-extent! map-ctx extent {}))
  ([{:keys [^js view ^js lmap] :as map-ctx} extent opts]
   (let [padding (or (-> map-ctx :mode :content-padding) #js [0 0 0 0])]
     (when (and view lmap (some finite? extent))
       (.fit view extent (clj->js
                           (merge
                             {:size (.getSize lmap)
                              :padding (clj->js padding)
                              :constrainResolution true}
                             opts))))
     map-ctx)))

(defn fit-to-features! [map-ctx fs opts]
  (let [^js f (first fs)
        ^js extent (-> f .getGeometry .getExtent)]
    (doseq [^js f (rest fs)]
      (extent/extend extent (-> f .getGeometry .getExtent)))
    (fit-to-extent! map-ctx extent opts)))

(defn fit-to-fcoll! [map-ctx fcoll]
  (let [fs (-> fcoll clj->js ->ol-features)]
    (fit-to-features! map-ctx fs {})))

(defn select-sports-site!
  ([map-ctx lipas-id]
   (select-sports-site! map-ctx lipas-id {}))
  ([map-ctx lipas-id fit-opts]
   (if-let [fs (not-empty (find-features-by-lipas-id map-ctx lipas-id))]
     (-> map-ctx
         (select-features! fs)
         (fit-to-features! fs fit-opts))
     (unselect-features! map-ctx))))

(defn update-center!
  [{:keys [^js view] :as map-ctx}
   {:keys [lon lat] :as center}]
  ;; TODO: Juho-later
  ;; By telling OL if the left side panel is open,
  ;; it can correctly take this into account when focusing on coordinates.
  ;; (set! (.-padding view) #js [0 0 0 530])
  (.setCenter view #js [lon lat])
  (assoc map-ctx :center center))

(defn update-zoom!
  [{:keys [^js view] :as map-ctx} zoom]
  (.setZoom view zoom)
  (assoc map-ctx :zoom zoom))

(defn show-feature!
  [{:keys [layers] :as map-ctx} geoJSON-feature]
  (let [^js vectors (-> layers :overlays :edits)
        source (.getSource vectors)
        fs (-> geoJSON-feature clj->js ->ol-features)]
    (.addFeatures source fs)
    map-ctx))

(defn clear-interactions!
  [{:keys [^js lmap interactions interactions*]
    :as map-ctx}]
  ;; Special treatment for 'singleton' interactions*. OpenLayers
  ;; doesn't treat 'copies' identical to original ones. Therefore we
  ;; need to pass the original ones explicitly.
  (doseq [v (vals (merge interactions interactions*))
          :when (some? v)]
    (.removeInteraction lmap v))

  (assoc map-ctx :interactions {}))

(defn refresh-select!
  [{:keys [interactions] :as map-ctx} lipas-id]
  (let [^js select (-> interactions :select)
        fs (find-features-by-lipas-id map-ctx lipas-id)]
    (doto (.getFeatures select)
      (.clear)
      (.extend fs))
    map-ctx))

(defn- ->splitter [fcoll]
  (let [fs (aget fcoll "features")]
    (case (count fs)
      1 (first fs)
      (-> fcoll
          turf-combine
          (aget "features" 0)))))

(defn- split-by-features [f kinks]
  (let [splitter (->splitter kinks)
        splitted (turf-line-split f splitter)]
    (garray/forEach (aget splitted "features")
                    (fn [f] (aset f "id" (str (random-uuid)))))
    splitted))

(defn split-at-coords
  "`ol-feature`, a line, cut in two at the point of it closest to `coords`,
  or nil if that is one of its ends. Both halves have all its properties,
  and the first one keeps its id."
  [^js ol-feature coords]
  (let [point #js {:type "Point" :coordinates coords}
        line (.writeFeatureObject geoJSON ol-feature)
        nearest (turf-nearest-point-on-line line point)
        halves (-> line
                   (split-by-features nearest)
                   ->ol-features)]
    (when (< 1 (count halves))
      (map-indexed (fn [idx ^js half]
                     (doto (.clone ol-feature)
                       (.setGeometry (.getGeometry half))
                       (.setId (if (zero? idx) (.getId ol-feature) (.getId half)))
                       ;; not that of the hover
                       (.setStyle nil)))
                   halves))))

(defn fix-kinks* [f]
  (let [kinks (turf-kinks f)]
    (if (-> kinks (aget "features") not-empty)
      (-> (split-by-features f kinks)
          (aget "features"))
      #js [f])))

(defn ->fcoll [fs]
  #js {:type "FeatureCollection"
       :features (clj->js fs)})

(defn fix-kinks [fcoll]
  (-> fcoll
      :features
      clj->js
      (garray/concatMap fix-kinks*)
      ->fcoll
      ->clj))

(defn find-kinks [fcoll]
  (-> fcoll
      :features
      clj->js
      (garray/concatMap #(-> % turf-kinks (aget "features")))
      ->fcoll
      ->clj))

(defn clean-coords-safe [f]
  (try
    (turf-clean-coords f)
    (catch js/Error _e)))

(defn strip-z [fcoll]
  (-> fcoll
      clj->js
      (turf-truncate #js {:coordinates 2 :mutate true})
      (aget "features")
      (garray/map clean-coords-safe)
      (garray/filter some?)
      ->fcoll
      ->clj))

(defn- polygon-vertices [f]
  (when (= "Polygon" (-> f :geometry :type))
    (sequence cat (-> f :geometry :coordinates))))

(defn- drop-touches
  "`kinks` without the points where a polygon's edge only touches a corner,
  e.g. a hole's corner on the outer edge. Nothing crosses there."
  [kinks fcoll]
  (if (empty? (:features kinks))
    kinks
    (let [vertices (into [] (mapcat polygon-vertices) (:features fcoll))
          ;; about 1 cm
          near? (fn [a b] (< (Math/abs (- a b)) 1e-7))
          touch? (fn [kink]
                   (let [[x y] (-> kink :geometry :coordinates)]
                     (some (fn [[vx vy]] (and (near? x vx) (near? y vy))) vertices)))]
      (update kinks :features #(into [] (remove touch?) %)))))

(defn find-problems [fcoll]
  (let [geom-type (-> fcoll :features first :geometry :type)]
    (when (#{"LineString" "Polygon"} geom-type)
      {:geom-type geom-type
       :kinks (drop-touches (find-kinks fcoll) fcoll)
       ;;:intersections (find-intersections fcoll)
       })))

(defn- feature-area [^js f]
  (let [^js geom (.getGeometry f)]
    (when (#{"Polygon" "MultiPolygon"} (.getType geom))
      (.getArea geom))))

(defn smallest-area-first
  "`features`, listed from the topmost down, with the ones the user most
  likely points at first: points and lines, then areas from the smallest up.
  A big area drawn on top would otherwise hide the small ones inside it."
  [features]
  (sort-by #(or (feature-area %) 0) features))

(defn fix-features [ol-features]
  ol-features)

;; Extracted to lipas.ui.geom (base module) so the assistant and site
;; forms can use them without pulling in the map closure. These aliases
;; exist for this namespace's internal callers — deprecated for new
;; code: require lipas.ui.geom directly.
(def calculate-length-km geom/calculate-length-km)
(def calculate-area-km2 geom/calculate-area-km2)
(def calculate-area-m2 geom/calculate-area-m2)
(def calculate-elevation-stats geom/calculate-elevation-stats)

(defn wgs84->epsg3067 [wgs84-coords]
  (let [proj (proj/get "EPSG:3067")]
    (proj/fromLonLat wgs84-coords proj)))

(defn epsg3067->wgs84 [epsg3067-coords]
  (let [proj (proj/get "EPSG:3067")]
    (proj/toLonLat epsg3067-coords proj)))

;; calc-buffer-geom and draw-analytics-buffer! moved to
;; lipas.ui.analysis.buffer (lazy :analysis module) — @turf/buffer drags
;; the 260KB jsts geometry engine along, and only reachability needs it.

(defn draw-diversity-areas!
  [{:keys [layers] :as map-ctx}
   {:keys [areas results]}]

  (let [^js area-layer (-> layers :overlays :diversity-area)]

    ;; Clear existing geoms
    (-> area-layer .getSource .clear)

    (doseq [[id feat] areas]
      (let [aggs (get-in results [id :aggs])
            ol-feat (->ol-feature (clj->js (update feat :properties merge aggs)))]

        #_(.setStyle ol-feat styles/diversity-aggs-style)
        (-> area-layer .getSource (.addFeature ol-feat)))))

  map-ctx)
