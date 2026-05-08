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

(deftest ^:unit auto-migrate-defaults-to-true-when-env-absent
  (let [c (main/config-from-env (env-fn {"LAKEVIEW_PG_URL" "jdbc:postgresql://x/y"}))]
    (is (true? (:auto-migrate? c))
        "back-compat: existing deployments expect startup auto-migrate")))

(deftest ^:unit auto-migrate-can-be-disabled-via-env
  ;; Operators that prefer out-of-band migrations (CI step before deploy)
  ;; flip this off so the running image only consumes already-applied DDL.
  (doseq [v ["false" "0" "no" "off"]]
    (let [c (main/config-from-env (env-fn {"LAKEVIEW_PG_URL"        "jdbc:postgresql://x/y"
                                           "LAKEVIEW_AUTO_MIGRATE"  v}))]
      (is (false? (:auto-migrate? c))
          (str "expected :auto-migrate? false for env value " (pr-str v))))))

;; ----- CLI subcommand dispatch ------------------------------------------

(deftest ^:unit parse-command-routes-to-server-when-no-args
  (is (= [:serve] (main/parse-command []))))

(deftest ^:unit parse-command-routes-known-subcommands
  (is (= [:migrate]   (main/parse-command ["migrate"])))
  (is (= [:rollback]  (main/parse-command ["rollback"])))
  (is (= [:pending]   (main/parse-command ["pending"])))
  (is (= [:state]     (main/parse-command ["state"]))))

(deftest ^:unit parse-command-rollback-to-id
  (is (= [:rollback-to 3] (main/parse-command ["rollback" "--to" "3"]))
      "operator can target a specific id to undo every migration above it"))

(deftest ^:unit parse-command-rejects-unknown-subcommand
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"unknown subcommand"
       (main/parse-command ["frobnicate"]))))

(deftest ^:unit parse-command-rejects-malformed-rollback-to
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"--to expects"
       (main/parse-command ["rollback" "--to" "not-a-number"])))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"--to expects"
       (main/parse-command ["rollback" "--to"]))))
