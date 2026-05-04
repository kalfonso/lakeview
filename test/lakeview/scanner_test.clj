(ns lakeview.scanner-test
  "Pure unit tests for `lakeview.scanner`. The end-to-end scanner +
   advisory-lock path is exercised in `scanner_integration_test.clj`."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.scanner :as scanner]))

(deftest ^:unit advisory-key-health-uses-catalog-table-pair
  (let [k (#'scanner/advisory-key {:catalog-id 1 :table-id 2 :scan-kind :health})]
    (is (= [1 2] k))
    (is (vector? k))))

(deftest ^:unit advisory-key-defaults-to-health-when-kind-omitted
  (is (= [12345 67890]
         (#'scanner/advisory-key {:catalog-id 12345 :table-id 67890}))))

(deftest ^:unit advisory-key-timeline-uses-table-and-discriminator
  (let [k (#'scanner/advisory-key {:catalog-id 1 :table-id 42 :scan-kind :timeline})]
    (is (= 42 (first k)))
    (is (= (#'scanner/scan-kind-codes :timeline) (second k))
        "second slot must carry the timeline discriminator")
    (testing "discriminator is well above plausible table-ids (5000 cap per NFRs)"
      (is (> (Math/abs (long (second k))) 1000000)))))

(deftest ^:unit scan-kind-codes-are-stable
  ;; If this changes, in-flight Postgres advisory locks held by a
  ;; previous scanner version would not match.
  (is (= (unchecked-int 0x40000002) (#'scanner/scan-kind-codes :timeline))))
