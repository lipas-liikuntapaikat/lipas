(ns lipas.data.ice-stadiums)

(def size-categories
  {"small"       {:fi "Pieni kilpahalli > 500 hlö"
                  :en "Small > 500 persons"
                  :se "Liten tävlingshall > 500 pers."}
   "competition" {:fi "Kilpahalli < 3000 hlö"
                  :en "Competition < 3000 persons"
                  :se "Tävlingshall < 3000 pers."}
   "large"       {:fi "Suurhalli > 3000 hlö"
                  :en "Large > 3000 persons"
                  :se "Storhall > 3000 pers."}})

;; Lauhdelämmön pääkäyttökohde
(def condensate-energy-targets
  {"hall-heating"              {:fi "Hallin lämmitys"
                                :en "Hall heating"
                                :se "Uppvärmning av hallen"}
   "other-space-heating"       {:fi "Muun tilan lämmitys"
                                :en "Other heating"
                                :se "Uppvärmning av andra utrymmen"}
   "track-heating"             {:fi "Ratapohjan lämmitys"
                                :en "Track heating"
                                :se "Uppvärmning av banbotten"}
   "snow-melting"              {:fi "Lumensulatus"
                                :en "Snow melting"
                                :se "Snösmältning"}
   "maintenance-water-heating" {:fi "Jäänhoitoveden lämmitys"
                                :en "Maintenance water heating"
                                :se "Uppvärmning av spolvatten"}
   "service-water-heating"     {:fi "Käyttöveden lämmitys"
                                :en "Service water heating"
                                :se "Uppvärmning av bruksvatten"}})

;; Kylmäaine
(def refrigerants
  {"R134A" {:fi "R134A"
            :en "R134A"
            :se "R134A"}
   "R404A" {:fi "R404A"
            :en "R404A"
            :se "R404A"}
   "R407A" {:fi "R407A"
            :en "R407A"
            :se "R407A"}
   "R407C" {:fi "R407C"
            :en "R407C"
            :se "R407C"}
   "R717"  {:fi "R717"
            :en "R717"
            :se "R717"}
   "CO2"   {:fi "CO2 (hiilidioksidi)"
            :en "CO2"
            :se "CO2 (koldioxid)"}
   "R22"   {:fi "R22"
            :en "R22"
            :se "R22"}})

;; Kylmäliuos
(def refrigerant-solutions
  {"cacl"            {:fi "CaCl"
                      :en "CaCl"
                      :se "CaCl"}
   "freezium"        {:fi "Freezium"
                      :en "Freezium"
                      :se "Freezium"}
   "water-glycol"    {:fi "Vesi-glykoli"
                      :en "Water-glycol"
                      :se "Vatten-glykol"}
   "ethanol-water"   {:fi "Etanoli-vesi"
                      :en "Ethanol-water"
                      :se "Etanol-vatten"}
   "CO2"             {:fi "CO2"
                      :en "CO2"
                      :se "CO2"}
   "H2ONH3"          {:fi "H2O/NH3"
                      :en "H2O/NH3"
                      :se "H2O/NH3"}
   "ethylene-glycol" {:fi "Etyleeniglykoli"
                      :en "Ethylene glycol"
                      :se "Etylenglykol"}})

;; LTO_tyyppi
(def heat-recovery-types
  {"thermal-wheel"        {:fi "Pyörivä"
                           :en "Thermal wheel"
                           :se "Roterande värmeväxlare"}
   "liquid-circulation"   {:fi "Nestekierto"
                           :en "Liquid circulation"
                           :se "Vätskekopplad värmeåtervinning"}
   "plate-heat-exchanger" {:fi "Levysiirrin"
                           :en "Plate heat exchanger"
                           :se "Plattvärmeväxlare"}})

;; Ilmankuivaustapa
(def dryer-types
  {"munters"      {:fi "Muntters"
                   :en "Munters"
                   :se "Munters"}
   "cooling-coil" {:fi "Jäähdytyspatteri"
                   :en "Cooling coil"
                   :se "Kylbatteri"}
   "none"         {:fi "Ei ilmankuivausta"
                   :en "None"
                   :se "Ingen luftavfuktning"}})

;; Ilm.kuiv.käyttötapa
(def dryer-duty-types
  {"manual"    {:fi "Manuaali"
                :en "Manual"
                :se "Manuell"}
   "automatic" {:fi "Automaattinen"
                :en "Automatic"
                :se "Automatisk"}})

;; Lämpöpumpputyyppi
(def heat-pump-types
  {"air-source"         {:fi "Ilmalämpöpumppu"
                         :en "Air source"
                         :se "Luft/luftvärmepump"}
   "air-water-source"   {:fi "Ilma-vesilämpöpumppu"
                         :en "Air-water source"
                         :se "Luft/vattenvärmepump"}
   "ground-source"      {:fi "Maalämpöpumppu"
                         :en "Ground source"
                         :se "Jordvärmepump"}
   "exhaust-air-source" {:fi "Poistoilmalämpöpumppu"
                         :en "Exhaust air source"
                         :se "Frånluftsvärmepump"}
   "none"               {:fi "Ei lämpöpumppua"
                         :en "None"
                         :se "Ingen värmepump"}})

;; Jäänhoitokoneen polttoaine
(def ice-resurfacer-fuels
  {"gasoline"    {:fi "Bensiini"
                  :en "Gasoline"
                  :se "Bensin"}
   "natural-gas" {:fi "Maakaasu"
                  :en "Natural gas"
                  :se "Naturgas"}
   "propane"     {:fi "Propaani"
                  :en "Propane"
                  :se "Propan"}
   "LPG"         {:fi "Nestekaasu"
                  :en "LPG"
                  :se "Flytgas"}
   "electicity"  {:fi "Sähkö"
                  :en "Electricity"
                  :se "El"}})
