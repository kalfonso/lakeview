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
  (testing "all-referenced-bytes-sql derives cumulative bytes from $snapshots.summary"
    ;; Trino does not expose $all_files; the slice 1 fallback sums
    ;; `summary['added-files-size']` across the snapshot history.
    (let [sql (t/all-referenced-bytes-sql tref)]
      (is (str/includes? sql "events$snapshots"))
      (is (str/includes? sql "added-files-size"))))
  (testing "file-format-sql aggregates $files by file_format (issue #79)"
    (let [sql (t/file-format-sql tref)]
      (is (str/includes? sql "events$files"))
      (is (str/includes? sql "file_format"))
      (is (str/includes? sql "WHERE content = 0")
          "scopes to data files, not delete files")
      (is (str/includes? sql "GROUP BY file_format"))))
  (testing "latest-snapshot-added-bytes-sql pulls just the newest commit's size"
    (let [sql (t/latest-snapshot-added-bytes-sql tref)]
      (is (str/includes? sql "events$snapshots"))
      (is (str/includes? sql "added-files-size"))
      (is (str/includes? sql "ORDER BY committed_at DESC"))
      (is (str/includes? sql "LIMIT 1"))))
  (testing "current-schema-sql reads information_schema.columns (issue #81)"
    (let [sql (t/current-schema-sql tref)]
      (is (str/includes? sql "information_schema.columns"))
      (is (str/includes? sql "ordinal_position"))
      (is (str/includes? sql "column_name"))
      (is (str/includes? sql "data_type"))
      (is (str/includes? sql "is_nullable"))
      (is (str/includes? sql "comment"))
      (is (str/includes? sql "table_schema"))
      (is (str/includes? sql "table_name"))
      (is (str/includes? sql "ORDER BY ordinal_position")))))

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
