# Elasticsearch & Search

This document covers LIPAS's Elasticsearch infrastructure, indexing strategy, and search APIs.

## Architecture Overview

```
┌─────────────────────┐     ┌──────────────────────┐
│   PostgreSQL DB     │     │    Elasticsearch     │
│                     │     │                      │
│  sports_site table  │────▶│  sports_sites_current│ (alias)
│  (append-only log)  │     │  legacy_sports_sites │ (V1 API)
│                     │     │  analytics           │
│  sports_site_current│     │  lois                │
│  (view: latest)     │     │  schools, population │
└─────────────────────┘     └──────────────────────┘
         │                            │
         │    Enrichment Process      │
         └────────────────────────────┘
```

The database is the **source of truth**. Elasticsearch serves as a **read-optimized cache** with enriched, denormalized data for fast queries.

## Index Structure

All index names are configured in `src/clj/lipas/backend/config.clj`:

| Index Alias                   | Purpose                               | Mapping Key           |
|-------------------------------|---------------------------------------|-----------------------|
| `sports_sites_current`        | Main sports site search               | `:sports-site`        |
| `legacy_sports_sites_current` | V1 API compatibility format           | `:legacy-sports-site` |
| `analytics`                   | All revisions for analytics           | `:analytics`          |
| `lois`                        | Locations of Interest                 | `:lois`               |
| `schools`                     | School data for reachability analysis | —                     |
| `vaestoruutu_1km`             | Population grid (1km resolution)      | `:population-grid`    |
| `vaestoruutu_250m`            | Population grid (250m resolution)     | `:population-grid`    |
| `diversity`                   | Pre-calculated diversity indices      | custom                |
| `subsidies`                   | Subsidy reporting data                | —                     |
| `city_stats`                  | City-level statistics                 | —                     |
| `lipas_kb_v1`                 | Help/assistant knowledge base          | `:kb`                 |
| `assistant_logs`              | Assistant interaction logs             | `:assistant`          |

### Aliasing Strategy

