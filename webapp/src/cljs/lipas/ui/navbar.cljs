(ns lipas.ui.navbar
  (:require ["@mui/material/AppBar$default" :as AppBar]
            ["@mui/material/Avatar$default" :as Avatar]
            ;; clj-kondo false positive: `Box` collides with cljs.core/Box,
            ;; so the alias reads as unused though `[:> Box ...]` uses it.
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/Box$default" :as Box]
            ["@mui/material/ClickAwayListener$default" :as ClickAwayListener]
            ["@mui/material/Collapse$default" :as Collapse]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ;; clj-kondo false positive: the bare symbol `List` resolves
            ;; against a builtin during analysis, so the alias is reported
            ;; unused even though `[:> List ...]` is used below. See
            ;; lipas.ui.assistant.views for the same pattern.
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/List$default" :as List]
            ["@mui/material/ListItemButton$default" :as ListItemButton]
            ["@mui/material/ListItemIcon$default" :as ListItemIcon]
            ["@mui/material/ListItemText$default" :as ListItemText]
            ["@mui/material/Menu$default" :as Menu]
            ["@mui/material/MenuItem$default" :as MenuItem]
            ["@mui/material/SwipeableDrawer$default" :as SwipeableDrawer]
            ["@mui/material/Toolbar$default" :as Toolbar]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.ui.feedback.views :as feedback]
            [lipas.ui.help.views :as help]
            [lipas.ui.mui :as mui]
            [lipas.ui.subs :as subs]
            [lipas.ui.unsaved :as unsaved]
            [lipas.ui.utils :refer [<== ==> navigate!] :as utils]
            [re-frame.core :as rf]
            [reitit.frontend.easy :as rfe]))

(def links
  {:privacy-policy "https://lipas.fi/pdf/tietosuojailmoitus_lipas.pdf"})

(defn open-help! []
  (==> [:lipas.ui.help.events/open-dialog]))

(defn logout! []
  ;; the logout resets app-db, the unsaved edits with it
  (unsaved/leave-edits! #(==> [:lipas.ui.login.events/logout])
                        :discard? false))

(defn avatar []
  (let [initials (<== [::subs/user-initials])]
    [:> Avatar {:style {:font-size "0.65em" :color "#fff"}}
     initials]))

(def bar-button-sx
  "Icon buttons on the indigo bars: white icons; on hover and keyboard focus
  the button turns into a tinted square with an indigo icon."
  {:color "#fff"
   :border-radius 0
   "&:hover, &.Mui-focusVisible" {:background-color mui/turquoise-tint
                                  :color mui/primary}
   "&.Mui-focusVisible" mui/focus-ring})

(defn account-menu-button
  [{:keys [tr logged-in?]}]
  [:> IconButton
   {:on-click #(==> [:lipas.ui.events/show-account-menu (.-currentTarget %)])
    :id "account-btn"
    :sx {"&:hover, &.Mui-focusVisible" {:background-color mui/turquoise-tint}
         "&.Mui-focusVisible" mui/focus-ring}
    :aria-label (tr :actions/show-account-menu)}
   (if logged-in?
     [avatar]
     [:> Icon "account_circle"])])

