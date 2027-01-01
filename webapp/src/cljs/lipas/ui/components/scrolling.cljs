(ns lipas.ui.components.scrolling
  "Help for scrolling content that's larger than the window."
  (:require ["@mui/material/Fab$default" :as Fab]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Tooltip$default" :as Tooltip]
            [reagent.core :as r]
            [reagent.hooks :as hooks]))

(defn- listen! [^js el event f]
  (.addEventListener el event f #js {:passive true})
  #(.removeEventListener el event f))

(defn- sync-scroll-left!
  "Makes the two elements scroll sideways together. Returns a fn that stops it."
  [^js a ^js b]
  (let [follow (fn [^js from ^js to]
                 #(when (<= 1 (abs (- (.-scrollLeft from) (.-scrollLeft to))))
                    (set! (.-scrollLeft to) (.-scrollLeft from))))
        stops [(listen! a "scroll" (follow a b))
               (listen! b "scroll" (follow b a))]]
    #(run! (fn [stop] (stop)) stops)))

(r/defc floating-scrollbar
  "Renders `(render ref)`, where `ref` goes to an element that scrolls
  sideways. Its scrollbar is replaced with one that stays at the bottom of
  the window as long as the element is in view, however tall it is."
  [{:keys [render]}]
  (let [[^js content set-content!] (hooks/use-state nil)
        [width set-width!] (hooks/use-state nil)
        bar-ref (hooks/use-ref nil)]

    (hooks/use-effect
      (fn []
        (if-not content
          js/undefined
          (let [measure! (fn []
                           (set-width! (when (< (.-clientWidth content) (.-scrollWidth content))
                                         (.-scrollWidth content))))
                sizes (js/ResizeObserver. measure!)
                ;; What's inside grows and shrinks with its columns, unlike
                ;; `content`, and may be drawn later or be replaced.
                watch! (fn []
                         (.disconnect sizes)
                         (.observe sizes content)
                         (run! (fn [el] (.observe sizes el)) (array-seq (.-children content))))
                children (js/MutationObserver. watch!)]
            (set! (.. content -style -scrollbarWidth) "none")
            (watch!)
            (.observe children content #js {:childList true})
            (measure!)
            (fn []
              (.disconnect children)
              (.disconnect sizes)))))
      [content])

    (hooks/use-effect
      (fn []
        (if (and content width)
          (let [^js bar (.-current bar-ref)]
            (set! (.-scrollLeft bar) (.-scrollLeft content))
            (sync-scroll-left! content bar))
          js/undefined))
      [content width])

    [:<>
     (render set-content!)
     (when width
       [:> Paper
        {:ref bar-ref
         :class "floating-scrollbar"
         :square true
         :elevation 0
         ;; For the mouse. The content itself can be scrolled in other ways.
         :aria-hidden true
         :tab-index -1
         :sx {:position "sticky"
              :bottom 0
              :zIndex 2
              :overflowX "scroll"
              :overflowY "hidden"
              ;; Always visible, also where scrollbars normally hide
              "&::-webkit-scrollbar" {:height "14px"}
              "&::-webkit-scrollbar-track" {:backgroundColor "grey.200"}
              "&::-webkit-scrollbar-thumb" {:backgroundColor "grey.500"
                                            :borderRadius "7px"
                                            :border "3px solid"
                                            :borderColor "grey.200"}
              "&::-webkit-scrollbar-thumb:hover" {:backgroundColor "grey.700"}}}
        [:div {:style {:width width :height "1px"}}]])]))

(defn- scroll-parent [^js el]
  (loop [^js p (some-> el .-parentElement)]
    (cond
      (nil? p) nil
      (#{"auto" "scroll"} (.-overflowY (js/getComputedStyle p))) p
      :else (recur (.-parentElement p)))))

(r/defc back-to-top
  "A button in the bottom right corner that takes to the top of what's being
  scrolled. Shown after scrolling a screenful. Goes last in the content."
  [{:keys [label]}]
  (let [ref (hooks/use-ref nil)
        [shown? set-shown!] (hooks/use-state false)]

    (hooks/use-effect
      (fn []
        (if-let [^js parent (scroll-parent (.-current ref))]
          (let [update! #(set-shown! (< (.-clientHeight parent) (.-scrollTop parent)))]
            (update!)
            (listen! parent "scroll" update!))
          js/undefined))
      [])

    [:div
     {:ref ref
      ;; Takes no room, the button is drawn above it
      :style {:position "sticky" :bottom "28px" :height 0 :width "100%" :z-index 3}}
     (when shown?
       [:> Tooltip {:title label}
        [:> Fab
         {:size "medium"
          :color "secondary"
          :aria-label label
          :on-click #(some-> ^js (scroll-parent (.-current ref))
                             (.scrollTo #js {:top 0 :behavior "smooth"}))
          :style {:position "absolute" :right "16px" :bottom 0}}
         [:> Icon "keyboard_arrow_up"]]])]))
