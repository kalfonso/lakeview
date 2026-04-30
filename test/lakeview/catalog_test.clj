(ns lakeview.catalog-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.catalog :as catalog]
            [lakeview.test-doubles :as td]))

(deftest table-ref-predicate
  (testing "well-formed table refs pass"
    (is (catalog/table-ref? {:catalog "c" :schema "s" :table "t"})))
  (testing "missing keys fail"
    (is (not (catalog/table-ref? {:catalog "c" :schema "s"})))
    (is (not (catalog/table-ref? {:catalog "c" :schema "s" :table 1})))
    (is (not (catalog/table-ref? nil)))
    (is (not (catalog/table-ref? "iceberg.s.t")))))

(deftest catalog-protocol-roundtrip
  (let [tref {:catalog "iceberg" :schema "analytics" :table "events"}
        cat  (td/static-catalog
              {:id              :prod-glue
               :namespaces      [["analytics"]]
               :tables-by-ns    {["analytics"] [tref]}
               :snapshot-by-ref {tref {:snapshot-id 42 :schema-id 3
                                       :sequence-number 7 :committed-at-ms 1000}}
               :metadata-by-ref {tref {:metadata-location "s3://b/p/v9.metadata.json"
                                       :format-version    2
                                       :schema-id         3}}})]
    (is (= :prod-glue (catalog/catalog-id cat)))
    (is (= [["analytics"]] (catalog/list-namespaces cat)))
    (is (= [tref] (catalog/list-tables cat ["analytics"])))
    (is (= 42 (:snapshot-id (catalog/current-snapshot cat tref))))
    (is (= 2 (:format-version (catalog/load-table-metadata cat tref))))))
