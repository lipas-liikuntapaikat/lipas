(ns lipas.ui.unsaved
  "Unsaved edits in the map's forms (a sports site's, a new site's, a
   LOI's), and what keeps them from being lost without a word: leaving
   within the app (lipas.ui.routes) and logging out ask first, and the
   browser asks before the page itself is left (reload, closing the tab,
   an address typed, an external link)."
  (:require [re-frame.core :as rf]
            [re-frame.db :as rf-db]))

(defn unsaved-edits
  "The edits in `db` that no save has stored, or nil. An edit counts from
   the moment its form opens, changed or not, as the forms' own Discard
   asks either way. A new site's or LOI's form counts once its type is
   chosen: before that there is nothing in it to lose."
  [{:keys [sports-sites new-sports-site loi]}]
  (let [{:keys [adding? type data]} new-sports-site
        loi-mode (:view-mode loi)]
    (not-empty
      (cond-> []
        ;; A save under way closes the form at once (it routes the map
        ;; away from the site, map.events/save-edits): the edit is the
        ;; save's now, and a failed save brings it back.
        (not (:save-in-progress? sports-sites))
        (into (keep (fn [[lipas-id site]]
                      (when (and (number? lipas-id) (seq (:editing site)))
                        {:kind :sports-site :lipas-id lipas-id})))
              sports-sites)

        (and adding? (or type data))
        (conj {:kind :new-sports-site})

        (= :editing loi-mode)
        (conj {:kind :loi})

        ;; Adding a site opens a new LOI's form too (map.events/
        ;; start-adding-new-site). It stays :adding after the add ends;
        ;; `adding?` tells whether the add still goes on.
        (and adding? (= :adding loi-mode) (:loi-type (:editing loi)))
        (conj {:kind :new-loi})))))

(defn editing-site?
  "Whether the site `lipas-id` has an unsaved edit open."
  [lipas-id]
  (boolean (some #{{:kind :sports-site :lipas-id lipas-id}}
                 (unsaved-edits @rf-db/app-db))))

(def ^:dynamic *leaving?*
  "True while a leave the user agreed to runs: the edits it discards are
   still in app-db then (their discard events are queued, not yet
   handled), and the navigation must not ask again."
  false)

(defn must-ask?
  "Whether leaving what the user is editing now needs their consent."
  []
  (and (not *leaving?*)
       (some? (unsaved-edits @rf-db/app-db))))

(defn- discard-event
  "Ends `edit` without asking, as its form's Discard does once confirmed."
  [{:keys [kind lipas-id]}]
  (case kind
    :sports-site [:lipas.ui.map.events/discard-edits-confirmed lipas-id]
    :new-sports-site [:lipas.ui.map.events/discard-new-site-confirmed]
    (:loi :new-loi) [:lipas.ui.loi.events/discard-edits-confirmed]))

(defn- leave!
  [go! discard?]
  (when discard?
    ;; All of them: an add's other form (site or LOI) would otherwise
    ;; outlive the leave out of sight. The map module is loaded, as
    ;; editing happens only there.
    (doseq [event (distinct (map discard-event (unsaved-edits @rf-db/app-db)))]
      (rf/dispatch event)))
  (binding [*leaving?* true]
    (go!)))

(rf/reg-event-fx ::ask-to-leave
  (fn [{:keys [db]} [_ go! discard?]]
    (let [tr (:translator db)]
      {:dispatch [:lipas.ui.events/confirm-with
                  {:title (tr :confirm/leave-unsaved-title)
                   :message (tr :confirm/leave-unsaved-message)
                   :cancel-label (tr :confirm/keep-editing)
                   :confirm-label (tr :confirm/leave-without-saving)
                   :dismissible? true
                   :on-confirm #(leave! go! discard?)}]})))

(defn ask-to-leave!
  "Asks whether to leave the unsaved edits; if the user agrees, discards
   them and calls `go!`, which then must not ask again (*leaving?*). With
   `:discard?` false the edits are left for `go!` to drop, as a logout
   resets app-db."
  [go! & {:keys [discard?] :or {discard? true}}]
  (rf/dispatch [::ask-to-leave go! discard?]))

(defn leave-edits!
  "Calls `go!`, which leaves what the user is editing: at once when nothing
   is unsaved, otherwise once the user agrees (ask-to-leave!)."
  [go! & {:keys [discard?] :or {discard? true}}]
  (if (must-ask?)
    (ask-to-leave! go! :discard? discard?)
    (go!)))

;;; Leaving the page ;;;

(defonce ^:private on-beforeunload
  (fn [^js e]
    ;; The browser asks with its own words. preventDefault is the
    ;; standard way to have it ask, returnValue the older one.
    (.preventDefault e)
    (set! (.-returnValue e) "")))

(defn- sync-unload-guard! [_ _ old new]
  (when-not (and (identical? (:sports-sites old) (:sports-sites new))
                 (identical? (:new-sports-site old) (:new-sports-site new))
                 (identical? (:loi old) (:loi new)))
    (if (unsaved-edits new)
      (.addEventListener js/window "beforeunload" on-beforeunload)
      (.removeEventListener js/window "beforeunload" on-beforeunload))))

(defn start-unload-guard!
  "Has the browser ask before the page is left while there are unsaved
   edits. The listener is there only then, as advised: in Firefox a
   beforeunload listener keeps the page out of the back/forward cache."
  []
  (add-watch rf-db/app-db ::unload-guard
             (fn [k r old new] (sync-unload-guard! k r old new))))

(defn release-page!
  "Lets the page be left without the browser's question: for a leave the
   user has agreed to already. The question comes back with the next
   change to the edits."
  []
  (.removeEventListener js/window "beforeunload" on-beforeunload))
