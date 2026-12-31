(ns lipas.migrations.old-data-test
  "Every migration runs on a made-up old database, with old and awkward rows,
  and may change only what test/resources/old_data/changes/ says it may. New
  migrations are included by themselves. See test/resources/old_data/README.md."
  (:require [clojure.test :refer [deftest is]]
            [environ.core :as environ]
            [lipas.migrations.old-data :as old-data]))

(deftest migrations-keep-old-data-test
  (let [{:keys [steps] :as outcome} (old-data/walk!)]
    (when (= "true" (:record-migration-changes environ/env))
      (old-data/record-changes! steps))
    (is (seq steps) "No migration ran.")
    (doseq [problem (old-data/problems outcome (old-data/recorded-changes))]
      (is false problem))))
