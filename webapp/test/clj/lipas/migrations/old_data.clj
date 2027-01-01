(ns lipas.migrations.old-data
  "Runs the database migrations on a made-up old database and tells what each
  one did to the rows that were there. See test/resources/old_data/README.md.

  `walk!` builds the database as it was in an earlier release, fills it with
  the rows in old_data/rows/ and runs the command a deploy runs
  (`lipas.migrate-db/migrate!`), with a copy of every table, view and
  sequence taken before and after each migration. `problems` compares what
  changed with what old_data/changes/ says may change."
  (:require [cheshire.core :as json]
            [cheshire.parse :as json-parse]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [lipas.backend.config :as config]
            [lipas.migrate-db :as migrate-db]
            [lipas.test-utils :as tu]
            [migratus.core :as migratus]
            [migratus.protocols :as migratus-proto]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import [java.time Instant LocalDate OffsetDateTime ZoneId]))

(def start
  "The last migration of prod-20260801-1516, the oldest production release
  that has a tag. The made-up database starts with its schema."
  20260730100000)

(def dir "test/resources/old_data")

(def ^:private allowed-gaps
  "{\"table\" or \"table.column\" reason}: what the made-up rows don't have to
  cover. Only for what can't be: a table that may have one row, for example."
  {})

(def ^:private history-tables
  "Tables whose rows are versions or log entries that are only ever added to,
  with the columns that say which thing a row is a version of. A table with an
  event_date column counts as one without being listed here, see
  `history-key`."
  {"site_note" ["id"]
   "site_note_status" ["note_id"]})

