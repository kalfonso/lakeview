(ns lakeview.orphan-files-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.orphan-files :as orphans]))

(deftest ^:unit normalise-collapses-storage-aliases
  (testing "s3a -> s3"
    (is (= "s3://bucket/key" (orphans/normalise "s3a://bucket/key"))))
  (testing "abfs -> abfss (TLS variant is canonical)"
    (is (= "abfss://acct/file"
           (orphans/normalise "abfs://acct/file"))))
  (testing "trailing slash stripped"
    (is (= "s3://bucket" (orphans/normalise "s3://bucket/"))))
  (testing "nil pass-through"
    (is (nil? (orphans/normalise nil)))))

(deftest ^:unit partition-for-extracts-partition-segment
  (let [loc "s3://w/db.db/orders"]
    (testing "single-key partition"
      (is (= "event_date=2026-05-01"
             (orphans/partition-for
              loc
              "s3://w/db.db/orders/data/event_date=2026-05-01/00000-1-abc.parquet"))))
    (testing "multi-key partition path"
      (is (= "event_date=2026-05-01/region=eu"
             (orphans/partition-for
              loc
              "s3://w/db.db/orders/data/event_date=2026-05-01/region=eu/00000-1-abc.parquet"))))
    (testing "unpartitioned data file"
      (is (= "(root)"
             (orphans/partition-for
              loc
              "s3://w/db.db/orders/data/00000-1-abc.parquet"))))
    (testing "stray metadata file"
      (is (= "(non-data)"
             (orphans/partition-for
              loc
              "s3://w/db.db/orders/metadata/v1.metadata.json"))))
    (testing "s3a alias is normalised before comparison"
      (is (= "event_date=2026-05-01"
             (orphans/partition-for
              loc
              "s3a://w/db.db/orders/data/event_date=2026-05-01/x.parquet"))))))
