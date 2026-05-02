(ns lakeview.scanner-test
  "Pure unit tests for `lakeview.scanner`. The end-to-end scanner +
   advisory-lock path is exercised in `scanner_integration_test.clj`."
  (:require [clojure.test :refer [deftest is]]
            [lakeview.scanner :as scanner]))

(deftest ^:unit advisory-key-packs-into-int4-pair
  (is (= [1 2] (#'scanner/advisory-key 1 2)))
  (is (= [12345 67890] (#'scanner/advisory-key 12345 67890)))
  (is (vector? (#'scanner/advisory-key 1 2))))
