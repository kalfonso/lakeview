(ns lakeview.sql.trino-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [lakeview.sql.trino :as t]))

(def ^:private tref
  {:catalog "iceberg" :schema "analytics" :table "events"})

(deftest qualifies-metadata-views
  (testing "table-health-sql emits a fully qualified $files reference"
    (let [sql (t/table-health-sql tref)]
      (is (str/includes? sql "\"iceberg\".\"analytics\".\"events$files\""))
      (is (str/includes? sql "WHERE content = 0")
          "scopes to data files, not delete files")))
  (testing "snapshot-timeline-sql injects the day window"
    (let [sql (t/snapshot-timeline-sql tref 7)]
      (is (str/includes? sql "events$snapshots"))
      (is (str/includes? sql "INTERVAL '7' DAY"))))
  (testing "manifest-health-sql targets $manifests"
    (is (str/includes? (t/manifest-health-sql tref) "events$manifests")))
  (testing "all-referenced-bytes-sql approximates via $snapshots.summary"
    (let [sql (t/all-referenced-bytes-sql tref)]
      (is (str/includes? sql "events$snapshots")
          "Trino has no $all_data_files; aggregate over $snapshots instead")
      (is (str/includes? sql "'total-files-size'")
          "use the per-snapshot summary key for cumulative bytes")
      (is (str/includes? sql "AS all_referenced_bytes"))
      (is (str/includes? sql "AS snapshot_count")))))

(deftest quotes-and-escapes-identifiers
  (testing "all three identifier parts are quoted"
    (let [sql (t/table-health-sql tref)]
      (is (str/includes? sql "\"iceberg\"") "catalog is quoted")
      (is (str/includes? sql "\"analytics\"") "schema is quoted")))
  (testing "embedded double-quote in a table name is escaped, not passed through"
    (let [evil {:catalog "c" :schema "s" :table "t\"; DROP TABLE x; --"}
          sql  (t/table-health-sql evil)]
      (is (not (str/includes? sql "\"t\"; DROP"))
          "the unescaped attack pattern (single quote then DDL) must not appear")
      (is (str/includes? sql "\"t\"\"; DROP TABLE x; --$files\"")
          "embedded quote is doubled per Trino/Athena/Snowflake convention -- whole payload sits inside one quoted identifier")))
  (testing "double-quote in catalog or schema is also escaped"
    (let [tricky {:catalog "ca\"t" :schema "sch\"" :table "tbl"}
          sql    (t/manifest-health-sql tricky)]
      (is (str/includes? sql "\"ca\"\"t\""))
      (is (str/includes? sql "\"sch\"\"\".")))))

(deftest small-file-threshold-is-32-MiB
  (is (= 33554432 t/small-file-threshold-bytes))
  (is (str/includes? (t/table-health-sql tref) "33554432")))

(deftest validates-input
  (testing "missing identifiers throw"
    (is (thrown? clojure.lang.ExceptionInfo
                 (t/table-health-sql {:catalog "x" :schema "y"}))))
  (testing "non-positive limits throw"
    (is (thrown? clojure.lang.ExceptionInfo (t/partition-cost-sql tref 0)))
    (is (thrown? clojure.lang.ExceptionInfo (t/snapshot-timeline-sql tref -1)))))

(deftest partition-cost-orders-and-limits
  (let [sql (t/partition-cost-sql tref 50)]
    (is (str/includes? sql "ORDER BY partition_bytes DESC"))
    (is (str/includes? sql "LIMIT 50"))
    (is (str/includes? sql "GROUP BY partition"))))
