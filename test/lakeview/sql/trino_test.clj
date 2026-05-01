(ns lakeview.sql.trino-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [lakeview.sql.trino :as t]))

(def ^:private tref
  {:catalog "iceberg" :schema "analytics" :table "events"})

(deftest qualifies-metadata-views
  (testing "table-health-sql emits a fully qualified $files reference"
    (let [sql (t/table-health-sql tref)]
      (is (str/includes? sql "iceberg.analytics.\"events$files\""))
      (is (str/includes? sql "WHERE content = 0")
          "scopes to data files, not delete files")))
  (testing "snapshot-timeline-sql injects the day window"
    (let [sql (t/snapshot-timeline-sql tref 7)]
      (is (str/includes? sql "events$snapshots"))
      (is (str/includes? sql "INTERVAL '7' DAY"))))
  (testing "manifest-health-sql targets $manifests"
    (is (str/includes? (t/manifest-health-sql tref) "events$manifests")))
  (testing "all-referenced-bytes-sql targets $all_data_files"
    (is (str/includes? (t/all-referenced-bytes-sql tref) "events$all_data_files"))))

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