(def ^:private not-history
  "Tables that have an event_date but aren't histories."
  ;; event_date is when the reminder is due, and its status is updated.
  #{"reminder"})

;;; The database's contents ;;;

(defn- query [conn sql-params]
  (jdbc/execute! conn sql-params {:builder-fn rs/as-unqualified-maps}))

(def ^:private relations-sql
  "Tables, views and materialized views, except those of PostgreSQL, its
  extensions and Migratus."
  "SELECT c.oid::int AS oid,
          CASE n.nspname WHEN 'public' THEN '' ELSE n.nspname || '.' END || c.relname AS name,
          format('%I.%I', n.nspname, c.relname) AS sql_name,
          c.relkind::text AS relkind
   FROM pg_class c
   JOIN pg_namespace n ON n.oid = c.relnamespace
   WHERE c.relkind IN ('r', 'p', 'v', 'm')
     AND n.nspname !~ '^(pg_|information_schema$)'
     AND c.relname <> 'schema_migrations'
     AND NOT EXISTS (SELECT 1 FROM pg_depend d
                     WHERE d.classid = 'pg_class'::regclass
                       AND d.objid = c.oid AND d.deptype = 'e')
   ORDER BY 2")

(def ^:private columns-sql
  "The columns of each relation. unique_with says that the column is part of a
  unique index, primary keys included."
  "SELECT a.attrelid::int AS oid, a.attname::text AS name,
          format_type(a.atttypid, NULL) AS type, a.attnotnull AS required,
          EXISTS (SELECT 1 FROM pg_index i
                  WHERE i.indrelid = a.attrelid AND i.indisprimary
                    AND a.attnum = ANY (i.indkey)) AS pk,
          EXISTS (SELECT 1 FROM pg_index i
                  WHERE i.indrelid = a.attrelid AND i.indisunique
                    AND (a.attnum = ANY (i.indkey)
                         OR EXISTS (SELECT 1 FROM pg_depend d
                                    WHERE d.objid = i.indexrelid
                                      AND d.refobjid = a.attrelid
                                      AND d.refobjsubid = a.attnum))) AS in_unique_index
   FROM pg_attribute a
   WHERE a.attrelid = ANY (?) AND a.attnum > 0 AND NOT a.attisdropped
   ORDER BY a.attrelid, a.attnum")

(defn- parse-json
  "Decimals stay exact, so 1.50, 1.5 and 2 are three different values."
  [s]
  (binding [json-parse/*use-bigdecimals?* true]
    (json/parse-string s)))

(defn- rows-sql
  "One JSON object per row. The JSON of a geometry leaves out some of it, so
  geometries are taken as they are stored. `.*` means the row even if it has a
  column by the same name."
  [sql-name columns]
  (let [geometries (filter #(#{"geometry" "geography"} (:type %)) columns)]
    (str "SELECT (to_jsonb(relation_row.*)"
         (when (seq geometries)
           (str " || jsonb_build_object("
                (str/join ", " (for [{:keys [name]} geometries]
                                 (format "'%s', relation_row.\"%s\"::text" name name)))
                ")"))
         ")::text AS row FROM " sql-name " relation_row")))

(defn snapshot
  "Everything in the database: {:relations {name {:kind :columns :rows}},
  :sequences {name value}}."
  [db]
  (with-open [conn (jdbc/get-connection db)]
    (jdbc/execute! conn ["SET TIME ZONE 'UTC'"])
    (let [relations (query conn [relations-sql])
          columns (group-by :oid (query conn [columns-sql (int-array (map :oid relations))]))]
      {:relations
       (into (sorted-map)
             (for [{:keys [oid name sql_name relkind]} relations
                   :let [cols (columns oid)]]
               [name {:kind (if (#{"r" "p"} relkind) :table :view)
                      :columns cols
                      :rows (try
                              (mapv (comp parse-json :row)
                                    (query conn [(rows-sql sql_name cols)]))
                              (catch Exception e
                                (throw (ex-info (str name " can't be read after this migration") {} e))))}]))
       :sequences
       (into (sorted-map)
             (map (juxt :name :value))
             (query conn ["SELECT schemaname || '.' || sequencename AS name, last_value AS value
                           FROM pg_sequences
                           WHERE schemaname !~ '^(pg_|topology$|tiger)'"]))})))

;;; What a migration did ;;;

(defn- diff-values
  "[path before after] of everything that differs. :absent stands for a key
  that isn't there, which is not the same as null."
  [path before after]
  (cond
    (= before after)
    []

    (and (map? before) (map? after))
    (mapcat (fn [k]
              (diff-values (if (= "" path) k (str path "." k))
                           (get before k :absent)
                           (get after k :absent)))
            (sort (distinct (concat (keys before) (keys after)))))

    (and (vector? before) (vector? after) (= (count before) (count after)))
    (mapcat (fn [i b a] (diff-values (str path "[" i "]") b a))
            (range) before after)

    :else
    [[path before after]]))

(defn- differences [before after]
  (into (sorted-map)
        (map (fn [[path b a]] [path [b a]]))
        (diff-values "" before after)))

(defn- column-names [relation]
  (map :name (:columns relation)))

(defn- history-key
  "The columns that say which thing a row of `table` is a version of, or nil
  if the table isn't a history."
  [table columns]
  (let [columns (set columns)]
    (or (history-tables table)
        (when (and (columns "event_date") (not (not-history table)))
          (cond
            (every? columns ["org_id" "source_id"]) ["org_id" "source_id"]
            (columns "lipas_id") ["lipas_id"]
            (columns "org_id") ["org_id"]
            (columns "type") ["type"]
            :else ["id"])))))

(defn- label
  "What to call `row`: its key, and the site it belongs to."
  [key-columns row]
  (into (sorted-map) (select-keys row (concat key-columns ["lipas_id"]))))

(defn- newest
  "The newest of the versions `rows`, the way the *_current views pick it: a
  draft only counts if there is nothing else."
  [rows]
  (let [draft? #(= "draft" (get % "status"))]
    (->> (or (seq (remove draft? rows)) rows)
         (sort-by (juxt #(str (get % "event_date")) #(str (get % "created_at"))))
         last)))

(defn- without-empty-columns
  "`rows` without the columns that hold nothing and that `other`, the same
  relation at the other moment, doesn't have. Adding or dropping an empty
  column changes no data."
  [rows other]
  (let [columns (set (column-names other))]
    (map (fn [row]
           (into {} (remove (fn [[k v]] (and (nil? v) (not (columns k))))) row))
         rows)))

(defn- new-column-changes
  "The values in columns that `before` didn't have."
  [table key-columns before after]
  (for [column (remove (set (column-names before)) (column-names after))
        :let [values (map #(get % column) (:rows after))]
        :when (some some? values)]
    (if (apply = values)
      {:new-column (str table "." column) :in-every-row (first values)}
      {:new-column (str table "." column)
       :values (vec (for [row (:rows after) :when (some? (get row column))]
                      [(label key-columns row) (get row column)]))})))

(defn- without-new-columns [rows before]
  (map #(select-keys % (column-names before)) rows))

(defn- unmatched
  "`rows` without those in `others`, each counted once."
  [rows others]
  (loop [rows rows, left (frequencies others), out []]
    (if-let [row (first rows)]
      (if (pos? (get left row 0))
        (recur (rest rows) (update left row dec) out)
        (recur (rest rows) left (conj out row)))
      out)))

(defn- pair-rows
  "[[[before after] ...] removed added]: which of the rows that differ are the
  same row, changed. Rows are matched by `key-columns`. A date can be part of
  the key, so versions that are left are matched by what they are versions of
  and when they were saved."
  [key-columns history before after]
  (reduce (fn [[pairs before after] columns]
            (let [by-columns (fn [rows] (group-by #(select-keys % columns) rows))
                  old (by-columns before)
                  now (by-columns after)
                  same (filter #(= 1 (count (old %)) (count (now %))) (keys old))
                  left (fn [rows] (remove (comp (set same) #(select-keys % columns)) rows))]
              [(into pairs (map #(vector (first (old %)) (first (now %)))) same)
               (left before)
               (left after)]))
          [[] before after]
          (cond-> [key-columns]
            history (conj (conj (vec history) "created_at")))))

(defn- table-changes [table before after]
  (let [key-columns (or (seq (map :name (filter :pk (:columns before))))
                        (column-names before))
        history (history-key table (column-names before))
        before-rows (without-empty-columns (:rows before) after)
        after-rows (without-new-columns (:rows after) before)
        [changed removed added] (pair-rows key-columns history
                                           (unmatched before-rows after-rows)
                                           (unmatched after-rows before-rows))
        version-of (when history
                     (group-by #(select-keys % history) before-rows))
        newest-before #(newest (get version-of (select-keys % history)))
        version (fn [row]
                  (when history
                    {:version (if (= row (newest-before row)) :current :old)}))]
    (concat
      (for [column (remove (set (column-names after)) (column-names before))]
        {:dropped-column (str table "." column)})
      (new-column-changes table key-columns before after)
      (for [[row now] changed]
        (merge {:changed table :row (label key-columns row)}
               (version row)
               {:values (differences row now)}))
      (for [row removed]
        (merge {:removed table :row (label key-columns row)} (version row)))
      (for [row added
            :let [previous (when history (newest-before row))]]
        (if previous
          {:added table
           :row (label key-columns row)
           :compared-to (label key-columns previous)
           :values (dissoc (differences previous row) "id")}
          {:added table :values (into (sorted-map) row)})))))

(defn- view-changes
  "Which rows come, go and change in a view. `told` has the values that the
  changes to the tables tell already, as [id path values]. What is shown
  differently without that, because the view itself changed, is told here."
  [view before after told]
  (let [ids (map #(get % "id") (:rows before))
        key-columns (if (and (seq ids) (every? some? ids) (apply distinct? ids))
                      ["id"]
                      (->> (:columns before)
                           (remove #(#{"json" "jsonb" "geometry"} (:type %)))
                           (map :name)))
        before-rows (without-empty-columns (:rows before) after)
        after-rows (without-new-columns (:rows after) before)
        by-label (fn [rows] (group-by #(label key-columns %) rows))
        lost (by-label (unmatched before-rows after-rows))
        found (by-label (unmatched after-rows before-rows))
        changed (for [l (keys lost) :when (found l)
                      :let [values (when (= 1 (count (lost l)) (count (found l)))
                                     (differences (first (lost l)) (first (found l))))]]
                  (if (every? (fn [[path v]] (told [(get l "id") path v])) values)
                    l
                    {:row l :values values}))
        rows (fn [k labels] (when (seq labels) {k (vec labels)}))
        change (merge (rows :gone (remove found (keys lost)))
                      (rows :new (remove lost (keys found)))
                      (rows :changed changed))]
    (concat
      (for [column (remove (set (column-names after)) (column-names before))]
        {:dropped-column (str view "." column)})
      (when (seq change)
        [(merge {:view view} change)]))))

(defn- changed-values
  "Every value that `table-changes` tell, as [id path values]."
  [table-changes]
  (set (for [{:keys [changed row values]} table-changes
             :when changed
             [path v] values]
         [(get row "id") path v])))

(defn changes
  "What differs between two snapshots, as a list of maps. New empty tables,
  new empty columns and new views aren't listed: they change nothing that was
  there."
  [before after]
  (let [now #(get-in after [:relations %])
        of-kind (fn [kind] (filter (comp #{kind} :kind val) (:relations before)))
        in-tables (for [[name relation] (of-kind :table)
                        change (if (now name)
                                 (table-changes name relation (now name))
                                 [(cond-> {:dropped-table name :rows (count (:rows relation))}
                                    (history-key name (column-names relation))
                                    (assoc :history true))])]
                    change)
        told (changed-values in-tables)
        in-views (for [[name relation] (of-kind :view)
                       change (if (now name)
                                (view-changes name relation (now name) told)
                                [{:dropped-view name}])]
                   change)]
    (concat
      in-tables
      in-views
      (for [[name relation] (:relations after)
            :when (and (= :table (:kind relation))
                       (not (get-in before [:relations name])))
            row (:rows relation)]
        {:added name :values (into (sorted-map) row)})
      (for [[name value] (:sequences before)
            :let [now (get-in after [:sequences name] :dropped)]
            :when (not= value now)]
        {:sequence name :values [value now]}))))

;;; Values that are different on every run ;;;

(def ^:private uuid-re
  #"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

(defn- uuids-in [x]
  (set (re-seq uuid-re (pr-str x))))

(def ^:private time-re
  #"\d{4}-\d\d-\d\d[T ]\d\d:\d\d(:\d\d(\.\d+)?)?(Z|[+-]\d\d(:?\d\d)?)?")

(defn- ->instant [s]
  (let [s (str/replace s " " "T")]
    (or (try (.toInstant (OffsetDateTime/parse s)) (catch Exception _ nil))
        (try (Instant/parse (str s "Z")) (catch Exception _ nil)))))

(defn- during?
  "Whether the string `s` is a moment during the run, or today's date."
  [[from to] s]
  (or (when (re-matches time-re s)
        (when-let [t (->instant s)]
          (not (or (.isBefore ^Instant t from) (.isAfter ^Instant t to)))))
      (= s (str (LocalDate/now (ZoneId/of "Europe/Helsinki"))))
      (= s (str (LocalDate/now (ZoneId/of "UTC"))))))

(defn- map-strings [f x]
  (walk/postwalk #(if (string? %) (f %) %) x))

(defn- stable
  "`changes` with what varies from run to run named: an id that isn't in the
  made-up rows is \"<new id 1>\", a moment during the run is
  \"<time of migration>\". The order is always the same too."
  [known-ids period changes]
  (let [mark-times (fn [s]
                     (if (during? period s)
                       "<time of migration>"
                       (str/replace s time-re
                                    (fn [[t]] (if (during? period t) "<time of migration>" t)))))
        blank (fn [s] (str/replace s uuid-re #(if (known-ids %) % "<new id>")))
        kinds [:view :dropped-table :dropped-view :dropped-column :new-column :removed
               :changed :added :sequence]
        kind (fn [change] (first (keep-indexed #(when (contains? change %2) %1) kinds)))
        sort-labels (fn [change]
                      (reduce (fn [m k] (cond-> m (m k) (update k #(vec (sort-by (comp blank pr-str) %)))))
                              change [:gone :new :changed]))
        names (atom {})
        name-id (fn [id]
                  (if (known-ids id)
                    id
                    (get (swap! names (fn [m] (if (m id) m (assoc m id (str "<new id " (inc (count m)) ">")))))
                         id)))]
    (->> changes
         (map #(if (:view %) (sort-labels %) %))
         (map #(map-strings mark-times %))
         (sort-by (juxt (comp boolean :view) kind (comp blank pr-str)))
         (mapv #(map-strings (fn [s] (str/replace s uuid-re name-id)) %)))))

;;; Made-up rows ;;;

(defn- edn-files
  "{migration-id contents} of the EDN files in old_data/`subdir`."
  [subdir]
  (let [files (for [^java.io.File f (.listFiles (io/file dir subdir))
                    :let [[_ id] (re-matches #"(\d+).*\.edn" (.getName f))]
                    :when id]
                [(parse-long id) f])]
    (doseq [[id same] (group-by first files) :when (next same)]
      (throw (ex-info (str "There are two files for migration " id ": "
                           (str/join ", " (sort (map (comp str second) same)))
                           ". Remove the one that is out of date.")
                      {})))
    (into (sorted-map)
          (for [[id f] files]
            [id (try (edn/read-string (slurp f))
                     (catch Exception e
                       (throw (ex-info (str f " can't be read: " (ex-message e)
                                            ". Is a quote or a bracket missing?")
                                       {} e))))]))))

(defn made-up-rows
  "{migration-id [[table row ...] ...]}: the rows to put in after each
  migration."
  []
  (edn-files "rows"))

(defn- insert-rows! [db groups]
  (with-open [conn (jdbc/get-connection db)]
    (jdbc/execute! conn ["SET TIME ZONE 'UTC'"])
    (doseq [[table & rows] groups, row rows
            :let [sql-name (str/join "." (map #(str "\"" % "\"") (str/split table #"\.")))
                  columns (str/join ", " (map #(str "\"" (name %) "\"") (keys row)))]]
      (try
        (jdbc/execute! conn [(format "INSERT INTO %s (%s) OVERRIDING SYSTEM VALUE SELECT %s FROM jsonb_populate_record(NULL::%s, ?::jsonb)"
                                     sql-name columns columns sql-name)
                             (json/generate-string row)])
        (catch Exception e
          (throw (ex-info (str "A made-up row for " table " can't be inserted: "
                               (ex-message e) "\n" (pr-str row))
                          {:table table :row row} e)))))
    ;; Ids and sequences continue after the made-up rows, as they would.
    (doseq [{:keys [seq table column]}
            (query conn ["SELECT pg_get_serial_sequence(c.oid::regclass::text, a.attname) AS seq,
                                 c.oid::regclass::text AS table, a.attname::text AS column
                          FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid
                          WHERE c.relkind = 'r' AND a.attnum > 0 AND NOT a.attisdropped
                            AND c.relnamespace = 'public'::regnamespace
                            AND pg_get_serial_sequence(c.oid::regclass::text, a.attname) IS NOT NULL"])]
      (jdbc/execute! conn [(format "SELECT setval('%s', greatest((SELECT max(\"%s\") FROM %s), (SELECT last_value FROM %s)))"
                                   seq column table seq)]))))

(defn- empty-tables!
  "Some migrations before `start` add rows of their own, organizations for
  one. Without them there is nothing but the made-up rows."
  [db]
  (let [tables (for [[name {:keys [kind]}] (:relations (snapshot db))
                     :when (= :table kind)]
                 name)]
    (with-open [conn (jdbc/get-connection db)]
      (jdbc/execute! conn [(str "TRUNCATE " (str/join ", " tables))]))))

;;; The walk ;;;

(defn- db-config []
  (update (:db config/default-config) :dbname str "_old_data_test"))

(defrecord ^:private Watched
  ;; A migration that remembers why it failed. Migratus throws another error in
  ;; its place: that the transaction it tries to clean up has been aborted.
           [id name migration cause]
  migratus-proto/Migration
  (id [_] id)
  (migration-type [_] (migratus-proto/migration-type migration))
  (name [_] name)
  (tx? [_ direction] (migratus-proto/tx? migration direction))
  (up [_ config]
    (try (migratus-proto/up migration config)
         (catch Throwable e (reset! cause e) (throw e))))
  (down [_ config] (migratus-proto/down migration config)))

(defn- error-text
  "What went wrong, the database's own explanation included."
  [^Throwable e]
  (->> (iterate #(.getCause ^Throwable %) e)
       (take-while some?)
       (mapcat (fn [e]
                 (if (instance? java.sql.SQLException e)
                   (cons e (take-while some? (iterate #(.getNextException ^java.sql.SQLException %)
                                                      (.getNextException ^java.sql.SQLException e))))
                   [e])))
       ;; This one only says that a statement failed. The next one says why.
       (remove #(and (instance? java.sql.BatchUpdateException %)
                     (.getNextException ^java.sql.SQLException %)))
       (map #(or (ex-message %) (str (class %))))
       distinct
       (str/join "\n")))

(defn- own-output
  "What a migration itself wrote to the log: what it skipped, for example."
  [log]
  (->> (str/split-lines (str log))
       (remove #(or (str/blank? %) (str/includes? % "[migratus.")))
       (str/join "\n")))

(defn- step
  "What `migration` did, from the snapshots around it."
  [migration {:keys [before after known-ids period error result log]}]
  {:id (migratus-proto/id migration)
   :name (migratus/migration-name migration)
   :type (migratus-proto/migration-type migration)
   :sql (:up migration)
   :error error
   :result result
   :output (own-output log)
   :changes (stable known-ids period (changes before after))})

(defn- quietly
  "Runs `f` without its log, which would bury the messages of `problems`."
  [f]
  (binding [*out* (java.io.StringWriter.)
            *err* (java.io.PrintWriter. (java.io.StringWriter.))]
    (f)))

(defn- risks
  "What the schema allows that could remove or change stored versions later."
  [db {:keys [relations]}]
  (let [history? (set (for [[name relation] relations
                            :when (and (= :table (:kind relation))
                                       (history-key name (column-names relation)))]
                        name))]
    (concat
      (for [{:keys [name table]}
            (query db ["SELECT conname::text AS name, conrelid::regclass::text AS table
                        FROM pg_constraint
                        WHERE contype = 'f' AND confdeltype IN ('c', 'n', 'd')
                        ORDER BY 2, 1"])
            :when (history? table)]
        (str table ": removing a row of another table would remove or empty stored versions\n"
             "    (foreign key " name "). Leave out ON DELETE."))
      (for [{:keys [name table]}
            (query db ["SELECT DISTINCT tgname::text AS name, tgrelid::regclass::text AS table
                        FROM pg_trigger WHERE tgenabled = 'D' ORDER BY 2, 1"])]
        (str table ": trigger " name " is switched off. Switch it on again at the end of the\n"
             "    migration.")))))

(defn walk!
  "Builds the made-up old database and migrates it to the newest version.
  Returns {:steps [what each migration did], :result what migrate! returned,
  :pending migrations that didn't run, :snapshot the final contents}."
  []
  (let [db (db-config)
        migratus-config (assoc migrate-db/migration-config :db db)
        rows (made-up-rows)
        known-ids (uuids-in (vals rows))
        started (.minusSeconds (Instant/now) 5)
        period #(vector started (.plusSeconds (Instant/now) 5))
        state (atom nil)
        steps (atom [])
        rows-error (atom nil)
        add-rows! (fn [id]
                    (when-let [groups (rows id)]
                      (insert-rows! db groups)
                      (reset! state (snapshot db))))
        up* @#'migratus/up*
        watched-up*
        (fn [store migration]
          (let [before @state
                cause (atom nil)
                watched (->Watched (migratus-proto/id migration)
                                   (migratus-proto/name migration)
                                   migration cause)
                log (java.io.StringWriter.)
                [result error] (binding [*out* log]
                                 (try [(up* store watched) nil]
                                      (catch Throwable e [nil (or @cause e)])))
                [after error] (try [(snapshot db) error]
                                   ;; A view that stumbles on an old row.
                                   (catch Exception e [before (or error e)]))]
            (swap! steps conj (step migration {:before before
                                               :after after
                                               :known-ids known-ids
                                               :period (period)
                                               :error error
                                               :log log
                                               :result result}))
            (reset! state after)
            (when error (throw error))
            (try (add-rows! (migratus-proto/id migration))
                 ;; migrate! would only say that it failed.
                 (catch Exception e (reset! rows-error e) (throw e)))
            result))]
    (tu/drop-db! db)
    (tu/create-db! db)
    (quietly #(do (migratus/init migratus-config)
                  (migratus/migrate-until-just-before migratus-config (inc start))))
    (empty-tables! db)
    (add-rows! start)
    (let [result (quietly
                   #(with-redefs-fn {#'migrate-db/migration-config migratus-config
                                     ;; What `migrate` calls for each migration.
                                     #'migratus/up* watched-up*}
                      migrate-db/migrate!))
          outcome {:steps @steps
                   :result result
                   :pending (quietly #(vec (migratus/pending-list migratus-config)))
                   :snapshot @state
                   :risks (risks db @state)
                   :rows rows}]
      (tu/drop-db! db)
      (some-> @rows-error throw)
      outcome)))

;;; What may change ;;;

(defn recorded-changes
  "{migration-id contents} of the files in old_data/changes/."
  []
  (edn-files "changes"))

(defn- changes-file [{:keys [name]}]
  (str dir "/changes/" name ".edn"))

(defn- pretty [x]
  (binding [pprint/*print-right-margin* 100
            pprint/*print-miser-width* 60]
    (with-out-str (pprint/pprint x))))

(defn rewrites-history?
  "Whether a stored version of a site, organization or the like was changed or
  removed."
  [changes]
  (boolean (some #(or (:version %) (:history %)) changes)))

(defn- summary
  "One line for each table, view and sequence that changed."
  [changes]
  (let [thing (fn [change]
                (or (:view change) (:changed change) (:removed change) (:added change)
                    (:sequence change) (:dropped-table change) (:dropped-view change)
                    (:dropped-column change) (:new-column change)))
        old #(count (filter (comp #{:old} :version) %))
        rows (fn [n verb changes]
               (when (pos? n)
                 (str n (if (= 1 n) " row " " rows ") verb
                      (when (pos? (old changes))
                        (str ", " (old changes) " of them old versions")))))]
    (str/join
      (for [[thing changes] (sort-by key (group-by thing changes))
            :let [with (fn [k] (filter k changes))
                  views (filter :view changes)
                  in-views (fn [k] (reduce + (map (comp count k) views)))]]
        (str "  " thing ": "
             (->> [(when (some :dropped-table changes)
                     (str "table dropped, with " (:rows (first changes)) " rows"))
                   (when (some :dropped-view changes) "view dropped")
                   (when (some :dropped-column changes) "column dropped")
                   (when-let [change (some #(when (:new-column %) %) changes)]
                     (if (contains? change :in-every-row)
                       (str "new column, with " (pr-str (:in-every-row change)) " in every row")
                       (str "new column, with values in " (count (:values change)) " rows")))
                   (when (some :sequence changes) "sequence set to another value")
                   (if (seq views)
                     (str/join "; " (remove nil? [(rows (in-views :gone) "gone from the view" nil)
                                                  (rows (in-views :new) "new in the view" nil)
                                                  (rows (in-views :changed) "changed in the view" nil)]))
                     (str/join "; " (remove nil? [(rows (count (with :removed)) "removed" (with :removed))
                                                  (rows (count (with :changed)) "changed" (with :changed))
                                                  (rows (count (with :added)) "added" nil)])))]
                  (remove str/blank?)
                  (str/join "; "))
             "\n")))))

(defn changes-rows?
  "Whether the migration is written to change rows: a code migration, or SQL
  with a statement for it."
  [{:keys [type sql]}]
  (or (= :edn type)
      (->> (str/split (or sql "") #"(?m)^\s*--;;")
           (map #(-> %
                     (str/replace #"--[^\n]*" "")
                     (str/replace #"(?s)/\*.*?\*/" "")))
           (mapcat #(str/split % #";"))
           (some #(re-find #"(?i)^\s*(with|update|delete|insert|truncate|merge|do|call|select|copy)\b" %))
           boolean)))

(defn- untested?
  "Whether the migration is written to change rows, but changed none of the
  made-up ones. A new column with the same value everywhere doesn't tell that
  anything was found."
  [{:keys [changes] :as step}]
  (and (changes-rows? step)
       (every? #(contains? % :in-every-row) changes)))

(defn changes-file-text
  "The contents of the file that allows the changes of `step`, with the reasons
  of `record`, the present file."
  [step record]
  (let [reason #(or (get record %) "")]
    (str "{:why\n " (pr-str (reason :why)) "\n\n"
         (when (rewrites-history? (:changes step))
           (str " :why-history-is-rewritten\n "
                (pr-str (reason :why-history-is-rewritten)) "\n\n"))
         (when (untested? step)
           (str " :why-no-row-is-changed\n "
                (pr-str (reason :why-no-row-is-changed)) "\n\n"))
         " :changes\n "
         (str/replace (str/trimr (pretty (:changes step))) "\n" "\n ")
         "}\n")))

(defn record-changes!
  "Writes the changes of `steps` to old_data/changes/. The reasons are left for
  a person to write."
  [steps]
  (let [recorded (recorded-changes)]
    (doseq [{:keys [id changes error] :as step} steps
            :when (and (not error)
                       (or (not= changes (vec (:changes (recorded id))))
                           (and (untested? step) (not (recorded id)))))]
      (spit (changes-file step) (changes-file-text step (recorded id))))))

(def ^:private how-to-record
  "bb record-migration-changes")

(defn- output-text [{:keys [output]}]
  (when-not (str/blank? output)
    (let [lines (str/split-lines output)]
      (str "\nIt wrote this to the log:\n\n"
           (str/join (map #(str "  " % "\n") (take 30 lines)))
           (when (next (drop 29 lines)) "  ...\n")))))

(def ^:private no-row-is-changed
  (str "It looks like it changes existing rows, but it found none among the made-up ones, so\n"
       "nothing here tests that. Add a row that it should change, and one much like it that it\n"
       "should leave alone, to " dir "/rows/ (README.md there says how)."))

(defn- step-problems [{:keys [name type changes error] :as step} record]
  (let [file (changes-file step)
        blank? (fn [k] (str/blank? (get record k)))]
    (cond
      error
      [(str "Migration " name " fails on old data:\n\n"
            (str/replace (error-text error) #"(?m)^" "  ") "\n\n"
            "If the migration itself is right, it met a row that it doesn't expect. The rows are\n"
            "made up, but old databases have rows like them, so it would fail in production too.\n"
            (when (seq changes)
              (str "\nIt also left changes behind when it failed. "
                   (if (= :edn type)
                     (str "Use the :conn that Migratus gives to\n"
                          "migrate-up for everything, not :db, so that a failure undoes all of it.")
                     (str "It runs without a transaction, so\n"
                          "make it possible to run it again, or split it."))
                   " Left behind:\n\n" (summary changes))))]

      (and (nil? record) (empty? changes) (not (untested? step)))
      nil

      (nil? record)
      [(str "Migration " name
            (if (seq changes)
              (str " changes or adds data:\n\n"
                   (summary changes) "\n"
                   "This is all it did to the made-up old rows:\n\n" (pretty changes) "\n")
              " changed no data.\n\n")
            (when (rewrites-history? changes)
              (str "It rewrites stored versions (:version or :history). LIPAS keeps every version as it\n"
                   "was saved: add a new version instead, unless you have a very good reason.\n\n"))
            (when (untested? step) (str no-row-is-changed "\n\n"))
            "If any of this isn't what you meant, fix the migration. If all of it is, run\n\n"
            "  " how-to-record "\n\n"
            "and write the reason in " file ".\n"
            (output-text step))]

      (not= changes (vec (:changes record)))
      [(str "Migration " name " no longer does what\n" file " says.\n\n"
            "Missing now:\n\n" (pretty (vec (remove (set changes) (:changes record)))) "\n"
            "Not in the file:\n\n" (pretty (vec (remove (set (:changes record)) changes))) "\n"
            "If you are still writing this migration or changed the made-up rows, look through the\n"
            "difference and run\n\n  " how-to-record "\n\n"
            "If the migration has been released, it won't run again in production. Then you have\n"
            "changed it, or code that it uses. Put that back, or give the migration its own copy\n"
            "of the old code. If nobody changed anything, the result depends on today's date.")]

      :else
      (concat
        (when (blank? :why)
          [(str file " has no :why.\nWrite there why the migration may change this data.")])
        (when (and (untested? step) (blank? :why-no-row-is-changed))
          [(str "Migration " name " changed none of the made-up rows.\n" no-row-is-changed "\n"
                "If it isn't meant to change any, write why in :why-no-row-is-changed in\n" file ".")])
        (when (and (rewrites-history? changes) (blank? :why-history-is-rewritten))
          [(str "Migration " name " rewrites stored versions, which LIPAS otherwise never does.\n"
                "Add a new version instead. If that really won't do, write why not in\n"
                ":why-history-is-rewritten in " file ".")])))))

(defn- values-of [rows column]
  (remove nil? (map #(get % column) rows)))

(defn- missing-rows
  "What the made-up rows of `table` don't cover, as text, or nil."
  [table {:keys [columns rows]}]
  (cond
    (allowed-gaps table) nil
    (empty? rows) [(str table ": no rows")]
    :else
    (for [{:keys [name type required in_unique_index]} columns
          :let [values (values-of rows name)
                comparable (map #(if (string? %) (str/lower-case (str/trim %)) %) values)]
          problem [(when (empty? values)
                     "no row has a value")
                   (when (and (not required) (= (count values) (count rows)))
                     "no row has NULL")
                   (when (and (seq values)
                              (not in_unique_index)
                              (#{"text" "integer" "bigint" "uuid" "character varying" "citext"} type)
                              (apply distinct? comparable))
                     "no two rows have the same value")]
          :when (and problem (not (allowed-gaps (str table "." name))))]
      (str table "." name ": " problem))))

(defn coverage-problems
  "Tables and columns that the made-up rows leave empty or too tidy, so that a
  later migration would be tested on less than it should."
  [{:keys [snapshot steps]}]
  (when-let [missing (->> (:relations snapshot)
                          (filter (comp #{:table} :kind val))
                          (mapcat (fn [[table relation]] (missing-rows table relation)))
                          seq)]
    [(str "The made-up old database is missing something that the next migrations should meet:\n\n"
          (str/join "\n" (map #(str "  " %) missing)) "\n\n"
          "If you dropped a key or a NOT NULL, did you mean to? If you added a table or a column,\n"
          "add rows for it in\n"
          dir "/rows/<number of the migration that adds it>.edn, for example\n"
          "  " dir "/rows/" (:id (last steps)) ".edn\n"
          "Two rows are usually enough: one with everything, and a copy with another id and\n"
          "NULL wherever it is allowed. README.md there says more.")]))

(defn- migration-files []
  (sort (map #(.getName ^java.io.File %) (.listFiles (io/file "resources/migrations")))))

(defn- file-id [file]
  (some-> (re-matches #"(\d+)-[^.]+(\.up\.sql|\.down\.sql|\.edn)" file) second parse-long))

(defn numbering-problems
  "Migrations that production would run at another point than this test does,
  or not at all. known-migrations.txt has the numbers that production has run
  for certain."
  ([] (numbering-problems (migration-files)
                          (->> (str/split-lines (slurp (str dir "/known-migrations.txt")))
                               (map parse-long))))
  ([files known]
   (let [ids (set (keep file-id files))
         newest (apply max known)]
     (concat
       (for [file files :when (not (file-id file))]
         (str "resources/migrations/" file " isn't named like a migration, so it never runs.\n"
              "The name is <number>-<name>.up.sql, .down.sql or .edn."))
       (for [id (sort ids) :when (and (< id newest) (not ((set known) id)))]
         (str "Migration " id " has a lower number than migration " newest ", which production has\n"
              "run already. So production would run it last, on all the data, but here it runs\n"
              "earlier and misses rows, or runs on none at all. Give it a number later than every\n"
              "other migration, and rename its files in " dir " too."))
       (for [id known :when (not (ids id))]
         (str "Migration " id " is gone, but production has run it. If you gave it another number,\n"
              "production would run it a second time. Put the file back as it was."))))))

(defn- this-years-rows
  "Made-up versions from the current year. What a migration does to them can
  be different next year: sports_site_by_year has one version for each year."
  [rows]
  (let [this-year (str (.getYear (LocalDate/now (ZoneId/of "UTC"))) "-")]
    (for [[id groups] rows
          [table & rows] groups
          row rows
          :when (str/starts-with? (str (:event_date row)) this-year)]
      (str dir "/rows/" id "*: the row " (:id row) " of " table " has an event_date\n"
           "from this year, so the result would change next year. Give it an earlier year."))))

(defn problems
  "Everything that is wrong, as messages for the person who has to fix it."
  [{:keys [steps result pending rows risks] :as outcome} recorded]
  (let [ran (set (map :id steps))
        failed? (some :error steps)]
    (concat
      (numbering-problems)
      (this-years-rows rows)
      (mapcat #(step-problems % (recorded (:id %))) steps)
      (when (and (not failed?) (or (not= :success result) (seq pending)))
        [(str "migrate! returned " result " and left these migrations undone: " (pr-str pending))])
      (when-not failed?
        (concat
          (for [id (keys recorded) :when (not (ran id))]
            (str dir "/changes/" id "* belongs to no migration after " start
                 ". Rename or remove it."))
          (for [id (keys rows) :when (not (or (= start id) (ran id)))]
            (str dir "/rows/" id "* belongs to no migration after " start
                 ", so its rows are never used. Rename it."))
          (for [risk risks]
            (str "The migrations leave stored versions at risk:\n\n  " risk))
          (coverage-problems outcome))))))
