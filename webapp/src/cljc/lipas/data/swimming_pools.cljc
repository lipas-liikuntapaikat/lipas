(ns lipas.data.swimming-pools)

(def pool-types
  {"main-pool"         {:fi "Pääallas"
                        :se "Huvudbassäng"
                        :en "Main pool"}
   "diving-pool"       {:fi "Hyppyallas"
                        :se "Hoppbassäng"
                        :en "Diving pool"}
   "multipurpose-pool" {:fi "Monitoimiallas"
                        :se "Multifunktionell bassäng"
                        :en "Multi-purpose pool"}
   "teaching-pool"     {:fi "Opetusallas"
                        :se "Undervisningsbassäng"
                        :en "Teaching pool"}
   "paddling-pool"     {:fi "Kahluuallas"
                        :se "Plaskbassäng"
                        :en "Paddling pool"}
   "childrens-pool"    {:fi "Lastenallas"
                        :se "Barnbassäng"
                        :en "Children's pool"}
   "cold-pool"         {:fi "Kylmäallas"
                        :se "Kallvattensbassäng"
                        :en "Cold pool"}
   "whirlpool-bath"    {:fi "Poreallas"
                        :se "Bubbelbad"
                        :en "Whirlpool bath"}
   "therapy-pool"      {:fi "Terapia-allas"
                        :se "Rehabiliteringsbassäng"
                        :en "Therapy pool"}
   "other-pool"        {:fi "Muu allas"
                        :se "Annan bassäng"
                        :en "Other pool"}
   "fitness-pool"      {:fi "Kuntouintiallas"
                        :se "Motionsbassäng"
                        :en "Fitness pool"}})

(def filtering-methods
  {"pressure-sand"         {:fi "Painehiekka"
                            :se "Trycksandfilter"
                            :en "Pressure sand"}
   "open-sand"             {:fi "Avohiekka"
                            :se "Öppet sandfilter"
                            :en "Open sand"}
   "other"                 {:fi "Muu"
                            :se "Annan"
                            :en "Other"}
   "multi-layer-filtering" {:fi "Monikerrossuodatus"
                            :se "Flerskiktsfiltrering"
                            :en "Multi-layer filtering"}
   "coal"                  {:fi "Hiili"
                            :se "Kol"
                            :en "Coal"}
   "precipitation"         {:fi "Saostus"
                            :se "Fällning"
                            :en "Precipitation"}
   "activated-carbon"      {:fi "Aktiivihiili"
                            :se "Aktivt kol"
                            :en "Activated carbon"}
   "membrane-filtration"   {:fi "Kalvosuodatus"
                            :se "Membranfiltrering"
                            :en "Membrane filtration"}})

(def sauna-types
  {"steam-sauna"    {:fi "Höyrysauna"
                     :se "Ångbastu"
                     :en "Steam sauna"}
   "sauna"          {:fi "Sauna"
                     :se "Bastu"
                     :en "Sauna"}
   "infrared-sauna" {:fi "Infrapunasauna"
                     :se "Infraröd bastu"
                     :en "Infrared sauna"}
   "other-sauna"    {:fi "Muu sauna"
                     :se "Annan bastu"
                     :en "Other sauna"}})

(def heat-sources
  {"private-power-station" {:fi "Oma voimalaitos"
                            :se "Eget kraftverk"
                            :en "Private power station"}
   "district-heating"      {:fi "Kaukolämpö"
                            :se "Fjärrvärme"
                            :en "District heating"}})

(def accessibility
  {"lift"            {:fi "Allasnostin"
                      :se "Bassänglyft"
                      :en "Pool lift"}
   "mobile-lift"     {:fi "Siirrettävä allasnostin"
                      :se "Flyttbar bassänglyft"
                      :en "Mobile pool lift"}
   "slope"           {:fi "Luiska"
                      :se "Ramp"
                      :en "Slope"}
   "low-rise-stairs" {:fi "Loivat portaat"
                      :se "Flacka trappor"
                      :en "Low rise stairs"}})
