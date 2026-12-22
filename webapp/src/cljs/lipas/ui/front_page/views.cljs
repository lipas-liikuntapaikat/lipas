(ns lipas.ui.front-page.views
  (:require ["@mui/material/Button$default" :as Button]
            ["@mui/material/Card$default" :as Card]
            ["@mui/material/CardActions$default" :as CardActions]
            ["@mui/material/CardContent$default" :as CardContent]
            ["@mui/material/CardHeader$default" :as CardHeader]
            ["@mui/material/CircularProgress$default" :as CircularProgress]
            ["@mui/material/Dialog$default" :as Dialog]
            ["@mui/material/DialogActions$default" :as DialogActions]
            ["@mui/material/DialogContent$default" :as DialogContent]
            ["@mui/material/DialogTitle$default" :as DialogTitle]
            ["@mui/material/GridLegacy$default" :as Grid]
            ["@mui/material/Icon$default" :as Icon]
            ["@mui/material/IconButton$default" :as IconButton]
            ["@mui/material/Link$default" :as Link]
            ;; clj-kondo false positive: the bare symbol `List` resolves
            ;; against a builtin during analysis, so the alias is reported
            ;; unused even though `[:> List ...]` is used below. See
            ;; lipas.ui.assistant.views for the same pattern.
            #_{:clj-kondo/ignore [:unused-namespace]}
            ["@mui/material/List$default" :as List]
            ["@mui/material/ListItemButton$default" :as ListItemButton]
            ["@mui/material/ListItemIcon$default" :as ListItemIcon]
            ["@mui/material/ListItemText$default" :as ListItemText]
            ["@mui/material/Paper$default" :as Paper]
            ["@mui/material/Snackbar$default" :as Snackbar]
            ["@mui/material/SvgIcon$default" :as SvgIcon]
            ["@mui/material/Typography$default" :as Typography]
            [clojure.string :as str]
            [lipas.schema.users :as users-schema]
            [lipas.ui.components.misc :as misc]
            [lipas.ui.components.text-fields :as text-fields]
            [lipas.ui.front-page.events :as events]
            [lipas.ui.front-page.subs :as subs]
            [lipas.ui.mui :as mui]
            [lipas.ui.svg :as svg]
            [lipas.ui.utils :refer [<== ==>] :as utils]
            [malli.core :as m]
            [reagent.core :as r]))

(def links
  {:github "https://github.com/lipas-liikuntapaikat"
   :lipas-api "https://api.lipas.fi"
   :geoserver "https://lipas.fi/geoserver"
   :open-data "/avoin-data.html"
   :youtube "https://www.youtube.com/channel/UC-QFmRIY1qYPXX79m23JC4g"
   :cc4.0 "https://creativecommons.org/licenses/by/4.0/"})

(def logos
  [{:img "img/partners/okm.png"}
   {:img "img/partners/kuntaliitto.png"}
   {:img "img/partners/metsahallitus.png"}
   {:img "img/partners/suh.png"}
   {:img "img/partners/syke.png" :full-height? true}
   {:img "img/partners/ukty.png"}
   ;; LVV owns the header, so it leaves the partner strip and JYU joins it.
   ;; Stand-in until the official JYU logo file arrives.
   {:jyu? true}
   {:img "img/partners/helsinki.png"}])

(def jyu-names
  {:fi "Jyväskylän yliopisto"
   :se "Jyväskylä universitet"
   :en "University of Jyväskylä"})

(defn jyu-partner-logo [locale]
  [:div {:role "img"
         :aria-label (jyu-names locale)
         :style {:margin "1em" :display "flex" :align-items "center"
                 :gap "0.6em" :height "64px"}}
   [:svg {:view-box "0 0 132.54 301.95" :style {:height "64px"}
          :aria-hidden true}
    (assoc-in (svg/jyu-logo) [1 :fill] "#002957")]
   [:span {:style {:font-family mui/font-family :font-weight 700
                   :font-size "1.25em" :line-height 1.1 :color "#002957"
                   :max-width "7em"}}
    (jyu-names locale)]])

