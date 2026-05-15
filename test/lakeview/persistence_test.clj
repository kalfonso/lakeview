(ns lakeview.persistence-test
  "Unit tests for the pure helpers in `lakeview.persistence`. Integration
   tests against a real Postgres live in `persistence_integration_test.clj`."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.persistence :as p]))

(def ^:private sample-health-view
  "Mirrors the `lakeview.views/health-view` shape exactly enough that the
   metric-rows expander can be exercised without a live engine. Post-#94
   there is no composite score / per-component rows; the persisted
   payload is the flat metrics map plus a `health.scan` marker."
  {:table-ref {:catalog "iceberg" :schema "demo" :table "customers"}
   :metrics   {:total-files 12450
               :small-files 8120
               :data-files  12000
               :delete-files 450
               :partition-count 365
               :total-bytes 412334566677
               :small-file-bytes 91234567
               :avg-file-size 33121883
               :p50-file-size 18004112
               :manifest-count 311
               :avg-files-per-manifest 40.0
               :total-manifest-bytes 18234556
               :current-bytes 410000000000
               :all-referenced-bytes 612000000000
               :snapshot-count 87}})

(deftest ^:unit metric-rows-fans-out-to-expected-shape
  (let [rows (#'p/metric-rows
              {:observed-at "2026-04-30T13:55:00Z"
               :table-id    42
               :scan-run-id 99
               :metrics-map (:metrics sample-health-view)})
        names (->> rows (map :metric_name) set)]

    (testing "every whitelisted metric becomes one scalar row"
      (is (every? names (map #(str "health.metrics." (name %))
                             @#'p/metric-keys))))

    (testing "a single `health.scan` marker row records the scan id"
      (is (contains? names "health.scan"))
      (is (= 1 (count (filter #(= "health.scan" (:metric_name %)) rows)))))

    (testing "no composite score / component rows are written"
      (is (not (contains? names "health.score")))
      (is (not-any? #(.startsWith ^String % "health.component.") names)))

    (testing "table_id and scan_run_id are propagated"
      (is (every? #(= 42 (:table_id %)) rows))
      (is (every? #(= 99 (:scan_run_id %)) rows)))

    (testing "BIGINT-shaped values survive without truncation"
      (let [bytes-row (some #(when (= "health.metrics.total-bytes"
                                      (:metric_name %)) %) rows)]
        (is (= 4.12334566677e11 (:value_num bytes-row)))))))

(deftest ^:unit metric-rows-skips-nil-metrics
  (let [rows (#'p/metric-rows
              {:observed-at "2026-04-30T13:55:00Z"
               :table-id    1 :scan-run-id 1
               :metrics-map {:total-files 10
                             :small-files nil}})
        names (->> rows (map :metric_name) set)]
    (is (contains? names "health.metrics.total-files"))
    (is (not (contains? names "health.metrics.small-files")))))
