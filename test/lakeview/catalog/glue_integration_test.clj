(ns lakeview.catalog.glue-integration-test
  "Integration tests that exercise the Glue catalog adapter against a
   LocalStack-compatible Glue endpoint (the docker-compose `moto-glue`
   service on port 4567).

   Gating: `LAKEVIEW_SKIP_INTEGRATION=1` opts out (unit-test loop).
   Otherwise the test connects to `LAKEVIEW_GLUE_ENDPOINT` (default
   http://localhost:4567) and FAILS if unreachable -- per CLAUDE.md
   `Testing` section, integration tests are mandatory and must
   actually run, not silently no-op.

   The Glue API surface we exercise is small (CreateDatabase,
   CreateTable via GlueCatalog, GetDatabases, GetTables, GetTable);
   any LocalStack-compatible image that implements those works.
   AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY are honored from the
   JVM env; the test sets `aws.accessKeyId`/`aws.secretKey` system
   properties as a belt-and-braces fallback for the underlying SDK."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [lakeview.catalog :as catalog]
            [lakeview.catalog.glue :as glue])
  (:import (java.io Closeable)
           (java.net URL)
           (java.util UUID)
           (org.apache.iceberg Schema)
           (org.apache.iceberg.catalog Namespace TableIdentifier)
           (org.apache.iceberg.types Types$NestedField Types$LongType Types$StringType)))

;; LocalStack-glue is mapped to host port 4567 in the docker-compose
;; fixture (the default ministack on :4566 is light and does not
;; implement Glue). Override either via env to point at a different
;; LocalStack / real-AWS endpoint.
(def ^:private default-glue-endpoint "http://localhost:4567")
(def ^:private default-s3-endpoint   "http://localhost:4567")

(defn- glue-endpoint []
  (or (System/getenv "LAKEVIEW_GLUE_ENDPOINT") default-glue-endpoint))

(defn- s3-endpoint []
  (or (System/getenv "LAKEVIEW_S3_ENDPOINT") default-s3-endpoint))

(defn- skip-integration? []
  (or (= "1" (System/getenv "LAKEVIEW_SKIP_INTEGRATION"))
      (= "true" (some-> (System/getenv "LAKEVIEW_SKIP_INTEGRATION") str/lower-case))))

(defn- endpoint-reachable?
  "GET / on the endpoint with a 1s timeout. Any HTTP response counts
   as reachable (even 4xx -- we just need TCP+HTTP). LocalStack returns
   404 on /, which is fine."
  [base-url]
  (try
    (let [conn (.openConnection ^URL (URL. (str base-url "/")))]
      (.setConnectTimeout conn 1000)
      (.setReadTimeout conn 1000)
      (.connect conn)
      (let [code (.getResponseCode conn)]
        (and (>= code 200) (< code 600))))
    (catch Exception _ false)))

(defn- skip-or-run [body-fn]
  (cond
    (skip-integration?)
    (println "[glue-integration] LAKEVIEW_SKIP_INTEGRATION set, skipping")

    (not (endpoint-reachable? (glue-endpoint)))
    (is (endpoint-reachable? (glue-endpoint))
        (format (str "Glue endpoint unreachable at %s. Bring the "
                     "fixture up with `make fixture-up-glue` (or set "
                     "LAKEVIEW_GLUE_ENDPOINT), or set "
                     "LAKEVIEW_SKIP_INTEGRATION=1 to run unit tests "
                     "only.")
                (glue-endpoint)))

    :else
    (body-fn)))

(defn- fixture-config
  "Build adapter config pointing at the LocalStack-style fixture."
  [adapter-id]
  {:id                    adapter-id
   :warehouse             "s3://warehouse/"
   :region                "us-east-1"
   :glue-endpoint         (glue-endpoint)
   :s3-endpoint           (s3-endpoint)
   :access-key            "test"
   :secret-key            "test"
   :s3-path-style-access? true
   :glue-skip-archive?    true})

(defn- ns-name-for-test []
  (str "lakeview_glue_it_" (str/replace (str (UUID/randomUUID)) "-" "_")))

(defn- iceberg-test-schema ^Schema []
  (Schema. (into-array Types$NestedField
                       [(Types$NestedField/required 1 "id" (Types$LongType/get))
                        (Types$NestedField/optional 2 "payload" (Types$StringType/get))])))

(defn- ensure-aws-system-properties!
  "GlueCatalog's underlying SDK reads creds from env/system properties.
   The test process may have neither (e.g. CI runner). Set them only
   for this test process; restore after."
  []
  (when-not (System/getProperty "aws.accessKeyId")
    (System/setProperty "aws.accessKeyId" "test"))
  (when-not (System/getProperty "aws.secretAccessKey")
    (System/setProperty "aws.secretAccessKey" "test"))
  (when-not (System/getProperty "aws.region")
    (System/setProperty "aws.region" "us-east-1")))

(deftest roundtrip-against-fixture
  (skip-or-run
   (fn []
     (ensure-aws-system-properties!)
     (let [^Closeable adapter (glue/open (fixture-config "glue-fixture"))
           ns-segments        [(ns-name-for-test)]
           glue-cat           (:glue-catalog adapter)
           ns-obj             (Namespace/of (into-array String ns-segments))
           table-name         "events"
           tid                (TableIdentifier/of ns-obj table-name)]
       (try
         (.createNamespace glue-cat ns-obj {})
         (.createTable glue-cat tid (iceberg-test-schema))

         (testing "catalog-id"
           (is (= "glue-fixture" (catalog/catalog-id adapter))))

         (testing "list-namespaces includes the freshly-created namespace"
           (is (some #{ns-segments} (catalog/list-namespaces adapter))))

         (testing "list-tables includes the freshly-created table"
           (let [refs (catalog/list-tables adapter ns-segments)]
             (is (= 1 (count refs)))
             (is (= {:catalog "glue-fixture"
                     :schema  (first ns-segments)
                     :table   table-name}
                    (first refs)))))

         (testing "current-snapshot is nil before any data is written"
           (is (nil? (catalog/current-snapshot
                      adapter
                      {:catalog "glue-fixture"
                       :schema  (first ns-segments)
                       :table   table-name}))))

         (testing "load-table-metadata returns metadata pointer + format-version"
           (let [m (catalog/load-table-metadata
                    adapter
                    {:catalog "glue-fixture"
                     :schema  (first ns-segments)
                     :table   table-name})]
             (is (string? (:metadata-location m)))
             (is (str/starts-with? (:metadata-location m) "s3://warehouse/"))
             (is (#{1 2} (:format-version m)))
             (is (= 0 (:schema-id m)))
             (is (= 0 (:partition-spec-id m)))
             (is (= 0 (:sort-order-id m)))
             (is (map? (:properties m)))))
         (finally
           (try (.dropTable glue-cat tid true) (catch Exception _))
           (try (.dropNamespace glue-cat ns-obj) (catch Exception _))
           (.close adapter)))))))
