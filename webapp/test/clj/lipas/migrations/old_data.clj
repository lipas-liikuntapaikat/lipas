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
  geometries are taken as they are stored."
  [sql-name columns]
  (let [geometries (filter #(#{"geometry" "geography"} (:type %)) columns)]
    (str "SELECT (to_jsonb(t)"
         (when (seq geometries)
           (str " || jsonb_build_object("
                (str/join ", " (for [{:keys [name]} geometries]
                                 (format "'%s', t.\"%s\"::text" name name)))
                ")"))
         ")::text AS row FROM " sql-name " t")))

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
                      :rows (mapv (comp parse-json :row)
                                  (query conn [(rows-sql sql_name cols)]))}]))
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
        after-rows (without-empty-columns (:rows after) before)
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
  "Which rows come and go in a view. What is in them is told by the changes to
  its tables. They are recorded because a migration can hide rows by changing
  only the view."
  [view before after]
  (let [ids (map #(get % "id") (:rows before))
        key-columns (if (and (seq ids) (every? some? ids) (apply distinct? ids))
                      ["id"]
                      (->> (:columns before)
                           (remove #(#{"json" "jsonb" "geometry"} (:type %)))
                           (map :name)))
        before-rows (without-empty-columns (:rows before) after)
        after-rows (without-empty-columns (:rows after) before)
        labels (fn [rows] (set (map #(label key-columns %) rows)))
        lost (labels (unmatched before-rows after-rows))
        found (labels (unmatched after-rows before-rows))
        rows (fn [k labels] (when (seq labels) {k (vec labels)}))
        change (merge (rows :gone (remove found lost))
                      (rows :new (remove lost found))
                      (rows :changed (filter found lost)))]
    (concat
      (for [column (remove (set (column-names after)) (column-names before))]
        {:dropped-column (str view "." column)})
      (when (seq change)
        [(merge {:view view} change)]))))

(defn changes
  "What differs between two snapshots, as a list of maps. New empty tables,
  new empty columns and new views aren't listed: they change nothing that was
  there."
  [before after]
  (concat
    (for [[name relation] (:relations before)
          :let [now (get-in after [:relations name])]
          change (cond
                   (nil? now)
                   [(if (= :view (:kind relation))
                      {:dropped-view name}
                      {:dropped-table name :rows (count (:rows relation))})]

                   (= :view (:kind relation)) (view-changes name relation now)
                   :else (table-changes name relation now))]
      change)
    (for [[name relation] (:relations after)
          :when (and (= :table (:kind relation))
                     (not (get-in before [:relations name])))
          row (:rows relation)]
      {:added name :values (into (sorted-map) row)})
    (for [[name value] (:sequences before)
          :let [now (get-in after [:sequences name] :dropped)]
          :when (not= value now)]
      {:sequence name :values [value now]})))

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
        kinds [:view :dropped-table :dropped-view :dropped-column :removed :changed
               :added :sequence]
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
  "{migration-id file} of the EDN files in old_data/`subdir`."
  [subdir]
  (into (sorted-map)
        (for [f (.listFiles (io/file dir subdir))
              :let [[_ id] (re-matches #"(\d+).*\.edn" (.getName ^java.io.File f))]
              :when id]
          [(parse-long id) f])))

(defn made-up-rows
  "{migration-id [[table row ...] ...]}: the rows to put in after each
  migration."
  []
  (update-vals (edn-files "rows")
               #(edn/read-string (slurp %))))

(defn- insert-rows! [db groups]
  (with-open [conn (jdbc/get-connection db)]
    (jdbc/execute! conn ["SET TIME ZONE 'UTC'"])
    (doseq [[table & rows] groups, row rows
            :let [sql-name (str/join "." (map #(str "\"" % "\"") (str/split table #"\.")))
                  columns (str/join ", " (map #(str "\"" (name %) "\"") (keys row)))]]
      (try
        (jdbc/execute! conn [(format "INSERT INTO %s (%s) SELECT %s FROM jsonb_populate_record(NULL::%s, ?::jsonb)"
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

(defn- step
  "What `migration` did, from the snapshots around it."
  [migration {:keys [before after known-ids period error result]}]
  {:id (migratus-proto/id migration)
   :name (migratus/migration-name migration)
   :type (migratus-proto/migration-type migration)
   :sql (:up migration)
   :error error
   :result result
   :changes (stable known-ids period (changes before after))})

(defn- quietly
  "Runs `f` without its log, which would bury the messages of `problems`."
  [f]
  (binding [*out* (java.io.StringWriter.)
            *err* (java.io.PrintWriter. (java.io.StringWriter.))]
    (f)))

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
                [result error] (try [(up* store watched) nil]
                                    (catch Throwable e [nil e]))
                after (snapshot db)]
            (swap! steps conj (step migration {:before before
                                               :after after
                                               :known-ids known-ids
                                               :period (period)
                                               :error (when error (or @cause error))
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
                   :rows rows}]
      (tu/drop-db! db)
      (some-> @rows-error throw)
      outcome)))

;;; What may change ;;;

(defn recorded-changes
  "{migration-id contents} of the files in old_data/changes/."
  []
  (update-vals (edn-files "changes") #(edn/read-string (slurp %))))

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
  (boolean (some #(and (:version %) (or (:changed %) (:removed %))) changes)))

(defn- summary
  "One line for each table, view and sequence that changed."
  [changes]
  (let [thing (fn [change]
                (or (:view change) (:changed change) (:removed change) (:added change)
                    (:sequence change) (:dropped-table change) (:dropped-view change)
                    (:dropped-column change)))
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

(defn changes-file-text
  "The contents of the file that allows the changes of `step`, with the reasons
  of `record`, the present file."
  [step record]
  (let [reason #(or (get record %) "")]
    (str "{:why\n " (pr-str (reason :why)) "\n\n"
         (when (rewrites-history? (:changes step))
           (str " :why-history-is-rewritten\n "
                (pr-str (reason :why-history-is-rewritten)) "\n\n"))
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
                       (not= changes (vec (:changes (recorded id)))))]
      (spit (changes-file step) (changes-file-text step (recorded id))))))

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

(def ^:private how-to-record
  "bb record-migration-changes")

(defn- step-problems [{:keys [id name changes error] :as step} record]
  (let [file (changes-file step)
        blank? (fn [k] (str/blank? (get record k)))]
    (cond
      error
      [(str "Migration " name " fails on old data:\n\n"
            (str/replace (error-text error) #"(?m)^" "  ") "\n\n"
            "The rows are made up, but old databases have rows like them, and the deploy would stop\n"
            "here. Make the migration cope with them."
            (when (seq changes)
              (str "\n\nIt also left changes behind when it failed. Use the :conn that Migratus gives\n"
                   "to migrate-up for everything, not :db, so that a failure undoes all of it. Left behind:\n\n"
                   (summary changes))))]

      (and (empty? changes) (nil? record) (not (changes-rows? step)))
      nil

      (and (empty? changes) (nil? record))
      [(str "Migration " name " looks like it changes existing rows, but it changed none of\n"
            "the made-up ones, so nothing here tests it.\n\n"
            "Add a row that it should change, and one much like it that it should leave alone, to\n"
            dir "/rows/ (README.md there says how). If it isn't meant to change any, write\n"
            file " with\n\n  {:why \"<why it finds nothing to change>\" :changes []}")]

      (and (seq changes) (nil? record))
      [(str "Migration " name " changes or adds data:\n\n"
            (summary changes) "\n"
            "This is all it did to the made-up old rows:\n\n" (pretty changes) "\n"
            (when (rewrites-history? changes)
              (str "It rewrites stored versions (:version). LIPAS keeps every version as it was saved:\n"
                   "add a new version instead, unless you have a very good reason.\n\n"))
            "If any of this isn't what you meant, fix the migration. If all of it is, run\n\n"
            "  " how-to-record "\n\n"
            "and write the reason in " file ".")]

      (not= changes (vec (:changes record)))
      [(str "Migration " name " no longer does what " file "\nsays.\n\n"
            "Missing now:\n\n" (pretty (vec (remove (set changes) (:changes record)))) "\n"
            "Not in the file:\n\n" (pretty (vec (remove (set (:changes record)) changes))) "\n"
            "If you are still writing this migration or added made-up rows, look through the\n"
            "difference and run\n\n  " how-to-record "\n\n"
            "If the migration has been released, it won't run again in production. Then you have\n"
            "changed it, or code that it uses. Put that back, or give the migration its own copy\n"
            "of the old code.")]

      :else
      (concat
        (when (blank? :why)
          [(str file " has no :why. Write there why migration " id "\nmay change this data.")])
        (when (and (rewrites-history? changes) (blank? :why-history-is-rewritten))
          [(str "Migration " name " rewrites stored versions, which LIPAS otherwise never does.\n"
                "Add a new version instead. If that really won't do, write why not in\n"
                ":why-history-is-rewritten in " file ".")])))))

(defn- values-of [rows column]
  (remove nil? (map #(get % column) rows)))

(defn- missing-rows
  "What the made-up rows of `table` don't cover, as text, or nil."
  [table {:keys [columns rows]}]
  (if (empty? rows)
    [(str table ": no rows")]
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
          :when problem]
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
          "Did you add a table or a column? Then add rows for it in\n"
          dir "/rows/<number of the migration that adds it>.edn, for example\n"
          "  " dir "/rows/" (:id (last steps)) ".edn\n"
          "Two rows are usually enough: one with everything, and a copy with another id and\n"
          "NULL wherever it is allowed. README.md there says more.")]))

(defn problems
  "Everything that is wrong, as messages for the person who has to fix it."
  [{:keys [steps result pending rows] :as outcome} recorded]
  (let [ran (set (map :id steps))
        failed? (some :error steps)]
    (concat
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
          (coverage-problems outcome))))))
