(ns lakeview.cadence-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.cadence :as cad]))

(deftest clamp-bounds
  (testing "nil passes through"
    (is (nil? (cad/clamp nil))))
  (testing "values inside the envelope are returned untouched"
    (is (= 60000        (cad/clamp 60000)))
    (is (= 300000       (cad/clamp 300000)))
    (is (= 86400000     (cad/clamp 86400000))))
  (testing "below-floor is raised to floor"
    (is (= cad/floor-ms (cad/clamp 0)))
    (is (= cad/floor-ms (cad/clamp 1)))
    (is (= cad/floor-ms (cad/clamp 59999)))
    (is (= cad/floor-ms (cad/clamp -1000))))
  (testing "above-ceiling is lowered to ceiling"
    (is (= cad/ceiling-ms (cad/clamp 86400001)))
    (is (= cad/ceiling-ms (cad/clamp (* 7 86400000)))))
  (testing "non-long numerics are coerced"
    (is (= 60000 (cad/clamp 60000.0)))))

(deftest effective-interval-precedence
  (testing "table override beats catalog override and default"
    (is (= 90000
           (cad/effective-interval-ms
            {:table-override   90000
             :catalog-override 600000
             :default          300000}))))
  (testing "catalog override is used when table override is nil"
    (is (= 600000
           (cad/effective-interval-ms
            {:table-override   nil
             :catalog-override 600000
             :default          300000}))))
  (testing "default is used when both overrides are nil"
    (is (= 300000
           (cad/effective-interval-ms
            {:table-override nil :catalog-override nil :default 300000}))))
  (testing "deployment default falls back to package default when default is nil"
    (is (= cad/default-ms
           (cad/effective-interval-ms
            {:table-override nil :catalog-override nil :default nil}))))
  (testing "out-of-range values are clamped, not rejected"
    (is (= cad/floor-ms
           (cad/effective-interval-ms
            {:table-override 0 :catalog-override 600000 :default 300000})))
    (is (= cad/ceiling-ms
           (cad/effective-interval-ms
            {:table-override (* 7 86400000)
             :catalog-override nil
             :default 300000}))))
  (testing "a missing :default key works the same as nil"
    (is (= cad/default-ms
           (cad/effective-interval-ms {})))))
