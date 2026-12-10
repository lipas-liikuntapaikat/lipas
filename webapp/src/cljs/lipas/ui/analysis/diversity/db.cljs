(ns lipas.ui.analysis.diversity.db
  "Diversity tool state and its built-in category presets.

  Built-in presets refer to their categories by id and carry names in
  every UI language. Applying a preset resolves the names for the
  current locale (`preset-categories`), so `[:settings :categories]`
  always holds plain string names: the name fields edit them, the
  backend receives them and user-saved presets store them as typed.")

(defn localized
  "Value of a `{:fi .. :se .. :en ..}` map in `locale`, falling back to
  Finnish."
  [m locale]
  (get m locale (:fi m)))

(def category-names
  "Names of the built-in categories in every UI language, by category id."
  {:artistic-gymnastics {:fi "Telinevoimistelu" :se "Redskapsgymnastik" :en "Artistic gymnastics"}
   :athletics {:fi "Yleisurheilu" :se "Friidrott" :en "Athletics"}
   :athletics-field {:fi "Yleisurheilukenttä / stadion" :se "Friidrottsplan / stadion" :en "Athletics field / stadium"}
   :aviation {:fi "Ilmailu" :se "Flygsport" :en "Sport aviation"}
   :badminton {:fi "Sulkapallo" :se "Badminton" :en "Badminton"}
   :ball-field {:fi "Pallokenttä" :se "Bollplan" :en "Ball field"}
   :basketball {:fi "Koripallo" :se "Basket" :en "Basketball"}
   :billiards {:fi "Biljardi" :se "Biljard" :en "Billiards"}
   :bmx-cycling {:fi "BMX-pyöräily" :se "BMX-cykling" :en "BMX cycling"}
   :bowling {:fi "Keilailu" :se "Bowling" :en "Bowling"}
   :climbing {:fi "Kiipeily" :se "Klättring" :en "Climbing"}
   :cross-country-skiing {:fi "Hiihto" :se "Längdåkning" :en "Cross-country skiing"}
   :curling {:fi "Curling" :se "Curling" :en "Curling"}
   :cycling-routes {:fi "Pyöräilyreitit" :se "Cykelleder" :en "Cycling routes"}
   :dance {:fi "Tanssi" :se "Dans" :en "Dance"}
   :disc-golf {:fi "Frisbeegolf" :se "Frisbeegolf" :en "Disc golf"}
   :dog-sports {:fi "Koiraurheilu" :se "Hundsport" :en "Dog sports"}
   :downhill-skiing {:fi "Laskettelu" :se "Utförsåkning" :en "Downhill skiing"}
   :fencing {:fi "Miekkailu" :se "Fäktning" :en "Fencing"}
   :fitness-centre-and-gym {:fi "Kuntokeskus ja -Sali" :se "Konditionsidrottscentrum och gym" :en "Fitness centre and gym"}
   :floorball {:fi "Salibandy" :se "Innebandy" :en "Floorball"}
   :football {:fi "Jalkapallo" :se "Fotboll" :en "Football"}
   :golf {:fi "Golf" :se "Golf" :en "Golf"}
   :gymnastics-hall {:fi "Liikuntasali" :se "Idrottssal" :en "Gymnastics hall"}
   :hiking-facilities {:fi "Retkeilyn palvelut" :se "Utflyktstjänster" :en "Hiking facilities"}
   :horse-riding {:fi "Ratsastus" :se "Ridning" :en "Horse riding"}
   :ice-arenas-and-rinks {:fi "Jäähallit ja kaukalot" :se "Ishallar och rinkar" :en "Ice arenas and rinks"}
   :ice-skating {:fi "Luistelu" :se "Skridskoåkning" :en "Ice skating"}
   :jogging-tracks-and-walking-routes {:fi "Taajamien kuntoradat ja kävelyreitit" :se "Konditionsbanor och promenadleder i tätorter" :en "Jogging tracks and walking routes in urban areas"}
   :martial-arts {:fi "Kamppailulajit" :se "Kampsport" :en "Martial arts"}
   :minigolf {:fi "Ratagolf" :se "Bangolf" :en "Minigolf"}
   :motor-sports {:fi "Moottoriurheilu" :se "Motorsport" :en "Motor sports"}
   :multipurpose-hall {:fi "Monitoimihalli / areena" :se "Allaktivitetshall / multiarena" :en "Multipurpose hall / arena"}
   :nature-exercise {:fi "Luontoliikunta" :se "Naturmotion" :en "Outdoor recreation"}
   :neighbourhood-park {:fi "Lähi / ulkoilupuisto" :se "Närpark" :en "Neighbourhood park"}
   :neighbourhood-sports-area {:fi "Lähiliikuntapaikka" :se "Näridrottsplats" :en "Neighbourhood sports area"}
   :orienteering {:fi "Suunnistus" :se "Orientering" :en "Orienteering"}
   :padel {:fi "Padel" :se "Padel" :en "Padel"}
   :parkour {:fi "Parkour" :se "Parkour" :en "Parkour"}
   :pesapallo {:fi "Pesäpallo" :se "Boboll" :en "Finnish baseball"}
   :petanque {:fi "Petanque" :se "Petanque" :en "Petanque"}
   :roller-hockey {:fi "Rullakiekko" :se "Inlinehockey" :en "Roller hockey"}
   :roller-skiing {:fi "Rullahiihto" :se "Rullskidåkning" :en "Roller skiing"}
   :rowing-and-canoeing-centre {:fi "Soutu- ja melontakeskus" :se "Rodd- och paddlingscentrum" :en "Rowing and canoeing centre"}
   :shooting-sports {:fi "Ampumaurheilu" :se "Sportskytte" :en "Shooting sports"}
   :skateboarding {:fi "Rullalautailu" :se "Skateboardåkning" :en "Skateboarding"}
   :ski-jumping {:fi "Mäkihyppy" :se "Backhoppning" :en "Ski jumping"}
   :sledding {:fi "Pulkkailu" :se "Pulkaåkning" :en "Sledding"}
   :snowmobiling {:fi "Moottorikelkkailu" :se "Snöskoteråkning" :en "Snowmobiling"}
   :speed-and-downhill-skating {:fi "Pika- ja alamäkiluistelu" :se "Hastighets- och utförsåkning på skridskor" :en "Speed and downhill skating"}
   :sports-hall {:fi "Liikuntahalli" :se "Idrottshall" :en "Sports hall"}
   :sports-park {:fi "Liikuntapuisto" :se "Idrottspark" :en "Sports park"}
   :squash {:fi "Squash" :se "Squash" :en "Squash"}
   :street-workout-park {:fi "Ulkokuntoilupaikka" :se "Konditionspark för utomhusaktiviteter" :en "Street workout park"}
   :swimming {:fi "Uinti" :se "Simning" :en "Swimming"}
   :table-tennis {:fi "Pöytätennis" :se "Bordtennis" :en "Table tennis"}
   :tennis {:fi "Tennis" :se "Tennis" :en "Tennis"}
   :track-cycling {:fi "Ratapyöräily" :se "Bancykling" :en "Track cycling"}
   :volleyball {:fi "Lentopallo" :se "Volleyboll" :en "Volleyball"}
   :water-sports {:fi "Vesiurheilu (reitit ja alueet)" :se "Vattensport (leder och områden)" :en "Water sports (routes and areas)"}
   :weight-training-hall {:fi "Voimailusali" :se "Styrketräningssal" :en "Weight training hall"}})

(def default-category
  {:name {:fi "Oletus" :se "Standard" :en "Default"}
   :categories
   [{:id :billiards, :factor 1, :type-codes [2620]}
    {:id :sledding, :factor 1, :type-codes [1190]}
    {:id :roller-skiing, :factor 1, :type-codes [4407]}
    {:id :aviation, :factor 1, :type-codes [5210]}
    {:id :ice-skating, :factor 1, :type-codes [1520 1550 1510]}
    {:id :volleyball, :factor 1, :type-codes [1320 1330]}
    {:id :gymnastics-hall, :factor 2, :type-codes [2150]}
    {:id :shooting-sports,
     :factor 1,
     :type-codes [4610 4620 4810 4820 4830 2360 4840]}
    {:id :roller-hockey, :factor 1, :type-codes [1380]}
    {:id :neighbourhood-park, :factor 1, :type-codes [101]}
    {:id :jogging-tracks-and-walking-routes,
     :factor 1,
     :type-codes [4401 4403]}
    {:id :football, :factor 2, :type-codes [1350 2230]}
    {:id :multipurpose-hall, :factor 3, :type-codes [2220]}
    {:id :sports-park, :factor 0, :type-codes [1110]}
    {:id :petanque, :factor 1, :type-codes [2290]}
    {:id :speed-and-downhill-skating,
     :factor 1,
     :type-codes [1540 1560 2530]}
    {:id :golf, :factor 1, :type-codes [1610 1650 1630]}
    {:id :bmx-cycling, :factor 1, :type-codes [1160]}
    {:id :sports-hall, :factor 3, :type-codes [2210]}
    {:id :pesapallo, :factor 1, :type-codes [1360]}
    {:id :neighbourhood-sports-area, :factor 3, :type-codes [1120]}
    {:id :artistic-gymnastics, :factor 1, :type-codes [2320]}
    {:id :padel, :factor 1, :type-codes [1390 2295]}
    {:id :snowmobiling, :factor 1, :type-codes [4421 4422]}
    {:id :swimming,
     :factor 1,
     :type-codes [3220 3230 3240 3210 3110 3130]}
    {:id :bowling, :factor 1, :type-codes [2610]}
    {:id :athletics, :factor 1, :type-codes [1210 2310]}
    {:id :street-workout-park, :factor 1, :type-codes [1130]}
    {:id :ski-jumping, :factor 1, :type-codes [4320]}
    {:id :fitness-centre-and-gym, :factor 2, :type-codes [2110 2120]}
    {:id :water-sports,
     :factor 1,
     :type-codes [4451 4452 5140 5120 5130 3250]}
    {:id :dance, :factor 1, :type-codes [2350]}
    {:id :parkour, :factor 1, :type-codes [1140 2380]}
    {:id :cycling-routes, :factor 1, :type-codes [4411 4412]}
    {:id :tennis, :factor 1, :type-codes [1370 2280]}
    {:id :minigolf, :factor 1, :type-codes [1640]}
    {:id :skateboarding, :factor 1, :type-codes [1150 2250]}
    {:id :nature-exercise,
     :factor 2,
     :type-codes [111,110,109,103,112,4404,4405]}
    {:id :motor-sports,
     :factor 1,
     :type-codes [5310 5320 5330 5340 5360 5370 5350]}
    {:id :ball-field, :factor 2, :type-codes [1340]}
    {:id :weight-training-hall, :factor 1, :type-codes [2130]}
    {:id :disc-golf, :factor 1, :type-codes [1180]}
    {:id :fencing, :factor 1, :type-codes [2340]}
    {:id :cross-country-skiing, :factor 1, :type-codes [4220 4640 4402 4630]}
    {:id :badminton, :factor 1, :type-codes [2260]}
    {:id :climbing, :factor 1, :type-codes [2370 4710 4720]}
    {:id :track-cycling, :factor 1, :type-codes [1170]}
    {:id :orienteering, :factor 1, :type-codes [4510]}
    {:id :athletics-field,
     :factor 3,
     :type-codes [1220]}
    {:id :horse-riding, :factor 1, :type-codes [6110 6120 4430 6130 6150]}
    {:id :curling, :factor 1, :type-codes [4210]}
    {:id :table-tennis, :factor 1, :type-codes [1395 2330]}
    {:id :martial-arts, :factor 1, :type-codes [2140]}
    {:id :floorball, :factor 1, :type-codes [2240]}
    {:id :basketball, :factor 1, :type-codes [1310]}
    {:id :rowing-and-canoeing-centre,
     :factor 1,
     :type-codes [5110 5160 5150]}
    {:id :downhill-skiing, :factor 1, :type-codes [4240 4230 4110]}
    {:id :hiking-facilities,
     :factor 1,
     :type-codes [204 201 113 203 206 202 301 302 304]}
    {:id :dog-sports, :factor 1, :type-codes [6210 4440 6220 4441]}
    {:id :ice-arenas-and-rinks,
     :factor 1,
     :type-codes [1530 2510 2520]}
    {:id :squash, :factor 1, :type-codes [2270]}]})

(def public-health
  {:name {:fi "Kansanterveydellinen painotus" :se "Folkhälsoviktning" :en "Public health weighting"}
   :categories
   [{:id :golf, :factor 1, :type-codes [1610 1650 1630]}
    {:id :sledding, :factor 1, :type-codes [1190]}
    {:id :roller-skiing, :factor 1, :type-codes [4407]}
    {:id :ice-skating, :factor 1, :type-codes [1520 1550 1510]}
    {:id :volleyball, :factor 1, :type-codes [1320 1330]}
    {:id :gymnastics-hall, :factor 2, :type-codes [2150]}
    {:id :roller-hockey, :factor 1, :type-codes [1380]}
    {:id :neighbourhood-park, :factor 1, :type-codes [101]}
    {:id :jogging-tracks-and-walking-routes,
     :factor 2,
     :type-codes [4401 4403]}
    {:id :multipurpose-hall, :factor 2, :type-codes [2220]}
    {:id :petanque, :factor 1, :type-codes [2290]}
    {:id :bmx-cycling, :factor 1, :type-codes [1160]}
    {:id :sports-hall, :factor 2, :type-codes [2210]}
    {:id :pesapallo, :factor 1, :type-codes [1360]}
    {:id :neighbourhood-sports-area, :factor 2, :type-codes [1120]}
    {:id :artistic-gymnastics, :factor 1, :type-codes [2320]}
    {:id :padel, :factor 1, :type-codes [1390 2295]}
    {:id :snowmobiling, :factor 1, :type-codes [4421 4422]}
    {:id :swimming, :factor 1, :type-codes [3220 3230 3240 3210 3110]}
    {:id :bowling, :factor 1, :type-codes [2610]}
    {:id :athletics, :factor 1, :type-codes [1210 2310]}
    {:id :street-workout-park, :factor 1, :type-codes [1130]}
    {:id :fitness-centre-and-gym, :factor 2, :type-codes [2110 2120]}
    {:id :water-sports,
     :factor 1,
     :type-codes [4451 4452 5140 5120 5130 3250]}
    {:id :dance, :factor 1, :type-codes [2350]}
    {:id :parkour, :factor 1, :type-codes [1140 2380]}
    {:id :cycling-routes, :factor 1, :type-codes [4411 4412]}
    {:id :tennis, :factor 1, :type-codes [1370 2280]}
    {:id :minigolf, :factor 1, :type-codes [1640]}
    {:id :skateboarding, :factor 1, :type-codes [1150 2250]}
    {:id :nature-exercise,
     :factor 3,
     :type-codes [111 110 109 103 112 4404 4405]}
    {:id :ball-field, :factor 1, :type-codes [1340]}
    {:id :weight-training-hall, :factor 1, :type-codes [2130]}
    {:id :disc-golf, :factor 1, :type-codes [1180]}
    {:id :cross-country-skiing, :factor 1, :type-codes [4220 4640 4402]}
    {:id :badminton, :factor 1, :type-codes [2260]}
    {:id :climbing, :factor 1, :type-codes [2370]}
    {:id :orienteering, :factor 1, :type-codes [4510]}
    {:id :athletics-field,
     :factor 1,
     :type-codes [1220]}
    {:id :horse-riding, :factor 1, :type-codes [6110 6120 4430 6130 6150]}
    {:id :table-tennis, :factor 1, :type-codes [1395 2330]}
    {:id :martial-arts, :factor 1, :type-codes [2140]}
    {:id :floorball, :factor 1, :type-codes [2240]}
    {:id :basketball, :factor 1, :type-codes [1310]}
    {:id :rowing-and-canoeing-centre,
     :factor 1,
     :type-codes [5110 5160 5150]}
    {:id :hiking-facilities,
     :factor 2,
     :type-codes [204 201 113 203 206 202 301 302 304]}
    {:id :ice-arenas-and-rinks, :factor 1, :type-codes [1530 2510]}
    {:id :squash, :factor 1, :type-codes [2270]}]})

(def tea-viisari
  {:name {:fi "TEA-viisari" :se "TEA-viisari" :en "TEA-viisari"}
   :categories
   [{:id :ice-skating, :factor 1, :type-codes [1520 1550 1510]}
    {:id :volleyball, :factor 1, :type-codes [1320 1330]}
    {:id :gymnastics-hall, :factor 1, :type-codes [2150]}
    {:id :roller-hockey, :factor 1, :type-codes [1380]}
    {:id :jogging-tracks-and-walking-routes,
     :factor 1,
     :type-codes [4401 4403]}
    {:id :multipurpose-hall, :factor 1, :type-codes [2220]}
    {:id :sports-park, :factor 1, :type-codes [1110]}
    {:id :sports-hall, :factor 1, :type-codes [2210]}
    {:id :neighbourhood-sports-area, :factor 1, :type-codes [1120]}
    {:id :street-workout-park, :factor 1, :type-codes [1130]}
    {:id :tennis, :factor 1, :type-codes [1370]}
    {:id :ball-field, :factor 1, :type-codes [1340]}
    {:id :floorball, :factor 1, :type-codes [2240]}
    {:id :basketball, :factor 1, :type-codes [1310]}
    {:id :ice-arenas-and-rinks, :factor 1, :type-codes [1530]}]})

(def category-presets
  "Built-in presets by key. User-saved presets live in app-db under
  `[:analysis :diversity :user-category-presets]`, keyed by their name."
  {:default       default-category
   :public-health public-health
   :tea-viisari   tea-viisari})

(defn preset-categories
  "Categories of built-in preset `k`, named in `locale` and sorted by name."
  [k locale]
  (->> (get-in category-presets [k :categories])
       (map (fn [{:keys [id factor type-codes]}]
              {:name       (localized (category-names id) locale)
               :factor     factor
               :type-codes type-codes}))
       (sort-by :name)
       vec))

(def ^:private name->category-id
  (into {}
        (for [[id names] category-names
              s          (vals names)]
          [s id])))

(defn localize-category-name
  "Built-in category name `s`, in whichever language, translated to
  `locale`. Any other name (one the user typed) is returned as is."
  [s locale]
  (if-let [id (name->category-id s)]
    (localized (category-names id) locale)
    s))

(defn localize-categories
  [categories locale]
  (mapv #(update % :name localize-category-name locale) categories))

(def default-db
  {:selected-tab               "analysis-area"
   :category-save-dialog-open? false
   :selected-category-preset   :default
   :selected-seasonalities     #{"all-year" "summer" "winter"}
   :selected-chart-tab         "area"
   :selected-export-format     "excel"
   :settings
   {:max-distance-m      800,
    :analysis-radius-km  5,
    :distance-mode       "route",
    :analysis-area-fcoll nil
    ;; Finnish until the diversity view localizes them to the UI language
    ;; (lipas.ui.analysis.diversity.view/category-names-localizer)
    :categories          (preset-categories :default :fi)}})

(comment
  (-> default-db :settings :categories count))
