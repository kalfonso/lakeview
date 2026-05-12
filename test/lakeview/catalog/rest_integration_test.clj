(ns lakeview.catalog.rest-integration-test
  "Integration tests that exercise the REST catalog adapter against the
   docker-compose `iceberg-rest` fixture (test-fixture/docker-compose.yml).

   These tests are gated on the fixture being reachable. The gate lives
   on `LAKEVIEW_REST_FIXTURE_URL` (defaults to
   http://localhost:8181); set `LAKEVIEW_SKIP_INTEGRATION=1` to opt out
   even when the URL is set. CI runs `make fixture-up` before invoking
   the test target, so the fixture is up. Local dev hits the same path
   via `make fixture-up && make test`.

   We skip silently (logging a single line) rather than fail when the
   fixture is unreachable, because the unit-test path
   (`rest_test.clj`) covers the pure helpers and we don't want to
   block contributors who have not yet pulled the fixture."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [lakeview.catalog :as catalog]
            [lakeview.catalog.rest :as rest])
  (:import (java.io Closeable)
           (java.net URI URL)
           (java.util UUID)))

(def ^:private default-fixture-url "http://localhost:8181")

(defn- fixture-url []
  (or (System/getenv "LAKEVIEW_REST_FIXTURE_URL") default-fixture-url))

(defn- skip-integration? []
  (or (= "1" (System/getenv "LAKEVIEW_SKIP_INTEGRATION"))
      (= "true" (some-> (System/getenv "LAKEVIEW_SKIP_INTEGRATION") str/lower-case))))

(defn- fixture-reachable?
  "GET /v1/config with a 1s timeout. Any 2xx counts as reachable."
  [base-url]
  (try
    (let [conn (.openConnection ^URL (URL. (str base-url "/v1/config")))]
      (.setConnectTimeout conn 1000)
      (.setReadTimeout conn 1000)
      (.connect conn)
      (let [code (.getResponseCode conn)]
        (and (>= code 200) (< code 300))))
    (catch Exception _ false)))

(defn- skip-or-run [body-fn]
  (cond
    (skip-integration?)
    (println "[rest-integration] LAKEVIEW_SKIP_INTEGRATION set, skipping")

    (not (fixture-reachable? (fixture-url)))
    (println (format "[rest-integration] fixture unreachable at %s, skipping"
                     (fixture-url)))

    :else
    (body-fn)))

(defn- fixture-config
  "Build adapter config pointing at the local docker-compose fixture.
   The S3 endpoint that the catalog itself hits is the in-network URL
   (`http://ministack:4566`) wired in the compose file; from the JVM
   running this test on the host, we never need to touch S3 directly
   (we don't write data files). We still hand RESTCatalog the host-
   visible endpoint so that any side-loaded FileIO calls don't dial
   container DNS."
  [adapter-id]
  {:id                    adapter-id
   :uri                   (fixture-url)
   :warehouse             "s3://warehouse/"
   :s3-endpoint           (or (System/getenv "LAKEVIEW_S3_ENDPOINT")
                              "http://localhost:4566")
   :s3-region             "us-east-1"
   :s3-access-key         "test"
   :s3-secret-key         "test"
   :s3-path-style-access? true})

(defn- ns-name-for-test []
  (str "lakeview_rest_it_" (str/replace (str (UUID/randomUUID)) "-" "_")))

(deftest roundtrip-against-fixture
  (skip-or-run
   (fn []
     (let [^Closeable adapter (rest/open (fixture-config "rest-fixture"))
           ns-segments        [(ns-name-for-test)]
           rest-cat           (:rest-catalog adapter)
           ns-obj             (org.apache.iceberg.catalog.Namespace/of
                               (into-array String ns-segments))
           table-name         "events"
           tid                (org.apache.iceberg.catalog.TableIdentifier/of
                               ns-obj table-name)
           schema             (org.apache.iceberg.Schema.
                               (into-array
                                org.apache.iceberg.types.Types$NestedField
                                [(org.apache.iceberg.types.Types$NestedField/required
                                  1 "id" (org.apache.iceberg.types.Types$LongType/get))
                                 (org.apache.iceberg.types.Types$NestedField/optional
                                  2 "payload" (org.apache.iceberg.types.Types$StringType/get))]))]
       (try
         (.createNamespace rest-cat ns-obj {})
         (.createTable rest-cat tid schema)

         (testing "catalog-id"
           (is (= "rest-fixture" (catalog/catalog-id adapter))))

         (testing "list-namespaces includes the freshly-created namespace"
           (is (some #{ns-segments} (catalog/list-namespaces adapter))))

         (testing "list-tables includes the freshly-created table"
           (let [refs (catalog/list-tables adapter ns-segments)]
             (is (= 1 (count refs)))
             (is (= {:catalog "rest-fixture"
                     :schema  (first ns-segments)
                     :table   table-name}
                    (first refs)))))

         (testing "current-snapshot is nil before any data is written"
           (is (nil? (catalog/current-snapshot
                      adapter
                      {:catalog "rest-fixture"
                       :schema  (first ns-segments)
                       :table   table-name}))))

         (testing "load-table-metadata returns metadata pointer + format-version"
           (let [m (catalog/load-table-metadata
                    adapter
                    {:catalog "rest-fixture"
                     :schema  (first ns-segments)
                     :table   table-name})]
             (is (string? (:metadata-location m)))
             (is (str/starts-with? (:metadata-location m) "s3://warehouse/"))
             (is (#{1 2} (:format-version m)))
             (is (= 0 (:schema-id m)))
             (is (= 0 (:partition-spec-id m)))
             (is (= 0 (:sort-order-id m)))
             (is (map? (:properties m)))))

         (testing "load-table-schema returns Iceberg-native field list"
           (let [s (catalog/load-table-schema
                    adapter
                    {:catalog "rest-fixture"
                     :schema  (first ns-segments)
                     :table   table-name})]
             (is (= 0 (:schema-id s)))
             (is (= [{:id 1 :name "id"      :type "long"
                      :required? true  :doc ""}
                     {:id 2 :name "payload" :type "string"
                      :required? false :doc ""}]
                    (:fields s)))))

         (testing "list-snapshots is [] for an unwritten table (issue #86)"
           (is (= [] (catalog/list-snapshots
                      adapter
                      {:catalog "rest-fixture"
                       :schema  (first ns-segments)
                       :table   table-name}))))
         (finally
           (try (.dropTable rest-cat tid true) (catch Exception _))
           (try (.dropNamespace rest-cat ns-obj) (catch Exception _))
           (.close adapter)))))))