(defn account-menu
  [{:keys [tr logged-in?]}]
  (let [anchor (<== [::subs/account-menu-anchor])
        close #(==> [:lipas.ui.events/show-account-menu nil])
        admin? @(rf/subscribe [:lipas.ui.user.subs/check-privilege nil :users/manage])
        org-mgmt-visible? @(rf/subscribe [:lipas.ui.org.subs/can-access-org-management?])]

    ;; Light, square, turquoise top rule like the cards
    [mui/mui-theme-provider {:theme mui/jyu-theme-light}
     [:> Menu {:anchor-el anchor
               :open (some? anchor)
               :on-close close
               :PaperProps {:square true
                            :sx {:border-top (str "4px solid " mui/turquoise)
                                 :min-width "240px"
                                 "& .MuiListItemIcon-root" {:color mui/primary}}}}

     ;; Login
      (when (not logged-in?)
        [:> MenuItem
         {:id "account-menu-item-login"
          :on-click (comp close #(navigate! "/kirjaudu" :comeback? true))}
         [:> ListItemIcon
          [:> Icon "lock"]]
         [:> ListItemText {:primary (tr :login/headline)}]])

     ;; Register
      (when (not logged-in?)
        [:> MenuItem {:id "account-menu-item-register"
                      :on-click (comp close #(navigate! "/rekisteroidy"))}
         [:> ListItemIcon
          [:> Icon "group_add"]]
         [:> ListItemText {:primary (tr :register/headline)}]])

     ;; Profile
      (when logged-in?
        [:> MenuItem {:id "account-menu-item-profile"
                      :on-click (comp close #(navigate! "/profiili"))}
         [:> ListItemIcon
          [:> Icon "account_circle"]]
         [:> ListItemText {:primary (tr :user/headline)}]])

     ;; Organizations
      (when (and logged-in?
                 org-mgmt-visible?)
        [:> MenuItem {:id "account-menu-item-organizations"
                      :on-click (comp close #(navigate! "/organisaatiot"))}
         [:> ListItemIcon
          [:> Icon "corporate_fare"]]
         [:> ListItemText {:primary (tr :lipas.admin/organizations)}]])

     ;; Admin
      (when admin?
        [:> MenuItem {:id "account-menu-item-admin"
                      :on-click (comp close #(navigate! "/admin"))}
         [:> ListItemIcon
          [:> Icon "settings"]]
         [:> ListItemText {:primary (tr :lipas.admin/headline)}]])

     ;; Help
      [:> MenuItem {:id "account-menu-item-help"
                    :on-click (comp close open-help!)}
       [:> ListItemIcon
        [:> Icon "help"]]
       [:> ListItemText {:primary (tr :help/headline)}]]

     ;; Privacy policy
      [:> MenuItem {:id "account-menu-item-privacy-policy"
                    :on-click (comp close #(navigate! (:privacy-policy links)))}
       [:> ListItemIcon
        [:> Icon "privacy_tip"]]
       [:> ListItemText {:primary (tr :help/privacy-policy)}]]

     ;; Logout
      (when logged-in?
        [:> MenuItem {:id "account-menu-item-logout"
                      :on-click (comp close logout!)}
         [:> ListItemIcon
          [:> Icon "exit_to_app"]]
         [:> ListItemText {:primary (tr :login/logout)}]])]]))

(defn separator [props]
  [:> Typography
   (merge {:component "span"
           :color "secondary"
           :variant "h6"
           :sx
           (merge {:display "inline"
                   :font-weight "bold"
                   :font-size "1em"
                   :margin "0.5em"}
                  (:sx props))}
          (dissoc props :sx))
   "|"])

(defn lang-btn [locale]
  (let [active? (= locale (<== [:lipas.ui.subs/locale]))]
    [:> IconButton
     {:style {:font-size "1em"}
      :aria-pressed active?
      :on-click #(==> [:lipas.ui.events/set-translator locale])
      :sx (merge {:border-radius 0 :color mui/primary
                  ;; It has text to underline; no bar from the theme.
                  "&::after" {:display "none"}}
                 (mui/hover-sx "& .MuiTypography-root"))}
     [:> Typography
      {:variant "body2"
       ;; The language in use is bold with an indigo bar under it; hover
       ;; and focus only underline thinly, so they never look "selected".
       :sx (merge {:color "inherit"
                   :border-bottom "3px solid transparent"
                   :padding-bottom "1px"}
                  (when active?
                    {:font-weight 800
                     :border-bottom-color mui/primary}))}
      (-> locale name str/upper-case)]]))

(defn lang-selector [props]
  [:> Grid
   (merge {:item true :style {:margin "1em"}}
          props)
   [lang-btn :fi]
   [separator]
   [lang-btn :se]
   [separator]
   [lang-btn :en]])

(defn close-drawer [_]
  (==> [:lipas.ui.events/close-drawer]))

(defn get-sub-page [route tr]
  (let [name (-> route :data :name)
        tr-key (-> route :data :tr-key)
        ;; Parameterized routes can't build an href from their bare name; they
        ;; declare `:navbar-link` to point the crumb at a parent route instead
        ;; (e.g. org detail -> orgs list), so the crumb is always clickable.
        link-name (or (-> route :data :navbar-link) name)]
    (when name
      {:text (tr tr-key)
       :href (rfe/href link-name)})))

(defn focus-menu-button! []
  (some-> (js/document.getElementById "main-menu-btn") .focus))

(defn close-menu-on-escape [^js e]
  (when (= "Escape" (.-key e))
    (close-drawer nil)
    (focus-menu-button!)))

;; The button toggles the menu that opens under its own bar,
;; and shows a close icon while the menu is open.
(defn menu-button [{:keys [tr]}]
  (let [open? (<== [::subs/drawer-open?])]
    [:> IconButton
     {:id "main-menu-btn"
      :aria-label (tr :actions/open-main-menu)
      :aria-expanded open?
      :aria-controls "main-menu"
      :on-key-down close-menu-on-escape
      :on-click #(==> [(if open?
                         :lipas.ui.events/close-drawer
                         :lipas.ui.events/open-drawer)])
      :sx bar-button-sx}
     [:> Icon
      {:color "inherit"
       :style {:font-weight :bold}} (if open? "close" "menu")]]))

;; LVV's header, laid out as on LVV's own site. A white row carries the full-colour logo
;; (one file per UI language; LIPAS "se" is Swedish), the language selector
;; and the account menu; a full-width indigo bar below carries LIPAS, the
;; current page and the main menu. LVV's visual guide wants clear space of
;; one logo ball (48 % of the logo's height) on every side: the row heights
;; and the 20px left padding leave that around the 30px / 40px logo.
(def owner-logos
  {:fi {:src "/img/brand/logo-fi.svg" :href "https://lvv.fi/etusivu"
        :alt "Lupa- ja valvontavirasto"}
   :se {:src "/img/brand/logo-sv.svg" :href "https://lvv.fi/sv/startsida"
        :alt "Tillstånds- och tillsynsverket"}
   :en {:src "/img/brand/logo-en.svg" :href "https://lvv.fi/en/frontpage"
        :alt "Finnish Supervisory Agency"}})

(defn owner-logo [{:keys [locale]}]
  (let [{:keys [src href alt]} (get owner-logos locale (:fi owner-logos))]
    [:a {:href href :style {:display "flex"}}
     [:> Box
      {:component "img" :src src :alt alt
       :sx {:display "block" :height {:xs "30px" :md "40px"}}}]]))

(defn header-text
  "LIPAS | current page, in white on the indigo bar. The separator takes the
  theme's secondary colour."
  [{:keys [tr]}]
  (let [current-route (<== [:lipas.ui.subs/current-route])
        sub-page (get-sub-page current-route tr)
        text-style {:display "inline" :font-family mui/font-family
                    :font-size "1.2rem" :color "#fff"}
        ;; Both are links: underline on hover and focus like every other
        ;; link; on indigo the focus ring is white.
        link-sx {:text-decoration "none"
                 "&:hover, &:focus-visible" mui/underline
                 "&:focus-visible" {:outline "2px solid #fff"
                                    :outline-offset "2px"}}]
    [:> Typography {:variant "h6" :style {:flex 1 :font-size "1em"}}
     [:> Typography
      {:component "a" :variant "h6" :href "/etusivu"
       :sx link-sx
       :style (assoc text-style :font-weight 800)}
      (tr :menu/headline)]
     [separator]
     [:> Typography
      {:component "a" :variant "h6" :href (:href sub-page)
       :sx link-sx
       :style (assoc text-style :font-weight 600)}
      (:text sub-page)]]))

;; The main menu is LVV's link panel: off-white,
;; indigo links on turquoise rules, in columns. Under the header it opens
;; from the service bar; the map has no header, so there it comes down from
;; the top with the LVV row and the service bar of its own.
(defn current-path? [path href]
  (or (= path href)
      (str/starts-with? (str path) (str href "/"))))

(defn menu-link [{:keys [icon label on-click active?]}]
  [:> ListItemButton
   {:on-click on-click
    :aria-current (when active? "page")
    :sx (merge {:py 1.25 :px 1.5
                :border-bottom (str "1px solid " mui/turquoise)
                :border-left (str "4px solid " (if active? mui/primary "transparent"))
                :color mui/primary}
               mui/item-hover-sx)}
   [:> ListItemIcon {:sx {:color mui/primary :min-width "40px"}}
    [:> Icon icon]]
   [:> ListItemText
    {:primary label
     :primaryTypographyProps
     {:sx {:color mui/primary
           :font-size "1.1rem"
           :font-weight (if active? 700 400)}}}]])

(defn menu-column [links]
  (into [:> List {:disable-padding true}]
        (for [l (remove nil? links)]
          [menu-link l])))

(defn menu-links
  "The link panel, in columns on wide screens. The languages head it on
  narrow screens, where the LVV row has no room for them."
  [{:keys [tr logged-in? sx on-key-down]}]
  (let [path (:path (<== [:lipas.ui.subs/current-route]))
        admin? @(rf/subscribe [:lipas.ui.user.subs/check-privilege nil :users/manage])
        link (fn [icon label href]
               {:icon icon :label label
                :active? (current-path? path href)
                :on-click #(do (close-drawer nil) (navigate! href))})]
    [mui/mui-theme-provider {:theme mui/jyu-theme-light}
     [:> Box
      {:component "nav"
       :id "main-menu"
       :aria-label (tr :menu/headline)
       :on-key-down on-key-down
       :sx (merge {:display "grid"
                   :grid-template-columns {:xs "1fr"
                                           :md "repeat(3, minmax(0, 320px))"}
                   :column-gap 4 :row-gap 2
                   :px 2 :pt 1 :pb 4}
                  sx)}

      [:> Box {:sx {:display {:xs "block" :md "none"}}}
       [lang-selector {:style {:margin "0.5em 0"}}]]

      [menu-column
       [(link "home" (tr :menu/frontpage) "/etusivu")
        (link "place" (tr :sport/headline) "/liikuntapaikat")
        (link "insert_chart_outlined" (tr :stats/headline) "/tilastot")]]

      [menu-column
       [{:icon "help" :label (tr :help/headline)
         :on-click (comp close-drawer open-help!)}
        (when admin?
          (link "settings" (tr :lipas.admin/headline) "/admin"))]]

      [menu-column
       (if logged-in?
         [(link "account_circle" (tr :user/headline) "/profiili")
          {:icon "exit_to_app" :label (tr :login/logout)
           :on-click #(do (close-drawer nil) (logout!))}]
         [(link "lock" (tr :login/headline) "/kirjaudu")
          (link "group_add" (tr :register/headline) "/rekisteroidy")])]]]))

(defn reduced-motion? []
  (.-matches (js/window.matchMedia "(prefers-reduced-motion: reduce)")))

(defn menu-panel
  "The main menu under the header: it unfolds from the bottom of the service
  bar, full width, over the page. Clicking outside it or pressing Escape
  closes it."
  [{:keys [tr logged-in?]}]
  (let [open? (<== [::subs/drawer-open?])]
    [:> ClickAwayListener
     {:on-click-away (fn [^js e]
                       ;; the menu button toggles the menu on its own
                       (when (and open?
                                  (not (some-> (.-target e) (.closest "#main-menu-btn"))))
                         (close-drawer nil)))}
     [:> Collapse
      {:in open?
       :timeout (if (reduced-motion?) 0 250)
       :sx {:position "absolute" :top "100%" :left 0 :right 0 :z-index 1}}
      [menu-links {:tr tr :logged-in? logged-in?
                   :on-key-down close-menu-on-escape
                   :sx {:background-color mui/off-white :box-shadow 8}}]]]))

(defn drawer
  "The main menu on the map, which has no header: it comes down from the top
  with the LVV row and the service bar, the close button where the menu
  button was."
  [{:keys [tr logged-in?]}]
  (let [open? (<== [::subs/drawer-open?])
        locale (<== [:lipas.ui.subs/locale])]
    [:> SwipeableDrawer
     {:open open?
      :anchor :top
      :on-open #(==> [:lipas.ui.events/open-drawer])
      :on-close close-drawer
      :PaperProps {:square true :sx {:background-color mui/off-white}}}

     [mui/mui-theme-provider {:theme mui/jyu-theme-light}
      [:> Toolbar {:disable-gutters true
                   :sx {:min-height {:xs "60px" :md "80px"} :px 2.5
                        :background-color "#fff"}}
       [owner-logo {:locale locale}]
       [:div {:style {:flex 1}}]
       [lang-selector {:sx {:display {:xs "none" :md "block"}}}]]]

     [mui/mui-theme-provider {:theme mui/jyu-theme-dark}
      [:> Toolbar {:disable-gutters true
                   :sx {:min-height "48px !important" :px 2
                        :background-color mui/primary :color "#fff"}}
       [header-text {:tr tr}]
       [:> IconButton {:on-click close-drawer :aria-label (tr :actions/close)
                       :sx bar-button-sx}
        [:> Icon {:color "inherit"} "close"]]]]

     [menu-links {:tr tr :logged-in? logged-in?}]]))

(defn nav [{:keys [tr logged-in?]}]
  (let [locale (<== [:lipas.ui.subs/locale])]
    [:> AppBar
     {:position "relative" :elevation 0 :class-name :no-print
      :sx {:backgroundColor "#fff"}}

     ;; Owner row: logo, language, account
     [mui/mui-theme-provider {:theme mui/jyu-theme-light}
      [:> Toolbar {:disable-gutters true
                   :sx {:min-height {:xs "60px" :md "80px"} :px 2.5}}
       [owner-logo {:locale locale}]
       [:div {:style {:flex 1}}]
       [lang-selector {:sx {:display {:xs "none" :md "block"}}}]
       [:> Box {:sx {"& #account-btn" (merge mui/icon-hover-sx {:color mui/primary})}}
        [account-menu-button {:tr tr :logged-in? logged-in?}]]]]

     ;; Service bar: LIPAS | page, main menu
     [mui/mui-theme-provider {:theme mui/jyu-theme-dark}
      [:> Toolbar {:disable-gutters true
                   :sx {:min-height "48px !important" :px 2
                        :backgroundColor mui/primary :color "#fff"}}
       [header-text {:tr tr}]
       [menu-button {:tr tr}]]]

     [menu-panel {:tr tr :logged-in? logged-in?}]]))

;; On the map, the controls sit on an indigo block in the
;; top-right corner, the same 48px as the service bar, with LVV's
;; "drop" rounding on its one free corner.
(defn mini-nav [{:keys [tr logged-in?]}]
  [:<>
   [mui/mui-theme-provider {:theme mui/jyu-theme-dark}
    [:> Toolbar
     {:disable-gutters true
      :sx {:min-height "48px !important" :px 1
           :background-color mui/primary
           :border-bottom-left-radius "24px"
           "& .MuiIconButton-root" (assoc bar-button-sx :padding "8px")}}
     [help/view]
     [feedback/feedback-btn]
     [account-menu-button {:tr tr :logged-in? logged-in?}]
     [menu-button {:tr tr}]]]
   [drawer {:tr tr :logged-in? logged-in?}]])
