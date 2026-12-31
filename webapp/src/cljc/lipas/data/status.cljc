(ns lipas.data.status)

(def statuses
  {"planning"
   {:fi "Vedos"
    :se "Planering"
    :en "Planning"}
   "planned"
   {:fi "Suunniteltu"
    :se "Planerad"
    :en "Planned"}
   "active"
   {:fi "Toiminnassa"
    :se "Aktiv"
    :en "Active"}
   "out-of-service-temporarily"
   {:fi "Poistettu käytöstä väliaikaisesti"
    :se "Tillfälligt ur funktion"
    :en "Temporarily out of service"}
   "out-of-service-permanently"
   {:fi "Poistettu käytöstä pysyvästi"
    :se "Permanent ur funktion"
    :en "Out of service"}
   "incorrect-data"
   {:fi "Väärä tieto"
    :se "Fel information"
    :en "Incorrect data"}})

(def out-of-service
  "Statuses of closed sites, whether they reopen or not."
  #{"out-of-service-temporarily" "out-of-service-permanently"})

(defn out-of-service-label
  "The status in words when the site is closed, otherwise nil."
  [status locale]
  (when (out-of-service status)
    (get-in statuses [status locale])))
