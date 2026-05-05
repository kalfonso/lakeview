(ns lakeview.catalog.glue-test
  "Unit tests for the pure helpers in `lakeview.catalog.glue`.

   The integration coverage that exercises a live `GlueCatalog`
   against a LocalStack-compatible Glue endpoint lives in
   `lakeview.catalog.glue-integration-test`."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.catalog.glue :as glue]))

(deftest build-properties-required-only
  (testing "minimum config produces just :warehouse"
    (is (= {"warehouse" "s3://bucket/iceberg/"}
           (#'glue/build-properties {:warehouse "s3://bucket/iceberg/"})))))

(deftest build-properties-region
  (is (= {"warehouse"     "s3://bucket/"
          "client.region" "ap-southeast-2"}
         (#'glue/build-properties
          {:warehouse "s3://bucket/"
           :region    "ap-southeast-2"}))))

(deftest build-properties-localstack
  (testing "localstack-shaped config flips io-impl + path-style + endpoints"
    (is (= {"warehouse"            "s3://warehouse/"
            "io-impl"              "org.apache.iceberg.aws.s3.S3FileIO"
            "s3.endpoint"          "http://localhost:4566"
            "client.region"        "us-east-1"
            "glue.endpoint"        "http://localhost:4566"
            "s3.access-key-id"     "test"
            "s3.secret-access-key" "test"
            "s3.path-style-access" "true"}
           (#'glue/build-properties
            {:warehouse             "s3://warehouse/"
             :region                "us-east-1"
             :glue-endpoint         "http://localhost:4566"
             :s3-endpoint           "http://localhost:4566"
             :access-key            "test"
             :secret-key            "test"
             :s3-path-style-access? true})))))

(deftest build-properties-glue-knobs
  (testing ":glue-catalog-id and :glue-skip-archive? render as glue.* props"
    (is (= {"warehouse"         "s3://w/"
            "glue.id"           "111122223333"
            "glue.skip-archive" "true"}
           (#'glue/build-properties
            {:warehouse          "s3://w/"
             :glue-catalog-id    "111122223333"
             :glue-skip-archive? true})))
    (testing "false skip-archive flag still renders (don't elide)"
      (is (= "false"
             (get (#'glue/build-properties
                   {:warehouse          "s3://w/"
                    :glue-skip-archive? false})
                  "glue.skip-archive"))))))

(deftest build-properties-extra-properties-merge-last
  (testing ":extra-properties wins over earlier-derived defaults"
    (is (= {"warehouse" "s3://w/"
            "io-impl"   "org.apache.iceberg.io.ResolvingFileIO"}
           (#'glue/build-properties
            {:warehouse        "s3://w/"
             :extra-properties {"io-impl" "org.apache.iceberg.io.ResolvingFileIO"}})))))

(deftest open-rejects-missing-warehouse
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"requires a :warehouse string"
       (glue/open {:id "glue"}))))

(deftest open-error-does-not-leak-credentials
  (testing "ex-info data carries only :id, never :access-key / :secret-key"
    (try
      (glue/open {:id         "glue-prod"
                  :access-key "AKIA-LEAK"
                  :secret-key "should-never-appear"})
      (is false "expected ex-info")
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (is (= #{:id} (set (keys data))))
          (is (= "glue-prod" (:id data))))))))
