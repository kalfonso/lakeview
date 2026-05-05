(ns lakeview.engine.trino-integration-test
  "Integration test against the docker-compose Trino fixture (port 8080).

   Skips automatically when the fixture is unreachable or when
   `LAKEVIEW_SKIP_INTEGRATION=1` is set. The fixture is brought up via
   `make fixture-up` and seeds the `iceberg.demo.{customers,orders,
   shipments}` tables described in `test-fixture/README.md`.

   Coverage goal: every SQL template exported by `lakeview.sql.trino`
   is exercised against the live engine, plus the composite shape that
   the `lakeview.views/health-view` returns when fed the engine's row
   maps. Asserts shape (column presence + reasonable types), not row
   content -- per-view golden tests live alongside each view."
  (:require [clojure.test :refer [deftest is]]
            [lakeview.engine :as engine]
            [lakeview.engine.trino :as trino]
            [lakeview.sql.trino :as sql]
            [lakeview.views :as views])
  (:import (java.io Closeable)
           (java.net HttpURLConnection URL)))

(def ^:private trino-url "http://localhost:8080/v1/info")

(defn- fixture-reachable?
  "Probe the Trino HTTP info endpoint with a short timeout."
  []
  (try
    (let [^HttpURLConnection conn (.openConnection (URL. trino-url))]
      (.setConnectTimeout conn 1000)
      (.setReadTimeout conn 1000)
      (.setRequestMethod conn "GET")
      (let [code (.getResponseCode conn)]
        (.disconnect conn)
        (<= 200 code 299)))
    (catch Exception _ false)))

(defn- skip? []
  (or (= "1" (System/getenv "LAKEVIEW_SKIP_INTEGRATION"))
      (not (fixture-reachable?))))

(defmacro with-engine
  [[binding] & body]
  `(let [~binding (trino/engine {:host "localhost" :port 8080 :user "lakeview"})]
     (try ~@body
          (finally (.close ^Closeable ~binding)))))

(deftest ^:integration trino-engine-runs-health-sql
  (if (skip?)
    (println "[skip] trino-engine-runs-health-sql -- fixture unreachable")
    (with-engine [eng]
      (let [tref {:catalog "iceberg" :schema "demo" :table "customers"}
            rows (engine/execute-sql eng (sql/table-health-sql tref))]
        (is (= 1 (count rows)) "table-health returns one row")
        (let [r (first rows)]
          (is (contains? r :total_files))
          (is (contains? r :total_bytes))
          (is (contains? r :small_files)))))))

(deftest ^:integration trino-engine-runs-snapshot-timeline
  (if (skip?)
    (println "[skip] trino-engine-runs-snapshot-timeline -- fixture unreachable")
    (with-engine [eng]
      (let [tref {:catalog "iceberg" :schema "demo" :table "customers"}
            rows (engine/execute-sql eng (sql/snapshot-timeline-sql tref 30))]
        (is (sequential? rows))
        (when (seq rows)
          (let [r (first rows)]
            (is (contains? r :snapshot_id))
            (is (contains? r :operation))))))))

(deftest ^:integration trino-engine-runs-manifest-and-delete-queries
  (if (skip?)
    (println "[skip] trino-engine-runs-manifest-and-delete-queries -- fixture unreachable")
    (with-engine [eng]
      (let [tref      {:catalog "iceberg" :schema "demo" :table "customers"}
            manifests (engine/execute-sql eng (sql/manifest-health-sql tref))
            deletes   (engine/execute-sql eng (sql/delete-file-count-sql tref))]
        (is (= 1 (count manifests)))
        (is (contains? (first manifests) :manifest_count))
        (is (= 1 (count deletes)))
        (is (contains? (first deletes) :data_files))
        (is (contains? (first deletes) :delete_files))))))

(deftest ^:integration trino-engine-runs-storage-and-partition-queries
  (if (skip?)
    (println "[skip] trino-engine-runs-storage-and-partition-queries -- fixture unreachable")
    (with-engine [eng]
      (let [tref       {:catalog "iceberg" :schema "demo" :table "customers"}
            current    (engine/execute-sql eng (sql/current-storage-bytes-sql tref))
            referenced (engine/execute-sql eng (sql/all-referenced-bytes-sql tref))
            partitions (engine/execute-sql eng (sql/partition-cost-sql tref 5))]
        (is (= 1 (count current)))
        (is (contains? (first current) :current_bytes))
        (is (= 1 (count referenced)))
        (is (contains? (first referenced) :all_referenced_bytes))
        (is (contains? (first referenced) :snapshot_count))
        (is (sequential? partitions))
        (when (seq partitions)
          (let [r (first partitions)]
            (is (contains? r :partition))
            (is (contains? r :partition_bytes))
            (is (contains? r :partition_records))
            (is (contains? r :partition_files))))))))

(deftest ^:integration trino-engine-runs-distinct-schema-ids
  (if (skip?)
    (println "[skip] trino-engine-runs-distinct-schema-ids -- fixture unreachable")
    (with-engine [eng]
      (let [tref {:catalog "iceberg" :schema "demo" :table "customers"}
            rows (engine/execute-sql eng (sql/distinct-schema-ids-sql tref))]
        (is (sequential? rows))
        (is (every? #(contains? % :schema_id) rows))))))

(deftest ^:integration trino-engine-feeds-health-view
  (if (skip?)
    (println "[skip] trino-engine-feeds-health-view -- fixture unreachable")
    (with-engine [eng]
      (let [tref   {:catalog "iceberg" :schema "demo" :table "customers"}
            view   (views/health-view eng tref)
            health (:health view)]
        (is (= tref (:table-ref view)))
        (is (map? (:metrics view)))
        (is (every? #(contains? (:metrics view) %)
                    [:total-files :small-files :total-bytes :data-files
                     :delete-files :manifest-count :current-bytes
                     :all-referenced-bytes]))
        (is (integer? (:score health)))
        (is (<= 0 (:score health) 100))
        (is (map? (:components health)))
        (is (contains? (:components health) :small-files))
        (is (contains? (:components health) :delete-burden))))))

(deftest ^:integration trino-engine-close-is-idempotent
  (if (skip?)
    (println "[skip] trino-engine-close-is-idempotent -- fixture unreachable")
    (let [eng (trino/engine {:host "localhost" :port 8080 :user "lakeview"})]
      (.close ^Closeable eng)
      (.close ^Closeable eng)
      (is (thrown? clojure.lang.ExceptionInfo
                   (engine/execute-sql eng "SELECT 1"))))))
