(ns lakeview.ui.format-test
  "Pure-function tests for the formatters used across the LakeView
   panels. No DOM, no fetch -- exercised under the shadow-cljs
   node-test target."
  (:require [cljs.test :refer [deftest is testing]]
            [lakeview.ui.format :as fmt]))

(deftest score-grade-bands
  (is (= "good" (fmt/score-grade 100)))
  (is (= "good" (fmt/score-grade 75)))
  (is (= "warn" (fmt/score-grade 74)))
  (is (= "warn" (fmt/score-grade 55)))
  (is (= "bad"  (fmt/score-grade 54)))
  (is (= "bad"  (fmt/score-grade nil))))

(deftest badge-class-for-each-grade
  (is (= "badge badge-green" (fmt/badge-class-for "good")))
  (is (= "badge badge-amber" (fmt/badge-class-for "warn")))
  (is (= "badge badge-red"   (fmt/badge-class-for "bad"))))

(deftest relative-time-buckets
  (is (= "-" (fmt/relative-time nil)))
  (is (= "-" (fmt/relative-time -1)))
  (is (= "just now" (fmt/relative-time 0)))
  (is (= "just now" (fmt/relative-time 4999)))
  (is (= "5s ago"   (fmt/relative-time 5000)))
  (is (= "1m ago"   (fmt/relative-time 60000)))
  (is (= "1h ago"   (fmt/relative-time (* 60 60 1000)))))

(deftest fmt-bytes-binary-prefixes
  (is (= "0 B"     (fmt/fmt-bytes 0)))
  (is (= "1.0 KB"  (fmt/fmt-bytes 1024)))
  (is (= "1.5 KB"  (fmt/fmt-bytes (+ 1024 512))))
  (is (= "1.0 MB"  (fmt/fmt-bytes (* 1024 1024)))))

(deftest op-class-mapping
  (is (= "op-append"    (fmt/op-class "append")))
  (is (= "op-overwrite" (fmt/op-class "OVERWRITE")))
  (is (= "op-delete"    (fmt/op-class "delete")))
  (is (= "op-replace"   (fmt/op-class "replace")))
  (is (= "op-dot"       (fmt/op-class nil)))
  (is (= "op-dot"       (fmt/op-class "unknown"))))

(deftest color-for-format-table
  (is (= "#3fb950" (fmt/color-for-format "PARQUET")))
  (is (= "#1f6feb" (fmt/color-for-format "ORC")))
  (is (= "#d29922" (fmt/color-for-format "AVRO")))
  (is (= "#6e7681" (fmt/color-for-format "WHATEVER"))))

(deftest fmt-ts-padding
  (testing "always pads month/day/hour/min/sec to two digits"
    ;; 1970-01-01 00:00:05 UTC -- localised by the JS Date, but the
    ;; padding guarantee holds regardless of the runtime's TZ.
    (let [s (fmt/fmt-ts 5000)]
      (is (re-matches #"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}" s)))))
