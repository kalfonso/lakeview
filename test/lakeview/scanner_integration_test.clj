(ns lakeview.scanner-integration-test
  "Scanner integration test: spins the full path

       scripted CatalogAdapter + scripted QueryEngine
         -> scanner/scan-once! (advisory lock + write metrics)
         -> persistence/read-latest-health

   against a real Postgres. Auto-skips when the fixture is unreachable
   or `LAKEVIEW_SKIP_INTEGRATION=1` is set."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.engine :as engine]
            [lakeview.migrations :as migrations]
            [lakeview.persistence :as p]
            [lakeview.scanner :as scanner])
  (:import (java.util UUID)))

(def ^:private pg-url
  (or (System/getenv "LAKEVIEW_PG_URL")
      "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview"))

(defn- pg-reachable? []
  (try
    (with-open [_c (java.sql.DriverManager/getConnection pg-url)] true)
    (catch Exception _ false)))

(defn- skip? []
  (or (= "1" (System/getenv "LAKEVIEW_SKIP_INTEGRATION"))
      (not (pg-reachable?))))

(defrecord ScriptedEngine [id calls]
  engine/QueryEngine
  (engine-id [_] id)
  (execute-sql [_ sql]
    (swap! calls conj sql)
    (cond
      (.contains ^String sql "manifests")
      [{:manifest_count 311 :avg_files_per_manifest 40.0
        :total_manifest_bytes 18234556}]
      (.contains ^String sql "added-files-size")  ; all-referenced-bytes-sql
      [{:all_referenced_bytes 612000000000 :snapshot_count 87}]
      (.contains ^String sql "data_files,") ; delete-file-count-sql
      [{:data_files 12000 :delete_files 450}]
      (.contains ^String sql "current_bytes")
      [{:current_bytes 410000000000}]
      :else                                  ; table-health-sql
      [{:total_files 12450 :small_files 8120
        :total_bytes 412334566677 :small_file_bytes 91234567
        :avg_file_size 33121883 :p50_file_size 18004112
        :partition_count 365}])))

(defn- ds [] (jdbc/get-datasource {:jdbcUrl pg-url}))

(defn- seed-table! [datasource tag tenant-id]
  (let [cid (p/upsert-catalog! datasource {:tenant-id tenant-id
                                           :name (str "cat-" tag)
                                           :type "rest"
                                           :config {:url "http://example"}})
        nsid (p/upsert-namespace! datasource {:catalog-id cid :parts ["demo"]})
        tid  (p/upsert-table! datasource {:catalog-id cid
                                          :namespace-id nsid
                                          :name "customers"
                                          :table-ref (str "iceberg." tag ".customers")
                                          :format-version 2})]
    {:catalog-id cid :namespace-id nsid :table-id tid}))

(deftest ^:integration scan-once-writes-and-reads-back
  (if (skip?)
    (println "[skip] scan-once -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          tenant-id  (UUID/randomUUID)
          tag        (subs (str (UUID/randomUUID)) 0 8)
          {:keys [catalog-id table-id]} (seed-table! datasource tag tenant-id)
          eng        (->ScriptedEngine :scripted (atom []))
          tref       {:catalog "iceberg" :schema tag :table "customers"}
          result     (scanner/scan-once!
                      {:datasource datasource :engine eng
                       :tenant-id tenant-id
                       :catalog-id catalog-id :table-id table-id
                       :table-ref tref})]
      (is (= :ok (:status result)))
      (is (pos? (:rows-written result)))
      (let [back (p/read-latest-health datasource
                                        {:table-ref tref :table-id table-id})]
        (is (= 12450 (get-in back [:metrics :total-files])))
        (is (number? (get-in back [:health :score])))))))

(deftest ^:integration concurrent-scans-respect-advisory-lock
  (if (skip?)
    (println "[skip] concurrent-scans -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          tenant-id  (UUID/randomUUID)
          tag        (subs (str (UUID/randomUUID)) 0 8)
          {:keys [catalog-id table-id]} (seed-table! datasource tag tenant-id)
          eng        (->ScriptedEngine :scripted (atom []))
          tref       {:catalog "iceberg" :schema tag :table "customers"}
          mk-cfg     (fn [] {:datasource datasource :engine eng
                             :tenant-id tenant-id
                             :catalog-id catalog-id :table-id table-id
                             :table-ref tref})]
      (testing "two parallel scans both succeed (no failures)"
        (let [futs    [(future (scanner/scan-once! (mk-cfg)))
                       (future (scanner/scan-once! (mk-cfg)))]
              results (mapv deref futs)
              statuses (set (map :status results))]
          (is (every? #{:ok :skipped} statuses)
              (str "got " statuses " results=" results))))
      (testing "scan returns :skipped when the advisory lock is held externally"
        ;; Hold the (catalog-id, table-id) advisory lock on a side
        ;; connection, then invoke scan-once! -- it MUST return :skipped
        ;; immediately rather than blocking. This actually exercises the
        ;; pg_try_advisory_lock path that the parallel-future test above
        ;; can serialize past.
        (with-open [side-conn (java.sql.DriverManager/getConnection pg-url)]
          (with-open [stmt (.prepareStatement
                            side-conn
                            "SELECT pg_try_advisory_lock(?, ?)")]
            (.setInt stmt 1 (int catalog-id))
            (.setInt stmt 2 (int table-id))
            (with-open [rs (.executeQuery stmt)]
              (.next rs)
              (is (.getBoolean rs 1) "side-conn must own the lock for the assertion to mean anything")))
          (let [start  (System/currentTimeMillis)
                result (deref (future (scanner/scan-once! (mk-cfg)))
                              5000 ::timed-out)
                elapsed (- (System/currentTimeMillis) start)]
            (is (not= ::timed-out result) "scan-once! must not block while lock is held")
            (is (= :skipped (:status result)) (str "expected :skipped, got " result))
            (is (< elapsed 2000) (str "scan-once! took " elapsed "ms; should return promptly")))
          (with-open [stmt (.prepareStatement
                            side-conn
                            "SELECT pg_advisory_unlock(?, ?)")]
            (.setInt stmt 1 (int catalog-id))
            (.setInt stmt 2 (int table-id))
            (.executeQuery stmt)))))))