(def known-users
  [{:label "OKM" :href "https://minedu.fi/liikunta"}
   {:label "Retkikartta.fi" :href "https://www.retkikartta.fi/"}
   {:label "Paikkatietoikkuna" :href "https://www.paikkatietoikkuna.fi/"}
   {:label "palvelukartta.hel.fi" :href "https://palvelukartta.hel.fi/"}
   {:label "Finterest" :href "https://finterest.fi/"}
   {:label "liiteri" :href "https://liiteri.ymparisto.fi/"}
   {:label "TEAviisari" :href "https://teaviisari.fi"}
   {:label "Uimaan.fi" :href "https://uimaan.fi/"}
   {:label "Me-säätiö" :href "https://www.mesaatio.fi/vaikuttavuus/melvio"}
   {:label "kuopio.fi" :href "https://www.kuopio.fi/liikunta-ja-ulkoilukartat"}
   {:label "Tässä.fi" :href "https://tassa.fi/"}
   {:label "Tulikartta.fi" :href "https://www.tulikartta.fi/"}
   {:label "SportVenue" :href "https://www.sportvenue.fi/"}
   {:label "FCG" :href "https://www.fcg.fi/palvelut/johtaminen/tutkimuspalvelut-tiedolla-johtamisen-tuki/sahkoinen-hyvinvointikertomus/"}
   {:label "Ulkoliikunta.fi" :href "https://ulkoliikunta.fi/"}
   {:label "Aluehallintovirasto" :href "https://avi.fi/tietoa-meista/tehtavamme/opetus-ja-kulttuuri/liikuntatoimi"}
   {:label "LIKES" :href "https://www.likes.fi/"}
   {:label "Kuntaliitto" :href "https://www.kuntaliitto.fi/"}
   {:label "EPSHP" :href "https://www.hyvaep.fi/palvelut/"}
   {:label "Ladulle.fi" :href "https://ladulle.fi/"}
   {:label "Liikkuva Kuopio" :href "https://liikkuvakuopio.fi/"}
   {:label "Karttaselain" :href "https://www.karttaselain.fi/"}
   {:label "Go SportY" :href "https://www.gosporty.fi/"}
   {:label "FLUENT" :href "https://www.fluentprogress.fi/fluent-outdoors-latutilanne-ja-liikuntapaikat"}
   {:label "ulkoilutampereenseutu.fi" :href "https://ulkoilutampereenseutu.fi/"}
   {:label "RetkiSuomi" :href "https://retkisuomi.fi/"}
   {:label "Kuntamaisema" :href "https://kuntamaisema.fi/"}
   {:label "Sweco" :href "https://www.sweco.fi/"}
   {:label "huts.fi" :href "https://huts.fi/"}
   {:label "Retkellä.fi" :href "https://retkellä.fi"}
   {:label "Trailmap" :href "https://trailmap.fi"}
   {:label "visithame.fi" :href "https://visithame.fi/"}
   {:label "Virma" :href "https://virma.fi"}
   {:label "Bikeland" :href "https://www.bikeland.fi/"}
   {:label "Luontoon.fi" :href "https://www.luontoon.fi/"}
   {:label "LIVERTTI" :href "https://activehealthylife.webnode.fi/"}
   {:label "Kuutoskaupunkivertailu" :href "https://kuutoskaupunkivertailu.fi/"}
   {:label "Toimio" :href "https://toimio.com/"}
   {:label "Olympiakomitea" :href "https://www.olympiakomitea.fi/"}
   {:label "Sitowise" :href "https://www.sitowise.com/fi/teknologia-ja-design/tuoteratkaisut/routa-infran-kunnossapitojarjestelma"}
   {:label "Luontotori.fi" :href "https://luontotori.fi/"}
   {:label "Trimble" :href "https://upa.trimble.com/fi-fi/tuotteet/julkishallinto"}
   {:label "Polkuopas" :href "https://polkuopas.fi"}])

(defn ->logo [locale {:keys [img full-height? jyu?]}]
  [:> Grid {:item true :xs 12 :sm "auto" :md "auto" :lg "auto" :xl "auto"}
   (if jyu?
     [jyu-partner-logo locale]
     [:img
      {:style
       (merge
         {:margin "1em" :max-width "200px" :max-height "100px"}
         (when full-height? ;; For IE11.
           {:height "100%"}))
       :src img}])])

