(ns lakeview.views-storage-saturated-test
  "Saturated storage-bloat coverage for `views/storage-view`. Mirrors the
   shape of `lakeview.health/storage-bloat-component` (PR #61, issue #60
   High): when current-bytes = 0 and all-referenced-bytes > 0 the bloat
   multiplier is conceptually infinite, but `##Inf` round-trips through
   jsonista as the bare `Infinity` token which Postgres JSONB rejects.

   The view emits `:bloat-multiplier nil` plus `:saturated? true` instead.
   These tests live in their own namespace so they don't merge-conflict
   with `views_test.clj`, which is concurrently being modified on PR #53."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [jsonista.core :as json]
            [lakeview.views :as views]
            [lakeview.test-doubles :as td]))

(def ^:private tref
  {:catalog "iceberg" :schema "analytics" :table "events"})

(deftest storage-view-saturated-case-flags-and-nil-multiplier
  (testing "current=0, all>0 -> :saturated? true, :bloat-multiplier nil"
    (let [eng    (td/scripted-engine
                  [["events$all_data_files"
                    [{:all_referenced_bytes 1000000000000 :snapshot_count 4}]]
                   ["AS current_bytes"
                    [{:current_bytes 0}]]
                   ["GROUP BY partition" []]])
          result (views/storage-view eng tref 50)]
      (is (= 0 (:current-bytes result)))
      (is (= 1000000000000 (:all-referenced-bytes result)))
      (is (= 1000000000000 (:time-travel-bytes result)))
      (is (true? (:saturated? result)))
      (is (nil? (:bloat-multiplier result))
          "must be nil, not ##Inf -- jsonista emits the bare 'Infinity' literal which Postgres JSONB rejects"))))

(deftest storage-view-empty-case-not-saturated
  (testing "current=0, all=0 -> :saturated? false, :bloat-multiplier 1.0"
    (let [eng    (td/scripted-engine [])
          result (views/storage-view eng tref 50)]
      (is (false? (:saturated? result)))
      (is (= 1.0 (:bloat-multiplier result))))))

(deftest storage-view-normal-case-not-saturated
  (testing "current>0, all>0 -> :saturated? false, :bloat-multiplier ratio"
    (let [eng    (td/scripted-engine
                  [["events$all_data_files"
                    [{:all_referenced_bytes 300 :snapshot_count 4}]]
                   ["AS current_bytes"
                    [{:current_bytes 100}]]
                   ["GROUP BY partition" []]])
          result (views/storage-view eng tref 50)]
      (is (false? (:saturated? result)))
      (is (= 3.0 (:bloat-multiplier result))))))

(deftest storage-view-output-serializes-to-valid-json
  (testing "saturated case round-trips through jsonista without Infinity/NaN tokens"
    (let [eng (td/scripted-engine
               [["events$all_data_files"
                 [{:all_referenced_bytes 1000000000000 :snapshot_count 4}]]
                ["AS current_bytes"
                 [{:current_bytes 0}]]
                ["GROUP BY partition" []]])
          serialized (json/write-value-as-string (views/storage-view eng tref 50))]
      (is (not (str/includes? serialized "Infinity"))
          (str "must not contain non-standard 'Infinity' token, got: " serialized))
      (is (not (str/includes? serialized "NaN"))
          (str "must not contain non-standard 'NaN' token, got: " serialized)))))
