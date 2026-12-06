(ns lipas.ui.login.views
  (:require ["@mui/material/Button$default" :as Button]
            ["@mui/material/Card$default" :as Card]
            ["@mui/material/CardContent$default" :as CardContent]
            ["@mui/material/CardHeader$default" :as CardHeader]
            ["@mui/material/Dialog$default" :as Dialog]
            ["@mui/material/DialogActions$default" :as DialogActions]
            ["@mui/material/DialogContent$default" :as DialogContent]
            ["@mui/material/DialogTitle$default" :as DialogTitle]
            ["@mui/material/FormGroup$default" :as FormGroup]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Tab$default" :as Tab]
            ["@mui/material/Tabs$default" :as Tabs]
            ["@mui/material/TextField$default" :as TextField]
            ["@mui/material/Tooltip$default" :as Tooltip]
            ["@mui/material/Typography$default" :as Typography]
            [lipas.schema.users :as users-schema]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.login.events :as events]
            [lipas.ui.login.subs :as subs]
            [lipas.ui.mui :as mui]
            [lipas.ui.utils :refer [==>] :as utils]
            [malli.core :as m]
            [re-frame.core :as rf]
            [reagent.core :as r]
            [reagent.hooks :as hooks]))

(defn set-field [& args]
  (==> [::events/set-field (butlast args) (last args)]))

(defn clear-errors []
  (==> [::events/clear-errors]))

(defn- error-text
  "The words for a failed login request's `error`."
  [tr error]
  ;; NOTE: "user-not-found" / "email-not-found" used to be handled here,
  ;; with a "register instead" button below. /actions/order-magic-link
  ;; answers 200 for every address now — telling an anonymous caller
  ;; whether an account exists was an enumeration oracle — so neither can
  ;; occur. Removed rather than kept as dead code, so nobody reinstates the
  ;; 404 to make the button reappear. Password login still returns
  ;; "Not authorized" without distinguishing a bad password from an
  ;; unknown user, which is the behaviour we want.
  (case (or (-> error :response :error)
            (-> error :response :type))
    "Not authorized" (tr :login/bad-credentials)
    (tr :error/unknown)))

(r/defc error-msg [{:keys [tr error]}]
  [:> Grid {:container true
            :spacing 1
            :style {:margin-top "0.5em"}}

   ;; Error message
   [:> Grid {:item true :xs 12}
    [:> Typography {:color "error"}
     (error-text tr error)]]])

