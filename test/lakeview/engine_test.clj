(ns lakeview.engine-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.engine :as engine]
            [lakeview.test-doubles :as td]))

(deftest engine-protocol-and-predicate
  (let [eng (td/scripted-engine :trino [["SELECT 1" [{:n 1}]]])]
    (testing "engine? recognizes implementations"
      (is (engine/engine? eng))
      (is (not (engine/engine? {})))
      (is (not (engine/engine? "trino"))))
    (testing "engine-id returns the configured id"
      (is (= :trino (engine/engine-id eng))))
    (testing "execute-sql dispatches by substring match"
      (is (= [{:n 1}] (engine/execute-sql eng "SELECT 1 AS n"))))
    (testing "execute-sql returns empty on no match"
      (is (= [] (engine/execute-sql eng "SELECT 2"))))))
