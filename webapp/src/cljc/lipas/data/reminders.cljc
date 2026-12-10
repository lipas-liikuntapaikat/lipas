(ns lipas.data.reminders)

(def statuses
  {"pending"  {:fi "Odottaa lähetystä"
               :se "Väntar på att skickas"
               :en "Waiting to be sent"}
   "sent"     {:fi "Lähetetty"
               :se "Skickad"
               :en "Sent"}
   "canceled" {:fi "Peruutettu"
               :se "Avbruten"
               :en "Canceled"}})