(defn ->link [{:keys [label href color] :or {color "primary"}}]
  [:> Grid {:item true :xs 12 :md 6 :lg 3 :style {:text-align "center"}}
   [:> Link {:href href :variant "h6" :color color}
    label]])

(defn footer
  [{:keys [title bg-color title-style]
    :or {bg-color mui/gray1
         title-style {:opacity 0.7}}}
   & contents]

  [:> Grid
   {:container true
    :style
    {:background-color bg-color
     :padding "1em 2em 1em 2em"}}

   ;; Title
   [:> Grid {:item true :xs 12 :style {:margin-bottom "1em"}}
    ;; smUp
    [:> Typography
     {:variant "h5" :style title-style
      :sx {:display {:xs "block"
                     :sm "none"}}}
     title]
    ;; xsDown
    [:> Typography
     {:variant "h4" :style title-style
      :sx {:display {:xs "none"
                     :sm "block"}}}
     title]]

   ;; Content
   [:> Grid {:item true :xs 12}
    (into
      [:> Grid
       {:container true}]
      contents)]])

(def card-sx
  "Shared by the front page cards: link lists get the common hover/focus
  style, indigo icons and full-strength text."
  {"& .MuiListItemButton-root" mui/item-hover-sx
   "& .MuiListItemIcon-root" {:color mui/primary}
   "& .MuiListItemText-primary" {:font-weight 600}
   "& .MuiListItemText-secondary" {:color mui/ink}})

(def heading-link-sx
  {:text-decoration "none"
   "&:hover, &:focus-visible" mui/underline})

(def arrow-sx
  {"&:hover, &.Mui-focusVisible" {:background-color mui/turquoise-tint
                                  :color mui/primary}
   "&.Mui-focusVisible" mui/focus-ring})

(def text-link-sx
  "The \"> Go to ...\" buttons at the bottom of the cards."
  (mui/hover-sx nil))

(defn grid-card
  [{:keys [title style link link-text xs md lg xl]
    :or {xs 12 md 6 lg 6 xl 6}} & children]
  [:> Grid {:item true :xs xs :md md :lg lg :xl xl}
   [:> Card
    {:square true
     :sx card-sx
     :style
     (merge
       {:background-color "#fff" ; white card, turquoise rule
        :border-top (str "4px solid " mui/turquoise)
        :font-size "1.25em"
        :margin "8px"}
       style)}

    ;; Header
    [:> CardHeader
     (merge
       {:title title
        :action (when link
                  (r/as-element
                    [:> IconButton
                     {:href link
                      :color "secondary"
                      :sx arrow-sx}
                     [:> Icon "arrow_forward_ios"]]))}
       (when link
         {:titleTypographyProps
          {:component "a"
           :href link
           :sx heading-link-sx
           :style {:font-weight 600}}}))]

    ;; Content
    (into [:> CardContent] children)

    ;; Actions
    (when link-text
      [:> CardActions
       [:> Button {:variant :text :color "secondary" :href link
                   :sx text-link-sx}
        (str "> " link-text)]])]])

(defn grid-card-2
  [{:keys [title style link link-text xs md lg xl]
    :or {xs 12 md 6 lg 6 xl 6}} & children]
  [:> Grid {:item true :xs xs :md md :lg lg :xl xl}
   [:> Paper {:square true
              :sx card-sx
              :style
              (merge
                {:background-color "#fff" ; white card, turquoise rule
                 :border-top (str "4px solid " mui/turquoise)
                 :font-size "1.25em"
                 :height "360px"
                 :margin "8px"
                 :padding "16px 10px 0 16px"}
                style)}

    [:> Grid
     {:container true
      :spacing 2
      :justify-content "space-between"
      :style {:height "100%"}}

     ;; Header
     [:> Grid {:item true :xs 12}
      [:> Grid {:container true :justify-content "space-between"}
       [:> Grid {:item true :xs 11}
        [:> Typography
         (merge {:variant "h4"
                 :color "primary"
                 :style {:font-weight 700
                         :font-size "2rem"}
                 :sx {:text-decoration "none"}}
                (when link
                  {:component "a"
                   :href link
                   :sx heading-link-sx}))
         title]]
       [:> Grid {:item true :xs 1}
        (when link
          [:> IconButton {:href link :color "secondary" :sx arrow-sx}
           [:> Icon "arrow_forward_ios"]])]]]

     ;; Content
     (into [:> Grid {:item true :xs 12}] children)

     ;; Actions
     (when link-text
       [:> Grid {:item true :xs 12}
        [:> Grid
         {:container true
          :direction "row"
          :style {:height "100%"}
          :align-content "flex-end"}
         [:> Grid {:item true :xs 12}
          [:> Button
           {:variant "text"
            :style {:margin-bottom "-8px"}
            :color "secondary"
            :href link
            :sx text-link-sx}
           (str "> " link-text)]]]])]]])

