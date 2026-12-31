(ns lipas.ui.mui
  (:require ["@mui/material/styles" :refer [createTheme ThemeProvider useTheme]]
            ["@mui/material/useMediaQuery$default" :as useMediaQuery]
            [camel-snake-kebab.core :refer [convert-case]]
            [camel-snake-kebab.extras :refer [transform-keys]]
            [clojure.string :as str]
            [lipas.utils :as utils]
            [reagent.core :as r]))

(defn keyword->PasCamelCase
  "Converts keywords to PascalCase or camelCase
  respecting case of the first character."
  [kw & rest]
  (keyword (convert-case identity str/capitalize "" (name kw) rest)))

(comment
  (= (keyword->PasCamelCase :kissa-metso) :kissaMetso)
  (= (keyword->PasCamelCase :Kissa-metso) :KissaMetso))

(defn ->mui-theme
  "Keyword keys are camelCased (:background-color → backgroundColor); string
  keys are CSS selectors (\"&.Mui-focusVisible\") and are kept as they are."
  [opts]
  (->> opts
       (transform-keys #(if (keyword? %) (keyword->PasCamelCase %) %))
       clj->js
       createTheme))

;; Brand tokens from LVV's visual guide (v1.0, 2025); indigo-dark (hover)
;; and ink are ours. off-white is the guide's green-grey at 30 %.
(def indigo "#00008e")
(def indigo-dark "#09005b")
(def turquoise "#92d1d6")
(def green "#358272")
(def salmon "#ff958c")
(def mid-blue "#465bd2")
(def off-white "#f9f9f6")
;; The guide's turquoise at 30 %: the hover/focus background of links and
;; menu items (indigo on it is 13:1).
(def turquoise-tint "#def1f3")
(def ink "#2a2a2a")
(def font-family "'Source Sans 3', Aptos, sans-serif")

(def primary indigo)
(def primary2 "rgba(0, 0, 142, 0.5)")
(def primary3 "rgba(0, 0, 142, 0.3)")
;; Green is the only accent that passes AA both as text on white and behind
;; white text (4.58:1); salmon/turquoise are surfaces only.
(def secondary green)
(def secondary2 "rgba(53, 130, 114, 0.9)")
(def secondary3 "rgba(53, 130, 114, 0.5)")
;; Map selection/highlight: salmon fill, indigo stroke (7:1 between them).
(def highlight salmon)
(def highlight2 "rgba(255, 149, 140, 0.9)")
(def gold mid-blue)
;; gray1 stays a neutral grey: charts use it as the "unknown" data colour.
(def gray1 "rgba(199, 201, 200, 1.0)")
(def gray2 off-white)
(def gray3 off-white)

;; Hover and keyboard focus look the same on every link-like element, so it
;; is always clear what is clickable and where the pointer or focus is: the
;; label is underlined and the background takes the turquoise tint. Keyboard
;; focus also gets the focus ring.
(def underline
  {:text-decoration "underline"
   :text-decoration-thickness "1px"
   :text-underline-offset "3px"})

(def focus-ring
  {:outline (str "3px solid " mid-blue)
   :outline-offset "-3px"})

(defn hover-sx
  "sx for a clickable item: tint + underlined label on hover and keyboard
  focus. `label` is the CSS selector of the text to underline, relative to
  the item; nil underlines the item's own text."
  [label]
  {"&:hover, &.Mui-focusVisible"
   (merge {:background-color turquoise-tint}
          (if label {label underline} underline))
   "&.Mui-focusVisible" focus-ring})

;; List items with a ListItemText label: menus and link lists.
(def item-hover-sx (hover-sx "& .MuiListItemText-primary"))

(def icon-hover-sx
  "sx for an icon-only button on a light background: it has no text to
  underline, so hover and focus draw a bar under the icon instead, on the
  tint, with the icon in indigo."
  {:border-radius 0
   :position "relative"
   "&::after" {:content "\"\""
               :position "absolute"
               :left "20%"
               :right "20%"
               :bottom "4px"
               :height "2px"
               :background-color "currentColor"
               :opacity 0}
   "&:hover, &.Mui-focusVisible" {:background-color turquoise-tint
                                  :color primary}
   "&:hover::after, &.Mui-focusVisible::after" {:opacity 1}
   "&.Mui-focusVisible" focus-ring})

(def ^:private hover-focus "&:hover, &.Mui-focusVisible")

(def ^:private item-hover
  "Hover/focus of a list or menu item: tint, and the label underlined. With a
  ListItemText only its primary line is underlined, not the description."
  {:background-color turquoise-tint
   "& .MuiListItemText-primary" underline
   "&:not(:has(.MuiListItemText-root))" underline})

(def ^:private item-overrides
  {:root {hover-focus item-hover
          "&.Mui-selected:hover, &.Mui-selected.Mui-focusVisible" item-hover
          "&.Mui-focusVisible" focus-ring}})

(def ^:private light-hover-overrides
  "LVV's hover/focus style for the light theme, so every screen gets it, not
  only the ones that set it themselves: tint, underlined text (a bar under an
  icon), and the focus ring for the keyboard."
  {:MuiListItemButton {:styleOverrides item-overrides}
   :MuiMenuItem {:styleOverrides item-overrides}
   :MuiButton {:styleOverrides
               {:text {hover-focus (merge {:background-color turquoise-tint} underline)}
                :outlined {hover-focus (merge {:background-color turquoise-tint} underline)}
                :root {"&.Mui-focusVisible" focus-ring}}}
   ;; The icon keeps its own colour (a red delete stays red); the bar takes it.
   :MuiIconButton {:styleOverrides
                   {:root (update icon-hover-sx "&:hover, &.Mui-focusVisible" dissoc :color)}}
   ;; Icon buttons inside inputs (clear, open, show password) keep the tint
   ;; but get no bar: it would read as part of the input's own underline.
   :MuiInputAdornment {:styleOverrides {:root {"& .MuiIconButton-root::after" {:display "none"}}}}
   :MuiAutocomplete {:styleOverrides
                     {:endAdornment {"& .MuiIconButton-root::after" {:display "none"}}
                      :listbox {"& .MuiAutocomplete-option.Mui-focused, & .MuiAutocomplete-option[aria-selected=\"true\"].Mui-focused"
                                (merge {:background-color turquoise-tint} underline)}}}
   :MuiAccordionSummary {:styleOverrides
                         {:root {hover-focus {:background-color turquoise-tint
                                              "& .MuiTypography-root" underline}
                                 "&.Mui-focusVisible" focus-ring}}}
   :MuiTableRow {:styleOverrides {:root {"&.MuiTableRow-hover:hover" {:background-color turquoise-tint}}}}
   :MuiTab {:styleOverrides {:root {hover-focus (merge {:background-color turquoise-tint} underline)
                                    "&.Mui-focusVisible" focus-ring}}}
   :MuiToggleButton {:styleOverrides {:root {hover-focus {:background-color turquoise-tint}
                                             "&.Mui-focusVisible" focus-ring}}}
   :MuiLink {:styleOverrides {:root {"&:focus-visible" focus-ring}}}
   ;; Indigo title bars (full-screen dialogs): the light theme's indigo
   ;; headings would vanish there, so text takes the bar's white; icon
   ;; buttons behave as on the dark theme's bars.
   :MuiAppBar {:styleOverrides
               {:colorPrimary {"& .MuiTypography-root" {:color "inherit"}
                               "& .MuiIconButton-root::after" {:display "none"}
                               "& .MuiIconButton-root:hover, & .MuiIconButton-root.Mui-focusVisible"
                               {:color primary}}}}})

(def ^:private dark-hover-overrides
  "On the indigo bars icon buttons turn into a tinted square with an indigo
  icon, like the main menu button."
  {:MuiIconButton {:styleOverrides
                   {:root {:border-radius 0
                           hover-focus {:background-color turquoise-tint
                                        :color primary}
                           "&.Mui-focusVisible" focus-ring}}}})

(def headline-aleo
  {:font-family font-family
   :font-weight 700})

(def headline-common
  {:font-family font-family
   :font-weight 700})

(def ^:private base-styles
  {;; Square corners everywhere; the only rounding is LVV's
   ;; "drop" (one square corner), used for floating buttons below.
   :shape {:border-radius 0}
   :typography
   {:font-family font-family

    :h1 headline-common
    :h2 headline-common
    :h3 headline-common
    :h4 headline-common
    :h5 headline-common
    :h6 headline-common

    :body1
    {:font-weight 400
     :line-height 1.5}
    ;; Regular like body1. It was bold (JYU, 2018) for the front page's
    ;; bullet lists; since MUI v4 tables, alerts and list descriptions use
    ;; body2 too, so places that want emphasis set 600 themselves.
    :body2
    {:font-weight 400
     :line-height 1.5}
    ;; LVV's emphasis weight; it was lighter (500) than the body2 under it.
    :subtitle2
    {:font-weight 600}
    :button
    {:font-weight 600
     :text-transform "none"}}
   :palette
   {:mode "dark"
    :primary {:main primary :dark indigo-dark}
    ;; On indigo chrome the accent is turquoise with indigo text (8.7:1),
    ;; like the primary button on LVV's site.
    :secondary {:main turquoise :contrastText indigo}
    :gray1 {:main gray1}
    ;; MUI's default orange (#ed6c02, 3.1:1) and light blue (#0288d1,
    ;; 3.9:1) fail AA as text on white. These pass: 5.0:1 and 5.7:1.
    :warning {:main "#b45309"}
    :info {:main mid-blue}
    :text {:disabled "rgba(255,255,255,0.88)"}}
   :components
   {:MuiCardHeader {:styleOverrides {:title {:fontSize "2rem"}
                                     :action {:mt 0}}}
    :MuiTooltip {:styleOverrides {:tooltip {:fontSize "0.8rem"}}}
    :MuiStepIcon {:styleOverrides {:root {:fill "rgba(0,0,0,0.5)"}}}
    :MuiInputLabel {:styleOverrides {:root {:color "gray"}
                                     :shrink {:color "inherit"}}}
    ;; MUI v4 used body2 font-size for <body>
    :MuiCssBaseline {:styleOverrides {:body {:fontSize "0.875rem"
                                             :lineHeight 1.43
                                             :letterSpacing "0.01071rem"
                                             ;; Use light mode background color for <body>
                                             :backgroundColor off-white}}}
    :MuiButton {:styleOverrides {:root {:borderRadius 0}}}
    ;; Floating buttons take the drop shape: round, bottom-right corner
    ;; square. Default ones are white with an indigo icon.
    ;; A disabled one is solid grey: MUI's default is see-through, which
    ;; lets whatever is behind it show through the button.
    :MuiFab {:styleOverrides {:circular {:borderRadius "50% 50% 0 50%"}
                              :extended {:borderRadius "24px 24px 0 24px"}
                              :root {"&.Mui-disabled" {:backgroundColor "#e4e4e4"
                                                       :color "rgba(0,0,0,0.38)"}}}
             :variants [{:props {:color "default"}
                         :style {:backgroundColor "#fff"
                                 :color primary
                                 hover-focus {:backgroundColor turquoise-tint}
                                 "&.Mui-focusVisible" focus-ring}}]}
    :MuiAppBar {:styleOverrides {:root {;; Disable gradient
                                        :backgroundImage "none"}}}
    :MuiLink {:defaultProps {:underline "hover"}}
    :MuiIconButton {:defaultProps {:size "large"}}
    :MuiStepLabel {:styleOverrides {:label {:fontWeight 500}}}}})

(def jyu-styles-dark
  (utils/deep-merge base-styles {:components dark-hover-overrides}))

(def jyu-styles-light
  (utils/deep-merge
    base-styles
    {:palette
     {:mode "light"
      :secondary {:main secondary :contrastText "#fff"}
      :text {:primary ink :disabled "rgba(0,0,0,0.88)"}}
     :typography
     {:body1 {:color ink}
      :body2 {:color ink}
      :h1 {:color primary} :h2 {:color primary} :h3 {:color primary}
      :h4 {:color primary} :h5 {:color primary} :h6 {:color primary}}
     :components
     (utils/deep-merge
       {:MuiCardHeader {:styleOverrides {:title {:color primary}}}}
       light-hover-overrides)}))

(def jyu-theme-dark (->mui-theme jyu-styles-dark))
(def jyu-theme-light (->mui-theme jyu-styles-light))

(comment
  (-> jyu-theme-dark (js->clj :keywordize-keys true)))

;; ThemeProvider uses a named export, not $default — keep as alias
(def mui-theme-provider (r/adapt-react-class ThemeProvider))

(defn use-width []
  (let [theme (useTheme)
        breakpoints (.-breakpoints theme)
        sm (useMediaQuery (.up breakpoints "sm"))
        md (useMediaQuery (.up breakpoints "md"))
        lg (useMediaQuery (.up breakpoints "lg"))
        xl (useMediaQuery (.up breakpoints "xl"))]
    (cond
      xl "xl"
      lg "lg"
      md "md"
      sm "sm"
      :else "xs")))
