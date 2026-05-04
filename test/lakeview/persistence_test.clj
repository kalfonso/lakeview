(ns lakeview.persistence-test
  "Unit tests for the pure helpers in `lakeview.persistence`. Integration
   tests against a real Postgres live in `persistence_integration_test.clj`."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.persistence :as p]))

(def ^:private sample-health-view
  "Mirrors the `lakeview.views/health-view` shape exactly enough that the
   metric-rows expander can be exercised without a live engine."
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
               :snapshot-count 87}
   :health {:score 62
            :weights {:small-files 0.4 :manifest-bloat 0.2
                      :delete-burden 0.2 :storage-bloat 0.2}
            :components {:small-files {:score 35 :ratio 0.65
                                       :small-files 8120 :total-files 12450}
                         :manifest-bloat {:score 80 :manifest-count 311
                                          :avg-files-per-manifest 40.0}
                         :delete-burden {:score 70 :ratio 0.0375
                                         :delete-files 450 :data-files 12000}
                         :storage-bloat {:score 50 :multiplier 1.49
                                         :current-bytes 410000000000
                                         :all-referenced-bytes 612000000000}}}})

(deftest ^:unit metric-rows-fans-out-to-expected-shape
  (let [rows (#'p/metric-rows
              {:observed-at  "2026-04-30T13:55:00Z"
               :table-id     42
               :scan-run-id  99
               :metrics-map  (:metrics sample-health-view)
               :score-result (:health sample-health-view)})
        names (->> rows (map :metric_name) set)]

    (testing "every whitelisted metric becomes one scalar row"
      (is (every? names (map #(str "health.metrics." (name %))
                             @#'p/metric-keys))))

    (testing "each component emits one component-axis row"
      (is (every? names ["health.component.small-files"
                         "health.component.manifest-bloat"
                         "health.component.delete-burden"
                         "health.component.storage-bloat"])))

    (testing "the composite score is present exactly once"
      (is (contains? names "health.score"))
      (is (= 1 (count (filter #(= "health.score" (:metric_name %)) rows)))))

    (testing "table_id and scan_run_id are propagated"
      (is (every? #(= 42 (:table_id %)) rows))
      (is (every? #(= 99 (:scan_run_id %)) rows)))

    (testing "BIGINT-shaped values survive without truncation"
      ;; the `metrics.value_num` column is DOUBLE so the byte-magnitude
      ;; round-trip happens at read time. Here we just assert the writer
      ;; preserves magnitude when widening to double.
      (let [bytes-row (some #(when (= "health.metrics.total-bytes"
                                      (:metric_name %)) %) rows)]
        (is (= 4.12334566677e11 (:value_num bytes-row)))))))

(deftest ^:unit metric-rows-skips-nil-metrics
  (let [rows (#'p/metric-rows
              {:observed-at "2026-04-30T13:55:00Z"
               :table-id    1 :scan-run-id 1
               :metrics-map {:total-files 10
                             :small-files nil} ; skipped
               :score-result (:health sample-health-view)})
        names (->> rows (map :metric_name) set)]
    (is (contains? names "health.metrics.total-files"))
    (is (not (contains? names "health.metrics.small-files")))))

;; -- snapshot timeline helpers (issue #54) ---------------------------------

(deftest ^:unit coerce-operation-passes-whitelist
  (doseq [op ["append" "overwrite" "delete" "replace"]]
    (is (= op (#'p/coerce-operation op))
        (str op " is on the migration 002 whitelist"))))

(deftest ^:unit coerce-operation-coerces-unknown-to-nil
  ;; snapshots_operation_check would otherwise fail the whole row.
  ;; Drop the value; keep the row.
  (is (nil? (#'p/coerce-operation "compact")))
  (is (nil? (#'p/coerce-operation "")))
  (is (nil? (#'p/coerce-operation nil))))

(deftest ^:unit normalize-summary-stringifies-timestamps
  (let [inst (java.time.Instant/parse "2026-04-29T07:15:00Z")
        out  (#'p/normalize-summary
              {:snapshot_id 42
               :parent_id   41
               :committed_at inst
               :operation "append"
               :files_added 5
               :engine "spark"})]
    (is (= "2026-04-29T07:15:00Z" (:committed_at out)))
    (is (= 42 (:snapshot_id out)))
    (is (= "spark" (:engine out)))))

(deftest ^:unit ->utc-offset-accepts-strings-instants-timestamps
  (is (some? (#'p/->utc-offset "2026-04-29T07:15:00Z")))
  (is (some? (#'p/->utc-offset (java.time.Instant/parse "2026-04-29T07:15:00Z"))))
  (is (some? (#'p/->utc-offset (java.sql.Timestamp.
                                (.toEpochMilli
                                 (java.time.Instant/parse
                                  "2026-04-29T07:15:00Z"))))))
  (is (nil? (#'p/->utc-offset nil))))

(deftest ^:unit ->utc-offset-accepts-offset-and-naive-string-forms
  ;; #59 Medium: fixtures and future engines may hand back non-ISO_INSTANT
  ;; strings. All three forms must coerce to the same UTC OffsetDateTime
  ;; so rows are not silently dropped at upsert time.
  (let [expected (java.time.OffsetDateTime/of
                  2026 4 29 7 15 0 0 java.time.ZoneOffset/UTC)]
    (testing "ISO_INSTANT (Z suffix)"
      (is (= expected (#'p/->utc-offset "2026-04-29T07:15:00Z"))))
    (testing "ISO_OFFSET_DATE_TIME (+00:00 suffix)"
      (is (= expected (#'p/->utc-offset "2026-04-29T07:15:00+00:00"))))
    (testing "Postgres-text style (space separator, naive UTC)"
      (is (= expected (#'p/->utc-offset "2026-04-29 07:15:00"))))
    (testing "garbage string yields nil, not an exception"
      (is (nil? (#'p/->utc-offset "not-a-timestamp"))))))

(deftest ^:unit ->iso-string-renders-timestamp-as-iso8601
  ;; #59 High regression guard. read-recent-snapshots renders the
  ;; TIMESTAMPTZ column via ->iso-string; the timeline parser then
  ;; consumes the result via Instant/parse. (str ts) on a
  ;; java.sql.Timestamp would yield "2026-04-29 07:15:00.0" -- a
  ;; format Instant/parse rejects -- which is the bug that silently
  ;; emptied summary.daily even with non-zero summary.totals.commits.
  (let [inst (java.time.Instant/parse "2026-04-29T07:15:00Z")
        ts   (java.sql.Timestamp. (.toEpochMilli inst))
        odt  (java.time.OffsetDateTime/ofInstant inst java.time.ZoneOffset/UTC)]
    (testing "Timestamp -> ISO-8601"
      (let [s (#'p/->iso-string ts)]
        (is (= "2026-04-29T07:15:00Z" s))
        (is (= inst (java.time.Instant/parse s)))))
    (testing "OffsetDateTime -> ISO-8601"
      (is (= "2026-04-29T07:15:00Z" (#'p/->iso-string odt))))
    (testing "Instant -> ISO-8601"
      (is (= "2026-04-29T07:15:00Z" (#'p/->iso-string inst))))
    (testing "nil passes through"
      (is (nil? (#'p/->iso-string nil))))))
