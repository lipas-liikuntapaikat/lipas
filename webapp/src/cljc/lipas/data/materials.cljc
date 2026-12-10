(ns lipas.data.materials)

;; Contains also structures

(def all
  {"asphalt"                       {:fi "Asfaltti"
                                    :se "Asfalt"
                                    :en "Asphalt"}
   "aluminum"                      {:fi "Alumiini"
                                    :en "Aluminum"
                                    :se "Aluminium"}
   "stone"                         {:fi "Kivi"
                                    :en "Stone"
                                    :se "Sten"}
   "sand"                          {:fi "Hiekka"
                                    :se "Sand"
                                    :en "Sand"}
   "carpet"                        {:fi "Matto"
                                    :se "Matta"
                                    :en "Carpet"}
   "concrete"                      {:fi "Betoni"
                                    :se "Betong"
                                    :en "Concrete"}
   "ceramic"                       {:fi "Keraaminen"
                                    :se "Keramisk"
                                    :en "Ceramic"}
   "brick"                         {:fi "Tiili"
                                    :se "Tegel"
                                    :en "Brick"}
   "brick-crush"                   {:fi "Tiilimurska"
                                    :se "Tegelkross"
                                    :en "Brick crush"}
   "water"                         {:fi "Vesi"
                                    :se "Vatten"
                                    :en "Water"}
   "artificial-turf"               {:fi "Tekonurmi"
                                    :se "Konstgräs"
                                    :en "Artificial turf"}
   "sand-infilled-artificial-turf" {:fi "Hiekkatekonurmi"
                                    :se "Konstgräs med sand"
                                    :en "Sand infilled artificial turf"}
   "tile"                          {:fi "Laatta"
                                    :se "Platta"
                                    :en "Tile"}
   "steel"                         {:fi "Teräs"
                                    :se "Stål"
                                    :en "Steel"}
   "fiberglass"                    {:fi "Lasikuitu"
                                    :se "Glasfiber"
                                    :en "Fiberglass"}
   "soil"                          {:fi "Maa/luonnonmukainen"
                                    :se "Jord/naturligt underlag"
                                    :en "Soil"}
   "wood"                          {:fi "Puu"
                                    :se "Trä"
                                    :en "Wood"}
   "glass"                         {:fi "Lasi"
                                    :se "Glas"
                                    :en "Glass"}
   "synthetic"                     {:fi "Muovi/synteettinen"
                                    :se "Plast/syntetisk"
                                    :en "Plastic/synthetic"}
   "grass"                         {:fi "Nurmi"
                                    :se "Gräs"
                                    :en "Grass"}
   "hardened-plastic"              {:fi "Lujitemuovi"
                                    :se "Armerad plast"
                                    :en "Hardened plastic"}
   "metal"                         {:fi "Metalli"
                                    :en "Metal"
                                    :se "Metall"}
   "sheet-metal"                   {:fi "Pelti"
                                    :se "Plåt"
                                    :en "Sheet metal"}
   "glulam"                        {:fi "Liimapuu"
                                    :se "Limträ"
                                    :en "Glulam"}
   "hollow-core-slab"              {:fi "Ontelolaatta"
                                    :se "Håldäck"
                                    :en "Hollow-core slab"}
   "concrete-pillar"               {:fi "Betonipilari"
                                    :se "Betongpelare"
                                    :en "Concrete pillar"}
   "concrete-beam"                 {:fi "Betonipalkki"
                                    :se "Betongbalk"
                                    :en "Concrete beam"}
   "double-t-beam"                 {:fi "TT-laatta" ; TT-palkki/TT-laatta, betonia??
                                    :se "TT-platta"
                                    :en "Double-T"}
   "precast-concrete"              {:fi "Betonielementti"
                                    :se "Betongelement"
                                    :en "Precast concrete"}
   "pent-roof"                     {:fi "Pulpettikatto"
                                    :se "Pulpettak"
                                    :en "Pent roof"}
   "felt"                          {:fi "Huopa"
                                    :se "Takpapp"
                                    :en "Felt"}
   "solid-rock"                    {:fi "Kallio"
                                    :se "Berg"
                                    :en "Solid rock"}
   "rock-dust"                     {:fi "Kivituhka"
                                    :se "Stenmjöl"
                                    :en "Rock dust"}
   "gravel"                        {:fi "Sora"
                                    :se "Grus"
                                    :en "Gravel"}
   "textile"                       {:fi "Tekstiili"
                                    :se "Textil"
                                    :en "Textile"}
   "insulator"                     {:fi "Eriste"
                                    :se "Isolering"
                                    :en "Insulator"}
   "composite-beam"                {:fi "Liittopalkki"
                                    :se "Samverkansbalk"
                                    :en "Composite beam"}
   "sawdust"                       {:fi "Sahanpuru"
                                    :se "Sågspån"
                                    :en "Sawdust"}
   "deinked-pulp"                  {:fi "Siistausmassa"
                                    :se "Returfibermassa"
                                    :en "Deinked pulp"}
   "woodchips"                     {:fi "Hake"
                                    :se "Flis"
                                    :en "Woodchips"}
   "resin"                         {:fi "Massa"
                                    :se "Konstharts"
                                    :en "Resin"}
   "natural-surface"               {:fi "Luonnonmukainen"
                                    :se "Naturlig"
                                    :en "Natural surface"}})

(def building-materials
  (select-keys all ["concrete" "brick" "steel" "wood" "solid-rock"]))

(def slide-structures
  (select-keys all ["concrete" "steel" "hardened-plastic"]))

(def pool-structures
  (select-keys all ["concrete" "steel" "hardened-plastic"]))

(def supporting-structures
  (select-keys all ["concrete" "wood" "concrete-pillar" "concrete-beam" "steel"
                    "solid-rock" "brick"]))

(def ceiling-structures
  (select-keys all ["wood" "hollow-core-slab" "steel" "double-t-beam"
                    "concrete" "glass" "solid-rock"]))

(def base-floor-structures
  (select-keys all ["concrete" "asphalt" "sand" "rock-dust" "gravel"]))

(def surface-materials
  (select-keys all ["asphalt" "concrete" "woodchips" "sand" "ceramic" "stone"
                    "rock-dust" "fiberglass" "soil" "metal" "synthetic" "grass"
                    "wood" "sawdust" "deinked-pulp" "gravel" "textile"
                    "brick-crush" "water" "artificial-turf"
                    "sand-infilled-artificial-turf" "resin" "natural-surface"
                    "carpet"]))

;; Deliberately narrower than the full enum. carpet and resin are
;; floorball *field* surface materials (see field-surface-materials) — a
;; carpet is a movable overlay, not a permanent surface in the LIPAS
;; sense. natural-surface (2023 routes-era addition) is a deprecated
;; near-duplicate of soil ("Maa/luonnonmukainen"); data is normalized to
;; soil, but the value stays in the enum so historical revisions validate.
(def sports-site-surface-materials
  (dissoc surface-materials "carpet" "resin" "natural-surface"))

(def field-surface-materials
  (select-keys surface-materials ["resin" "wood" "synthetic" "carpet"]))