(r/defc magic-link-form [{:keys [tr]}]
  (let [form-data @(rf/subscribe [::subs/login-form])
        error @(rf/subscribe [::subs/login-error])
        link-ordered? @(rf/subscribe [::subs/magic-link-ordered?])]

    [:> Grid {:container true :spacing 2}

     ;; Helper text
     [:> Grid
      {:item true :xs 12 :style {:padding-top "1em" :padding-bottom "1em"}}
      [:> Paper {:style {:background-color mui/gray3 :padding "1em"}}
       [:> Typography {:variant "body2"}
        (tr :login/magic-link-help)]]]

     ;; Form
     [:> Grid {:item true :xs 12}
      [:> FormGroup
       {}

       ;; Email
       [text-fields/text-field
        {:id "magic-link-login-email-input"
         :label (tr :lipas.user/email)
         :spec users-schema/email-schema
         :auto-focus true
         :value (:email form-data)
         :on-change (comp clear-errors #(set-field :email %))
         :required true
         :placeholder (tr :lipas.user/email-example)}]

       ;; Login button
       [:> Button
        {:id "magic-link-submit-btn"
         :color "secondary"
         :disabled (or link-ordered?
                       (some? error)
                       (not (m/validate users-schema/email-schema (:email form-data))))
         :style {:margin-top "1em"}
         :full-width true
         :size "large"
         :variant "contained"
         :on-click #(==> [::events/order-magic-link form-data])}
        (tr :login/order-magic-link)]

       ;; Error messages
       (when error
         [error-msg {:tr tr :error error}])

       ;; Success messages
       (when link-ordered?
         [:> Typography {:style {:margin-top "1em"} :variant "body2"}
          (tr :login/magic-link-ordered)])]]]))

(r/defc login-form [{:keys [tr]}]
  (let [form-data @(rf/subscribe [::subs/login-form])
        error @(rf/subscribe [::subs/login-error])]

    [:> Grid {:container true :spacing 2}

     ;; Helper text
     [:> Grid {:item true :xs 12 :style {:padding-top "1em" :padding-bottom "1em"}}
      [:> Paper {:style
                 {:background-color mui/gray3
                  :padding "0.5em 1em 0.5em 1em"}}

       [:> Typography {:variant "body2" :style {:display "inline"}}
        (tr :login/login-help)]
       [:> Button {:style {:padding 0 :margin-bottom "0.25em"}
                   :color "secondary"
                   :on-click #(==> [::events/select-login-mode :magic-link])}
        (tr :login/login-here)]]]

     ;; Form
     [:> Grid {:item true :xs 12}
      [:> FormGroup
       {}

       ;; Username
       [text-fields/text-field
        {:id "login-username-input"
         :label (tr :login/username)
         :auto-focus true
         :value (:username form-data)
         :on-change (comp clear-errors #(set-field :username %))
         :required true
         :placeholder (tr :login/username-example)}]

       ;; Password
       [text-fields/text-field
        {:id "login-password-input"
         :label (tr :login/password)
         :type "password"
         :value (:password form-data)
        ;; Enter press might occur 'immediately' so we can't afford
        ;; waiting default 200ms for text-field to update
        ;; asynchronously.
         :defer-ms 0
         :on-change (comp clear-errors #(set-field :password %))
         :on-key-press (fn [e]
                         (when (= 13 (.-charCode e)) ; Enter
                           (==> [::events/submit-login-form form-data])))
         :required true}]

       ;; Login button
       [:> Button
        {:id "login-submit-btn"
         :color "secondary"
         :style {:margin-top "1em"}
         :full-width true
         :size "large"
         :variant "contained"
         :on-click #(==> [::events/submit-login-form form-data])}
        (tr :login/login)]

       ;; Error messages
       (when error
         [error-msg {:tr tr :error error}])

       ;; Forgot password
       [:> Button {:style {:margin-top "2em"}
                   :href "/passu-hukassa"}
        (tr :login/forgot-password?)]

       ;; Register
       [:> Button {:href "/rekisteroidy"}
        (tr :register/headline)]]]]))

(r/defc register-btn [{:keys [tooltip]}]
  [:> Tooltip
   {:title tooltip}
   [:> IconButton {:href "/rekisteroidy"}
    [:> Icon {} "group_add"]]])

(r/defc login-panel [{:keys [tr]}]
  (let [login-mode @(rf/subscribe [::subs/login-mode])
        card-props {:square true :style {:height "100%"}}]
    [:> Grid
     {:container true
      :justify-content "center"
      :style {:padding "1em"}}
     [:> Grid {:item true :xs 12 :md 8 :lg 6}
      [:> Card card-props
       [:> CardHeader
        {:title (tr :login/headline)
         :action (r/as-element
                   [register-btn
                    {:tooltip (tr :register/headline)}])}]
       [:> CardContent
        {}
        [:> Tabs {:value login-mode
                  :on-change #(==> [::events/select-login-mode (keyword %2)])
                  :style {:margin-bottom "1em"}
                  :indicator-color "secondary"
                  :text-color "secondary"}
         [:> Tab {:label (tr :login/login-with-password) :value :password}]
         [:> Tab {:label (tr :login/login-with-magic-link) :value :magic-link}]]
        (if (= :magic-link login-mode)
          [magic-link-form {:tr tr}]
          [login-form {:tr tr}])]]]]))

(r/defc main []
  (let [tr @(rf/subscribe [:lipas.ui.subs/translator])
        logged-in? @(rf/subscribe [::subs/logged-in?])
        comeback-path @(rf/subscribe [::subs/comeback-path])
        token (utils/parse-token (-> js/window .-location .-href))]
    (cond
      token (do (rf/dispatch [:lipas.ui.login.events/login-with-magic-link token]) nil)
      logged-in? (do (utils/navigate! (or comeback-path "/profiili")) nil)
      :else [login-panel {:tr tr}])))

(r/defc relogin-dialog
  "Asks a user whose session has died while editing to log in again: the
   app stays as it is, edits included (::events/session-expired). A login
   link logs in in another tab, which this one notices."
  []
  (let [tr                                  @(rf/subscribe [:lipas.ui.subs/translator])
        {:keys [email in-progress? error]}  @(rf/subscribe [::subs/session-relogin])
        link-ordered?                       @(rf/subscribe [::subs/magic-link-ordered?])
        link-error                          @(rf/subscribe [::subs/login-error])
        [password set-password!]            (hooks/use-state "")]
    [:> Dialog {:open                    true
                :on-close                #()
                :disable-escape-key-down true
                :full-width              true
                :max-width               "xs"}
     ;; A form with the account's name, so password managers fill it in
     [:form {:on-submit (fn [e]
                          (.preventDefault e)
                          (==> [::events/submit-relogin password]))}
      [:> DialogTitle (tr :login/session-expired-title)]
      [:> DialogContent
       [:> Typography {:variant "body2" :style {:margin-bottom "0.5em"}}
        (tr :login/relogin-message)]
       [:> TextField {:id            "relogin-email"
                      :label         (tr :lipas.user/email)
                      :value         (or email "")
                      :auto-complete "username"
                      :slotProps     #js {:input #js {:readOnly true}}
                      :full-width    true
                      :margin        "dense"}]
       [:> TextField {:id            "relogin-password"
                      :label         (tr :login/password)
                      :type          "password"
                      :value         password
                      :auto-complete "current-password"
                      :auto-focus    true
                      :full-width    true
                      :margin        "dense"
                      :error         (some? error)
                      :helper-text   (when error (error-text tr error))
                      :on-change     #(set-password! (.. % -target -value))}]
       (if link-ordered?
         [:> Typography {:variant "body2" :style {:margin-top "1em"}}
          (tr :login/magic-link-ordered) " " (tr :login/relogin-other-tab)]
         [:> Button {:color    "secondary"
                     :style    {:margin-top "0.5em"}
                     :on-click #(==> [::events/order-magic-link {:email email}])}
          (tr :login/order-magic-link)])
       ;; the link's order failed (::events/order-magic-link-failed)
       (when link-error
         [:> Typography {:color "error" :variant "body2"}
          (error-text tr link-error)])]
      [:> DialogActions
       [:> Button {:on-click #(==> [::events/relogin-logout])}
        (tr :login/logout-without-saving)]
       [:> Button {:type     "submit"
                   :variant  "contained"
                   :color    "secondary"
                   :disabled (or in-progress? (empty? password))}
        (tr :login/login)]]]]))