Indexes use aliases for zero-downtime reindexing:
1. Create new index with timestamp suffix (e.g., `search-2024-01-15t10-30-00`;
   LOIs' are named after their alias, `lois-2024-01-15t10-30-00`)
2. Index all documents to new index
3. Atomically swap alias to new index
4. Delete all stale concrete indexes for that alias/mode, including orphaned
   failed-run indexes

## Mappings

Mappings are defined in `src/clj/lipas/backend/search.clj`:

### Sports Sites Mapping (Explicit)

The sports sites index uses **explicit mapping with strict mode** to prevent index bloat and ensure type safety.

**Key characteristics:**
- `dynamic: "strict"` - rejects queries on unmapped fields
- `total_fields.limit: 450`
- All ~260 fields explicitly mapped

**Mapping generation** (`search/generate-explicit-mapping`):
- Core fields: `lipas-id`, `status`, `event-date`, `type.type-code`, etc.
- Geographic fields: `geo_point` and `geo_shape` types
- Search-meta fields: Multilingual names, resolved lookups
- Property fields: **181 fields** generated from `lipas.data.prop-types/all`

**Property type mapping rules:**
| Data Type   | ES Type   | Count |
|-------------|-----------|-------|
| `numeric`   | `double`  | 97    |
| `boolean`   | `boolean` | 67    |
| `string`    | `text` + `keyword` | 11 |
| `enum`      | `keyword` | 3     |
| `enum-coll` | `keyword` | 3     |

**Disabled fields** (stored in `_source` but not indexed):
- `activities` - prevents bloat from nested geo structures
- `location.geometries` - raw GeoJSON (use `search-meta.location.geometries` instead)
- Display-only fields: `phone-number`, `email`, `www`, `fields`, `audits`, etc.

**Activities restructuring:**
- The `activities` object is disabled for indexing to prevent 140+ nested fields
- Activity keys are extracted to `search-meta.activities` keyword array during enrichment
- Filter using: `{:terms {:search-meta.activities ["cycling" "swimming"]}}`

### Legacy Sports Sites Mapping

```clojure
{:mappings
 {:properties
  {:location.coordinates.wgs84 {:type "geo_point"}
   :location.geom-coll         {:type "geo_shape"}
   :lastModified               {:type "date"
                                :format "yyyy-MM-dd HH:mm:ss.SSS"}}}}
```

### LOIs Mapping

The lois index declares only the fields the LOI search depends on
(`search/lois-properties`) and maps the rest of a LOI dynamically:

| Field | Type | Purpose |
|-------|------|---------|
| `event-date` | `date` | |
| `search-meta.location.wgs84-point` | `geo_point` | distance ranking |
| `search-meta.location.geometries` | `geo_shape` | map-area filter |
| `search-meta.location.city-codes` | `long` | region filter, municipality in results |
| `search-meta.location.city-names` | `text` | free text (all languages) |
| `search-meta.loi-type.name.{fi,se,en}` | `text` | free text |
| `search-meta.loi-category.name.{fi,se,en}` | `text` | free text |

They're declared as ES would map them dynamically, and startup puts them onto
an existing index (`search/put-lois-fields!`). A field added there is filled
in by a LOI reindex (see [Reindexing](#reindexing)); a field whose type
changes needs one too, as it builds a new index.

### LOI Enrichment

`core/enrich-loi` adds the `search-meta` above. LOIs carry no municipality, so
`lipas.backend.municipalities/city-codes` derives one from the geometry: every
municipality it intersects, the one holding its interior point first. The
boundaries are Statistics Finland's 1:1 000 000 municipal division
(`resources/municipalities/`, CC BY 4.0, refresh steps in the README there).
A point off the generalized coastline gets the nearest municipality within
15 km; open sea gets none.

## Enrichment Process

Documents are enriched before indexing to add computed fields for search and filtering.

### Core Enrichment (`src/clj/lipas/backend/core.clj`)

The `enrich*` function adds a `:search-meta` key with:

```clojure
{:search-meta
 {:name          "sortable-name"        ; Normalized for sorting
  :admin         {:name "Kunta"}        ; Resolved from code
  :owner         {:name "Yksityinen"}   ; Resolved from code
  :audits        {:latest-audit-date}   ; Most recent audit
  :location
  {:wgs84-point   [lon lat]             ; Start/first coordinate
   :wgs84-center  [lon lat]             ; Geometry centroid
   :wgs84-end     [lon lat]             ; End coordinate (routes)
   :geometries    {...}                 ; GeoJSON for geo_shape
   :city          {:name "Helsinki"}    ; Resolved city name
   :province      {:name "Uusimaa"}     ; Resolved province
   :avi-area      {:name "..."}}        ; Resolved AVI area
  :type
  {:name          "Jäähalli"            ; Type name
   :tags          ["jää" "sisä"]        ; Type tags
   :main-category {:name "Jääurheilupaikat"}
   :sub-category  {:name "..."}}
  :fields
  {:field-types ["jääkiekkokaukalo"]}   ; Distinct field types
  :activities ["cycling" "swimming"]}}  ; Activity keys for filtering
```

### Type-Specific Enrichment

Multimethod dispatches on type-code for custom enrichment:

```clojure
(defmulti enrich (comp :type-code :type))
(defmethod enrich :default [sports-site] (enrich* sports-site))
(defmethod enrich 4412 [sports-site] (enrich-cycling-route sports-site))
```

### Data Flow

```
1. Save sports-site!
   ↓
2. Commit a published sports_site revision
   ↓
3. Enqueue applicable post-commit jobs
   ↓
4. core/enrich - Add :search-meta with resolved lookups
   ↓
5. Synchronously index sports_sites_current
   ↓
6. Index legacy_sports_sites_current only for active or temporarily
   out-of-service sites; delete other statuses from the legacy projection
```

Draft saves skip this path. PTV synchronization is an exception that can index
inside the database transaction before the ordinary post-commit index step.

## Query Patterns

### Basic Search

```clojure
(search/search client "sports_sites_current"
  {:size 100
   :query {:bool {:filter [{:term {:status "active"}}]}}})
```

### Full-Text with Field Boosting

```clojure
{:query
 {:multi_match
  {:query    "Uimahalli Helsinki"
   :fields   ["name^10"
              "type.name^5"
              "marketingName^3"
              "location.address^2"
              "location.city.name^2"
              "*"]
   :type     "best_fields"
   :operator "and"}}}
```

### Geo Queries

**Geo Distance (proximity search):**
```clojure
{:query
 {:bool
  {:filter
   {:geo_distance
    {:distance "10km"
     :search-meta.location.wgs84-point [25.0 60.2]}}}}}
```

**Geo Shape (polygon search):**
```clojure
{:query
 {:bool
  {:filter
   {:geo_shape
    {:search-meta.location.geometries
     {:shape    {:type "polygon" :coordinates [...]}
      :relation "intersects"}}}}}}
```

### Pagination

```clojure
{:from (* (dec page) page-size)
 :size page-size
 :track_total_hits 60000
 :_source {:includes [:lipas-id :name :type :location]}}
```

### Aggregations (Heatmap)

```clojure
{:size 0
 :query {:bool {:filter [...]}}
 :aggs
 {:grid
  {:geohash_grid {:field "search-meta.location.wgs84-point"
                  :precision 5
                  :size 50000}
   :aggs {:centroid {:geo_centroid
                     {:field "search-meta.location.wgs84-point"}}}}}}
```

## Reindexing

### Full Reindex (`src/clj/lipas/search_indexer.clj`)

```bash
# From REPL
(require '[lipas.search-indexer :as indexer])
(indexer/main system db search "search")   ; Main index
(indexer/main system db search "legacy")   ; Legacy V1 index
(indexer/main system db search "analytics") ; All revisions
(indexer/reindex-lois! db search)           ; LOIs (Muut kohteet)
```

```bash
# On a server (what the deploy's reindex options run)
docker compose run --rm backend-index-search          # sports sites
docker compose run --rm backend-index-search --lois   # LOIs
```

`lois` became an alias with `reindex-lois!` (2026-12). Until then LOIs were
indexed in place into an index of that name, so LOIs removed from the DB
stayed searchable; the first `reindex-lois!` replaces that index in the same
atomic step as the alias swap (`search/swap-alias!` deletes an index that has
its alias's name).

### Process

`lipas.search-indexer/rebuild!` does the same for sites, V1 and LOIs:

1. **Create a new index**, named by time: `search-2024-01-15t10-30-00`
2. **Fill it by comparing**: which revision of each site does the database have,
   and which one is in the new index? What differs is indexed, 200 at a time,
   until nothing does. The first time everything differs, after that only what
   people have saved meanwhile.
3. **Check it**: it must hold as many documents as were put in it
4. **Swap the alias**: atomically point it to the new index
5. **Compare again**, at once, and once more after waiting for the transactions
   that had written to the table before the swap. Some saves index before they
   commit (LOIs, takeovers, syncs to PTV).
6. **Delete stale indexes**: the previous one, and leftovers of killed runs

Saves know nothing of this. They write through the alias, to whichever index is
live. A save is either in the database by step 5, or writes to the new index
itself.

A site or LOI that can't be built, or that Elasticsearch refuses, is logged and
left out. **The rebuild fails if more than 10 are left out, if all are, or if the
new index would hold less than half of what the live one does.** Then the old
index stays, the new one is deleted and the command exits with 1. So does any
other failure before the swap. If the index should be that much smaller, for
example because the database was replaced with a smaller one, add
`--accept-fewer` to the command.

A live index that is missing or closed can't be compared with, so then the size
isn't checked. If Elasticsearch answers 503 when asked for its size, the rebuild
asks again for a minute and then fails: Elasticsearch may be busy, or the live
index broken. To replace a broken one, make sure that the database is the right
one and complete, and add `--accept-fewer`.

If catching up after the swap fails, or if the swap got no answer, the command
also exits with 1, but the new index may be live and miss what was saved during
the rebuild. The log says so. Reindex again.

One rebuild of each kind runs at a time (an advisory lock in the database). A
second one fails at once.

`--analytics` is built from all revisions by its own code. Saves don't write to
it, and it has no limit for what may be left out.

### Bulk Indexing

```clojure
(->> sports-sites
     (map core/enrich)
     (search/->bulk "sports_sites_current" :lipas-id)
     (search/bulk-index! client))
```

Configuration:
- `flush-threshold`: 100 documents per batch
- `flush-interval`: 5000ms
- `max-concurrent-requests`: 3

### Single Document Index

```clojure
;; Async (default)
(core/index! search sports-site)

;; Sync (waits for refresh)
(core/index! search sports-site true)
```

## Search APIs

### V1 API (`/v1/*`)

Legacy format for backwards compatibility.

| Endpoint | Description |
|----------|-------------|
| `GET /v1/sports-places` | Paginated list with filters |
| `GET /v1/sports-places/:id` | Single place by ID |
| `GET /v1/deleted-sports-places` | Deleted since timestamp |
| `GET /v1/sports-place-types` | All facility types |
| `GET /v1/categories` | Type categories |

Query params: `search-string`, `cityCode`, `typeCode`, `closeTo`, `pageSize`, `page`

### V2 API (`/v2/*`)

Modern format with full data model.

| Endpoint | Description |
|----------|-------------|
| `GET /v2/sports-sites` | Paginated sports sites |
| `GET /v2/sports-sites/:lipas-id` | Single site by ID |
| `GET /v2/lois` | Paginated LOIs |
| `GET /v2/lois/:loi-id` | Single LOI by ID |
| `GET /v2/sports-site-categories` | All categories/types |

Query params: `page`, `pageSize`, `statuses`, `typeCodes`, `cityCodes`, `admins`, `owners`, `activities`

### Internal Search Actions

| Endpoint | Purpose |
|----------|---------|
| `POST /actions/search-schools` | School reachability analysis |
| `POST /actions/search-population` | Population grid queries |
| `POST /actions/calc-diversity-indices` | Diversity calculations |
| `POST /actions/search-lois` | LOI search (`:loi/view`), see below |

### LOI Search

The map's search drawer lists LOIs on its Muut kohteet tab for users with
`:loi/view`. Unlike `/actions/search`, which takes an ES body from the client,
`/actions/search-lois` takes parameters (`lipas.schema.handler/search-lois-payload`)
and builds the query on the server (`core/->lois-es-query`):

```clojure
{:search-string "laavu"          ; prefixes, all words must match
 :loi-statuses  ["active"]
 :loi-types     ["fire-pit"]
 :city-codes    [837]
 :bbox          {:top-left [lon lat] :bottom-right [lon lat]}
 :location      {:lon 25.7 :lat 62.2 :distance 1000} ; nearest first
 :page 0 :page-size 250}
;; => {:total 12 :results [loi ...]}
```

The free text matches the LOI's name and description and the localized names
of its type, category and municipality. The search string, map area, region
and status are shared with the sports-site search in the UI; LOI types are the
tab's own filter.

## Key Files

| File | Purpose |
|------|---------|
| `src/clj/lipas/backend/search.clj` | ES client, mappings, bulk ops |
| `src/clj/lipas/search_indexer.clj` | Full reindexing logic |
| `src/clj/lipas/backend/core.clj` | Enrichment functions |
| `src/clj/lipas/backend/api/v1/search.clj` | V1 API query builders |
| `src/clj/lipas/backend/api/v2.clj` | V2 API handlers |
| `src/clj/lipas/backend/analysis/heatmap.clj` | Heatmap aggregations |
| `src/clj/lipas/backend/analysis/common.clj` | Geo analysis queries |

## Development Notes

### Verify Index Exists

```clojure
(search/index-exists? client "sports_sites_current")
```

### Check Current Alias Targets

```clojure
(search/current-idxs client {:alias "sports_sites_current"})
;; => ["search-2024-01-15t10-30-00"]
```

### Debug Query

```clojure
(search/search client "sports_sites_current"
  {:size 0
   :track_total_hits true
   :query {:match_all {}}})
;; Check :hits :total :value for document count
```

### Scroll Large Result Sets

```clojure
(let [ch (search/scroll client "sports_sites_current"
           {:size 1000
            :query {:match_all {}}})]
  (loop []
    (when-let [batch (async/<!! ch)]
      (process-batch batch)
      (recur))))
```
