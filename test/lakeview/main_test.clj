(ns lakeview.main-test
  "Unit tests for `lakeview.main/config` env-var parsing."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.main :as main])
  (:import (java.util UUID)))

(defn- env-fn
  "Build a (k -> value) function over a map. Mirrors `System/getenv`
   semantics: missing key returns nil."
  [m]
  (fn [k] (get m k)))

(deftest ^:unit config-omits-bootstrap-by-default
  (let [c (main/config-from-env
           (env-fn {"LAKEVIEW_PG_URL" "jdbc:postgresql://x/y"}))]
    (is (nil? (:bootstrap c)) "no bootstrap unless profile is set")))

(deftest ^:unit config-fixture-rest-profile-emits-bootstrap
  (let [c (main/config-from-env
           (env-fn {"LAKEVIEW_PG_URL"            "jdbc:postgresql://x/y"
                    "LAKEVIEW_TRINO_URL"         "jdbc:trino://trino:8080/iceberg"
                    "LAKEVIEW_TRINO_USER"        "lakeview"
                    "LAKEVIEW_BOOTSTRAP_PROFILE" "fixture-rest"}))
        b (:bootstrap c)]

    (testing "bootstrap is set with the iceberg-rest fixture defaults"
      (is (some? b))
      (is (= "iceberg-rest" (:name b)))
      (is (= "rest" (:type b)))
      (is (= "iceberg" (:trino-catalog b))
          "the Trino-side catalog id is `iceberg` per test-fixture/trino/catalog/iceberg.properties")
      (is (= ["demo"] (:namespace b)))
      (is (= ["customers" "orders" "shipments"] (:tables b)))
      (is (uuid? (:tenant-id b))))

    (testing "config carries the bootstrap config to system/start!"
      (is (= b (:bootstrap c))))))

(deftest ^:unit config-rejects-unknown-bootstrap-profile
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"unknown LAKEVIEW_BOOTSTRAP_PROFILE"
       (main/config-from-env
        (env-fn {"LAKEVIEW_PG_URL"            "jdbc:postgresql://x/y"
                 "LAKEVIEW_BOOTSTRAP_PROFILE" "definitely-not-a-real-profile"})))))
