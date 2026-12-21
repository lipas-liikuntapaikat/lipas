(ns lipas.ui.components.dialogs
  (:require ["@mui/material/Button$default" :as Button]
            ["@mui/material/Dialog$default" :as Dialog]
            ["@mui/material/DialogActions$default" :as DialogActions]
            ["@mui/material/DialogContent$default" :as DialogContent]
            ["@mui/material/DialogTitle$default" :as DialogTitle]
            ["@mui/material/Slide$default" :as Slide]
            ["@mui/material/Typography$default" :as Typography]
            [lipas.ui.mui :as mui]
            [reagent-dev-tools.state :as dev-state]))

;; Dialogs always render in the light theme, whatever opens
;; them. The app root is the dark theme (for the indigo bars), and a dialog
;; opened from there (e.g. feedback from the map's corner controls) got
;; indigo buttons on dark grey. White paper with the cards' turquoise rule.
(def dialog-paper-props
  {:sx {:border-top (str "4px solid " mui/turquoise)}})

(defn dialog
  [{:keys [title on-save on-close save-label save-enabled?
           cancel-label open? max-width]
    :or   {open? true max-width "sm"}} content]
  [mui/mui-theme-provider {:theme mui/jyu-theme-light}
   [:> Dialog
    {:open open?
     :full-width true
     :on-close on-close
     :max-width max-width
     :PaperProps dialog-paper-props}
    [:> DialogTitle title]
    [:> DialogContent content]
    [:> DialogActions
     (when on-close
       [:> Button {:on-click on-close}
        cancel-label])
     (when on-save
       [:> Button {:on-click on-save :disabled (not save-enabled?)}
        save-label])]]])

(defn full-screen-dialog
  [{:keys [open? title on-close close-label top-actions
           bottom-actions]} & contents]
  (let [{dev-open? :open? :keys [place width height]} @dev-state/dev-state]
    [mui/mui-theme-provider {:theme mui/jyu-theme-light}
     [:> Dialog {:open                 open?
                 :full-screen          true
                 :Transition-component Slide
                 :Transition-props     {:direction "up"}
                 :on-close             on-close
                 :Paper-Props          {:style {:background-color mui/off-white}}
                 :style {:margin-right (when (and dev-open? (= :right place)) (str width "px"))
                         :margin-bottom (when (and dev-open? (= :bottom place)) (str height "px"))}}

     ;; Top bar
      [mui/mui-theme-provider {:theme mui/jyu-theme-dark}
       (into
         [:> DialogActions {:style
                            {:margin           0
                             :padding-right    "0.5em"
                             :background-color mui/primary}}
          [:> DialogTitle {:sx {:flex-grow 1
                                :color "white"}}
           (or title "")]]
         top-actions)]

     ;; Content
      (into [:> DialogContent {:style {:padding 8}}]
            contents)

     ;; Bottom bar
     ;; Off-white bar with an indigo rule (LVV's footer pattern)
      [mui/mui-theme-provider {:theme mui/jyu-theme-light}
       (conj
         (into
           [:> DialogActions
            {:style {:margin           0
                     :background-color mui/off-white
                     :border-top       (str "4px solid " mui/primary)}}]
           bottom-actions)
         [:> Button {:on-click on-close}
          close-label])]]]))

(defn confirmation-dialog
  "`confirm-primary?` marks the confirm button as the main action, for when
   it is the safe one. `dismissible?` is for when cancelling is the safe
   answer: Escape and a click outside the dialog cancel, and the cancel
   button has the focus, so Enter cancels too."
  [{:keys [title message on-cancel on-decline decline-label
           cancel-label on-confirm confirm-label confirm-primary? dismissible?]}]
  [mui/mui-theme-provider {:theme mui/jyu-theme-light}
   [:> Dialog
    {:open                    true
     :on-close                (if dismissible? on-cancel #())
     :disable-escape-key-down (not dismissible?)
     :PaperProps              dialog-paper-props}
    [:> DialogTitle title]
    [:> DialogContent
     ;; a div, so a message may be hiccup with lists
     [:> Typography {:component "div"} message]]
    [:> DialogActions
     [:> Button (cond-> {:on-click on-cancel}
                  dismissible? (assoc :auto-focus true))
      cancel-label]
     (when on-decline
       [:> Button {:on-click on-decline} decline-label])
     [:> Button (cond-> {:on-click on-confirm}
                  confirm-primary? (assoc :variant "contained" :color "secondary"))
      confirm-label]]]])
