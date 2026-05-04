(ns lakeview.catalog.rest-test
  "Unit tests for the pure helpers in `lakeview.catalog.rest`.

   The integration coverage that exercises a live `RESTCatalog`
   against the docker-compose `iceberg-rest` fixture lives in
   `lakeview.catalog.rest-integration-test`."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.catalog.rest :as rest]))

(deftest build-properties-required-only
  (testing "minimum config produces just :uri"
    (is (= {"uri" "http://localhost:8181"}
           (#'rest/build-properties {:uri "http://localhost:8181"})))))

(deftest build-properties-bearer-token
  (is (= {"uri"   "https://catalog.example/v1"
          "token" "abc.def"}
         (#'rest/build-properties
          {:uri   "https://catalog.example/v1"
           :token "abc.def"}))))

(deftest build-properties-s3-warehouse
  (testing "S3 endpoint flips io-impl to S3FileIO and propagates creds"
    (is (= {"uri"                  "http://localhost:8181"
            "warehouse"            "s3://warehouse/"
            "io-impl"              "org.apache.iceberg.aws.s3.S3FileIO"
            "s3.endpoint"          "http://localhost:4566"
            "client.region"        "us-east-1"
            "s3.access-key-id"     "test"
            "s3.secret-access-key" "test"
            "s3.path-style-access" "true"}
           (#'rest/build-properties
            {:uri                   "http://localhost:8181"
             :warehouse             "s3://warehouse/"
             :s3-endpoint           "http://localhost:4566"
             :s3-region             "us-east-1"
             :s3-access-key         "test"
             :s3-secret-key         "test"
             :s3-path-style-access? true})))))

(deftest build-properties-extra-properties-merge-last
  (testing ":extra-properties wins over earlier-derived defaults"
    (is (= {"uri"     "http://localhost:8181"
            "io-impl" "org.apache.iceberg.io.ResolvingFileIO"}
           (#'rest/build-properties
            {:uri              "http://localhost:8181"
             :extra-properties {"io-impl" "org.apache.iceberg.io.ResolvingFileIO"}})))))

(deftest open-rejects-missing-uri
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"requires a :uri string"
       (rest/open {:id "rest"}))))