(defn fb-plugin []
  (r/create-class
    {:component-did-mount
     (fn []
       (js/FB.XFBML.parse))
     :reagent-render
     (fn []
       [:> Grid {:container true :justify-content "center"}
        [:> Grid {:item true}
         [:div
          {:class "fb-page"
           :data-href "https://www.facebook.com/LIPASLiikuntapaikat"
           :data-tabs "timeline"
           :data-height "596"
           :data-small-header "false"
           :data-adapt-container-width "true"
           :data-hide-cover "true"
           :data-show-facepile "true"}]]])}))

(defn newsletter-signup []
  (r/with-let [open? (r/atom false)
               email (r/atom nil)]
    (let [tr (<== [:lipas.ui.subs/translator])
          user (<== [:lipas.ui.user.subs/user-data])]
      [:<>

       ;; Signup modal
       [:> Dialog
        {:open @open?
         :full-width true
         :on-close #(reset! open? false)
         :max-width "sm"}
        [:> DialogTitle
         (tr :newsletter/subscribe)]
        [:> DialogContent

         [:> Grid {:container true :spacing 2}
          ;; Email
          [:> Grid {:item true :xs 12}
           [text-fields/text-field
            {:value @email
             :full-width true
             :label (tr :lipas.user/email)
             :spec users-schema/email-schema
             :on-change #(reset! email %)}]]

          ;; Privacy policy
          [:> Grid {:item true :xs 12}
           [:> Link
            {:color "primary"
             :style {:margin-top "1em"}
             :href "/pdf/tietosuojailmoitus_lipas_uutiskirje.pdf"
             :target "_blank"}
            (tr :help/privacy-policy)]]]]

        [:> DialogActions
         [:> Button {:on-click #(reset! open? false)}
          (tr :actions/cancel)]
         [:> Button
          {:color "secondary"
           :disabled (not (m/validate users-schema/email-schema @email))
           :on-click
           (fn []
             (==> [::events/subscribe-newsletter {:email @email}])
             (reset! open? false))}
          (tr :newsletter/subscribe-short)]]]

       ;; Signup btn
       [:> Button
        {:color "secondary"
         :on-click (fn []
                     ;; Prefill from logged in user, if any. Must not be done
                     ;; during render or every keystroke gets overwritten.
                     (reset! email (:email user))
                     (reset! open? true))}
        (tr :newsletter/subscribe)]])))

(defn newsletter []
  (let [tr (<== [:lipas.ui.subs/translator])
        newsletter-data (<== [::subs/newsletter-data])
        newsletter-error (<== [::subs/newsletter-error])
        newsletter-in-progress? (<== [::subs/newsletter-in-progress?])]
    [:> Grid {:container true :spacing 2}
     [:> Grid {:item true :xs 12}
      (when newsletter-in-progress?
        [:> CircularProgress])

      (when (and (not newsletter-in-progress?)
                 (not (seq newsletter-data))
                 newsletter-error)
        [:> Typography (tr :newsletter/fetch-failed)])

      (when (and (not newsletter-in-progress?) newsletter-data)
        (into
          [:> List]
          (for [m newsletter-data]
            [:> ListItemButton {:component "a" :href (:url m) :target "_blank"}
             [:> ListItemIcon
              [:> Icon "mail_outline"]]
             [:> ListItemText
              {:primary (str (:send-time m) " | " (:title m))
               :secondary (:preview-text m)}]])))]

     [:> Grid {:item true :xs 12}
      [:> Grid {:container true :justify-content "space-between" :align-items "center"}

       [:> Grid {:item true}
        [newsletter-signup]]

       [:> Grid {:item true}
        [:> Link
         {:color "primary"
          :style {:margin-right "1em"}
          :href "/pdf/tietosuojailmoitus_lipas_uutiskirje.pdf"
          :target "_blank"}
         (tr :help/privacy-policy)]]]]]))

(defn- format-number [n]
  (when n
    (->> (str n)
         reverse
         (partition-all 3)
         (map #(apply str (reverse %)))
         reverse
         (str/join "\u00A0"))))

(defn- stat-item [{:keys [value label vertical?]}]
  [:> Grid {:item true
            :xs (if vertical? 12 6)
            :sm (if vertical? 12 6)
            :md (if vertical? 12 "auto")
            :style {:text-align "center"
                    :padding (if vertical? "0.4em 1em" "1em 2em")}}
   [:> Typography {:variant (if vertical? "h4" "h3")
                   :component "div"
                   :style {:font-weight 700
                           :color mui/primary
                           :line-height 1.2}}
    value]
   [:> Typography {:variant (if vertical? "body2" "body1")
                   :component "div"
                   :style {:font-weight 700
                           :margin-top "0.15em"
                           :color "rgba(0, 0, 0, 0.8)"}}
    label]])

(defn- stat-items [tr stats-data vertical?]
  [:<>
   [stat-item {:vertical? vertical?
               :value (format-number (:total-count stats-data))
               :label (tr :lipas-in-numbers/sports-facilities)}]
   [stat-item {:vertical? vertical?
               :value (format-number (:cities-updated-last-year stats-data))
               :label (tr :lipas-in-numbers/municipalities)}]
   [stat-item {:vertical? vertical?
               :value (format-number (:updated-last-year stats-data))
               :label (tr :lipas-in-numbers/updated-last-year)}]
   [stat-item {:vertical? vertical?
               :value (format-number (:updaters-last-year stats-data))
               :label (tr :lipas-in-numbers/updaters-last-year)}]])

;; Two layouts share one data fetch:
;;  :banner - full-width horizontal row (small/medium screens)
;;  :card   - compact vertical card that fills the empty top-right column on
;;            large screens
(defn lipas-in-numbers
  ([tr] (lipas-in-numbers tr :banner))
  ([tr variant]
   (let [stats-data   (<== [::subs/stats-data])
         in-progress? (<== [::subs/stats-in-progress?])
         card?        (= variant :card)]
     (when (or stats-data in-progress?)
       [:> Grid
        {:container true
         :direction (if card? "column" "row")
         ;; Translucent near-white backing so the Finland map shows through
         ;; (less "peittävä"), themed to match the surrounding cards: orange
         ;; headline, navy numbers, black labels.
         :style (merge {:background-color "rgba(250, 250, 250, 0.88)"}
                       (if card?
                         ;; Compact, content-sized, pushed to the right edge so
                         ;; more of the map stays visible.
                         {:padding "1.25em 1em"
                          :border-radius "8px"
                          :max-width "320px"
                          :margin-left "auto"
                          :box-shadow "0 1px 6px rgba(0, 0, 0, 0.15)"}
                         {:padding "1.5em 1em" :border-radius "8px"}))}

        ;; Heading
        [:> Grid {:item true :xs 12
                  :style {:text-align "center"
                          :margin-bottom (if card? "0.5em" "1em")}}
         [:> Typography {:variant (if card? "h6" "h4")
                         :component "h2"
                         :style {:font-weight 700
                                 :color mui/secondary}}
          (tr :lipas-in-numbers/headline)]]

        (if in-progress?
          ;; Loading
          [:> Grid {:item true :xs 12 :style {:text-align "center"}}
           [:> CircularProgress {:style {:color mui/secondary}}]]

          ;; Stats
          (when stats-data
            [:> Grid {:item true :xs 12}
             [:> Grid {:container true
                       :direction (if card? "column" "row")
                       :justify-content "center"
                       :align-items (if card? "stretch" "flex-start")}
              [stat-items tr stats-data card?]]]))]))))

(defn create-panel [tr]
  (r/with-let [snack-open? (r/atom true)]
    (let [newsletter-data (<== [::subs/newsletter-data])]
      [:> Grid {:container true}

       ;; Ephmeral snackbar
       (when (utils/ie?)
         [:> Snackbar
          {:open @snack-open?
           :ContentProps
           {:style
            {:background-color mui/primary
             :outline (str "1px solid " mui/gray3)}}
           :anchorOrigin {:horizontal "right" :vertical "bottom"}
           :message
           (r/as-element
             [:> Typography {:style {:color "white"}}
              (tr :notifications/ie)])
           :action
           (r/as-element
             [:> IconButton {:on-click #(reset! snack-open? false)}
              [:> Icon {:color "secondary"} "close"]])}])

       ;; Main section with background image
       [:> Grid
        {:container true
         :justify-content "flex-start"
         ;;:align-items ""
         :style
         {:padding "8px"
          :background-position "right center"
          :background-color mui/gray3
          :background-image "url('/img/brand/background_full.png')" ; hue-shifted copy
          :background-size "contain"
          :background-repeat "no-repeat"}}

        ;; Sports sites
        [:> Grid {:item true :xs 12 :md 12 :lg 8}
         [:> Grid {:container true}
          [grid-card-2
           {:title (tr :sport/headline)
            :link "/liikuntapaikat"
            :link-text (tr :actions/browse-to-map)}
           [:> Typography {:variant "body1" :style {:height "1.65em"}}
            (tr :sport/description)]
           [:ul
            [misc/li (tr :sport/up-to-date-information)]
            [misc/li (tr :sport/updating-tools)]
            [misc/li (tr :sport/analysis-tools)]
            [misc/li (tr :sport/open-interfaces)]]]

          ;; Ice stadiums portal
          ;; [grid-card
          ;;  {:title     (tr :ice/headline)
          ;;   :link      "/jaahalliportaali"
          ;;   :link-text (tr :actions/browse-to-portal)}
          ;;  [:> Typography {:variant "body1"}
          ;;   (tr :ice/description)]
          ;;  [:ul
          ;;   [misc/li (tr :ice/basic-data-of-halls)]
          ;;   [misc/li (tr :ice/entering-energy-data)]
          ;;   [misc/li (tr :ice/updating-basic-data)]]]

          ;; Swimming pools portal
          ;; [grid-card
          ;;  {:title     (tr :swim/headline)
          ;;   :link      "/uimahalliportaali"
          ;;   :link-text (tr :actions/browse-to-portal)}
          ;;  [:> Typography {:variant "body1"}
          ;;   (tr :swim/description)]
          ;;  [:ul
          ;;   [misc/li (tr :swim/basic-data-of-halls)]
          ;;   [misc/li (tr :swim/entering-energy-data)]
          ;;   [misc/li (tr :swim/updating-basic-data)]]]

          ;; Reports
          [grid-card-2
           {:title (tr :stats/headline)
            :link "/tilastot"
            :link-text (tr :stats/browse-to)}
           [:> Typography {:variant "body1" :style {:height "4em"}}
            (tr :stats/description)]
           [:ul
            [misc/li (tr :stats/bullet2)]
            [misc/li (tr :stats/bullet4)]
            [misc/li (tr :stats/bullet1)]
            [misc/li (tr :stats/bullet3)]]]

          ;; Open Data
          [grid-card-2 {:title (tr :open-data/headline)}
           [:> List

            ;; info
            [:> ListItemButton {:component "a" :href (:open-data links)}
             [:> ListItemIcon
              [:> Icon "info"]]
             [:> ListItemText {:primary "Info"}]]

            ;; Lipas-API
            [:> ListItemButton {:component "a" :href (:lipas-api links)}
             [:> ListItemIcon
              [:img
               {:style {:height "24px" :width "24px"}
                :src "/img/swagger_logo.svg"}]]
             [:> ListItemText {:primary "Lipas API"}]]

            ;; Geoserver
            [:> ListItemButton {:component "a" :href (:geoserver links)}
             [:> ListItemIcon
              [:img
               {:style {:height "24px" :width "24px"}
                :src "/img/geoserver_logo.svg"}]]
             [:> ListItemText "Geoserver"]]

            ;; Github
            [:> ListItemButton {:component "a" :href (:github links)}
             [:> ListItemIcon
              [:> SvgIcon
               [svg/github-icon]]]
             [:> ListItemText {:primary "GitHub"}]]

            ;; Creative commons
            [:> ListItemButton {:component "a" :href (:cc4.0 links)}
             [:> ListItemIcon
              [:> Icon "copyright"]]
             [:> ListItemText {:primary "CC 4.0"}]]]]

          ;; Help
          [grid-card-2 {:title (tr :help/headline)}

           [:> List

            ;; Help pages (they replace the old lipasinfo.fi pages)
            [:> ListItemButton {:on-click #(==> [:lipas.ui.help.events/open-dialog])}
             [:> ListItemIcon
              [:> Icon "library_books"]]
             [:> ListItemText (tr :help/headline)]]

            ;; Youtube
            [:> ListItemButton {:component "a" :href (:youtube links)}
             [:> ListItemIcon
              [:> Icon "video_library"]]
             [:> ListItemText "Youtube"]]

            ;; Email
            [:> ListItemButton {:component "a" :href "mailto:lipas@lvv.fi"}
             [:> ListItemIcon
              [:> Icon "email"]]
             [:> ListItemText "lipas@lvv.fi"]]

            ;; Phone
            [:> ListItemButton {:component "a" :href "tel:+358400247980"}
             [:> ListItemIcon
              [:> Icon "phone"]]
             [:> ListItemText "0400 247 980"]]

            ;; Register
            [:> ListItemButton {:component "a" :href "/rekisteroidy"}
             [:> ListItemIcon
              [:> Icon "group_add"]]
             [:> ListItemText (tr :register/link)]]]]]]

        ;; LIPAS in numbers — compact card filling the empty top-right column.
        ;; Large screens only; smaller screens get the full-width banner below.
        [:> Grid {:item true :xs 12 :lg 4
                  :sx {:display {:xs "none" :lg "block"}}
                  :style {:padding "8px"}}
         [lipas-in-numbers tr :card]]

        ;; [grid-card {:md 6 :lg 4}
        ;;  [fb-plugin]]

        ;; Newsletter
        (when (seq newsletter-data)
          [grid-card {:xs 12 :md 12 :lg 8 :xl 8 :title (tr :newsletter/headline)}
           [newsletter]])

        ;; Known LIPAS users
        [grid-card {:xs 12 :md 12 :lg 12 :xl 8 :title (tr :data-users/headline)}
         (into
           [:> Grid {:container true :spacing 2}]
           (map ->link known-users))
         [:> Grid {:container true :spacing 2 :style {:margin-top "1em"}}
          [:> Grid {:item true}
           [:> Typography {:variant "h6" :color "primary"}
            (tr :data-users/data-user?)]]
          [:> Grid {:item true}
           [:> Link
            {:underline "always"
             :variant "h6"
             :color "secondary"
             :href
             (utils/->mailto
               {:email "lipas@lvv.fi"
                :subject (tr :data-users/email-subject)
                :body (tr :data-users/email-body)})}
            (tr :data-users/tell-us)]]]]]

       ;; LIPAS in numbers — full-width banner for small/medium screens.
       ;; Large screens show the compact card in the hero's top-right instead.
       [:> Grid {:item true :xs 12
                 :sx {:display {:xs "block" :lg "none"}}}
        [lipas-in-numbers tr :banner]]

       ;;Partner logos
       [footer {:title (tr :partners/headline)
                :title-style {:color mui/secondary}
                :bg-color mui/gray2}
        (into
          [:> Grid {:container true :align-items "center" :spacing 4}]
          (map (partial ->logo (tr)) logos))]])))

(defn main []
  (let [tr (<== [:lipas.ui.subs/translator])]
    [create-panel tr]))
