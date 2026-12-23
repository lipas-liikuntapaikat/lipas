(ns lipas.backend.org-grants
  "Edit grants in bulk: letting an org maintain sites it does not own.

  A site's :edit-grants lists the orgs that may edit it besides its owner org.
  The owner org's admin shares its sites one at a time (core/grant-site-edit!).
  This namespace covers what that flow cannot:

  - `grant!`: a LIPAS admin gives an org edit access to sites that have no owner
    org, e.g. an association that maintains the outdoor routes of municipalities
    that aren't organizations in LIPAS. The :owner label is not touched.
  - `waive!`: an org gives up edit access it was granted. Like releasing
    ownership this only sheds authority, so it is self-service for the org's
    admin whoever granted the access.

  A later take-over by the real owner keeps the grants; a release drops them
  (see lipas.backend.org-takeover)."
  (:require [clojure.java.jdbc :as jdbc-old]
            [honey.sql :as hsql]
            [lipas.backend.core :as core]
            [lipas.backend.db.db :as db]
            [lipas.backend.org-takeover :as org-takeover]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn- granted?
  [org-id site]
  (contains? (set (map str (:edit-grants site))) (str org-id)))

(defn preview
  "Sites matching `site-filter` that `org-id` could be granted edit access to.

  `site-filter` has the axes of an ownership rule plus :statuses, all
  AND-combined. At least one ownership axis is required; without one nothing
  matches. The filter is a one-off search and is deliberately not stored as the
  org's ownership rule: the org's admins may request OWNERSHIP of whatever that
  rule matches.

  Matches that can't be granted here are only counted: :owned-count have an
  owner org (whose admin does the sharing), :granted-count the org can already
  edit through a grant."
  [db org-id {:keys [statuses] :as site-filter}]
  (let [axes (org-takeover/ownership-clauses site-filter)
        rows (when (seq axes)
               (jdbc/execute! db
                              (hsql/format
                                {:select   [:lipas_id
                                            :type_code
                                            :city_code
                                            [[:->> :document [:inline "name"]] :name]
                                            [[:->> :document [:inline "owner"]] :owner]
                                            [[:->> :document [:inline "owner-org-id"]] :owner-org-id]
                                            [[:coalesce
                                              [:jsonb_exists [:-> :document [:inline "edit-grants"]] (str org-id)]
                                              [:inline false]]
                                             :granted]]
                                 :from     [:sports_site_current]
                                 :where    (into [:and]
                                                 (cond-> axes
                                                   (seq statuses)
                                                   (conj [:in [:->> :document [:inline "status"]] (vec statuses)])))
                                 :order-by [[[:->> :document [:inline "name"]] :asc]]})
                              {:builder-fn rs/as-unqualified-kebab-maps}))
        {:keys [owned granted grantable]} (group-by (fn [{:keys [owner-org-id granted]}]
                                                      (cond
                                                        owner-org-id :owned
                                                        granted      :granted
                                                        :else        :grantable))
                                                    rows)]
    {:sites         (mapv (fn [row]
                            (-> row
                                (select-keys [:lipas-id :name :owner :type-code])
                                (assoc :city-code (parse-long (:city-code row)))))
                          grantable)
     :owned-count   (count owned)
     :granted-count (count granted)}))

(defn- update-grants!
  "Append a revision to each of the `lipas-ids` sites that passes `eligible?`,
  with `f` applied to its grants (strings). Returns the number of sites changed.
  Eligibility is decided on the rows read in the transaction, so a list that has
  gone stale since the user saw it cannot change a site it shouldn't."
  [db search org-id actor lipas-ids eligible? f]
  (jdbc-old/with-db-transaction [tx db]
    (->> (db/get-sports-sites-by-lipas-ids tx lipas-ids)
         (map core/enrich-activities)
         (filter eligible?)
         (map (fn [site]
                (assoc site
                       :edit-grants   (f (mapv str (:edit-grants site)))
                       :acting-org-id (str org-id))))
         (org-takeover/append-revisions! tx db search actor)
         count)))

(defn grant!
  "Grant `org-id` edit access to the `lipas-ids` sites that have no owner org.
  Sites that have one, already granted ones and unknown ids are skipped and
  counted. Trusted path: the route limits this to LIPAS admins."
  [db search org-id actor lipas-ids]
  (let [n (update-grants! db search org-id actor lipas-ids
                          #(and (nil? (:owner-org-id %)) (not (granted? org-id %)))
                          #(conj % (str org-id)))]
    {:sites-granted n
     :sites-skipped (- (count (distinct lipas-ids)) n)}))

(defn waive!
  "Give up the edit access `org-id` has been granted on the `lipas-ids` sites.
  Other orgs' grants and the ownership stay as they are. Sites without a grant
  to the org are skipped and counted. Trusted path: the route requires
  :org/manage on the org."
  [db search org-id actor lipas-ids]
  (let [n (update-grants! db search org-id actor lipas-ids
                          #(granted? org-id %)
                          #(filterv (complement #{(str org-id)}) %))]
    {:sites-waived  n
     :sites-skipped (- (count (distinct lipas-ids)) n)}))
