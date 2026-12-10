(ns lipas.data.feedback)

(def types
  {:feedback.type/generic     {:fi "Yleinen palaute" :se "Allmän feedback" :en "General feedback"}
   :feedback.type/bug         {:fi "Virhe sovelluksessa" :se "Fel i applikationen" :en "Bug or malfunction"}
   :feedback.type/improvement {:fi "Parannusehdotus" :se "Förbättringsförslag" :en "Improvement"}
   :feedback.type/bad-data    {:fi "Väärä tai puutteellinen tieto" :se "Felaktig eller bristfällig information" :en "Wrong information"}})
