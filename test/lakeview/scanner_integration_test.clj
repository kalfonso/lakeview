(ns lakeview.scanner-integration-test
  "Scanner integration test: spins the full path

       scripted CatalogAdapter (Iceberg-SDK shape)
         -> scanner/scan-once! (advisory lock + write metrics)
         -> persistence/read-latest-health

   against a real Postgres. Auto-skips when the fixture is unreachable
   or `LAKEVIEW_SKIP_INTEGRATION=1` is set.

   Issue #90 dropped the QueryEngine path; the scripted catalog
   plays the same role the scripted engine used to play, returning
   canned `compute-table-stats` + `list-snapshots` shapes."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.migrations :as migrations]
            [lakeview.persistence :as p]
            [lakeview.scanner :as scanner]
            [lakeview.test-doubles :as td])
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

(defn- scripted-catalog
  "Build a static catalog double that returns canned `compute-table-stats`
   for `tref` plus canned `list-snapshots` rows the timeline scanner
   consumes. Stand-in for the Iceberg SDK in tests."
  [tref]
  (let [now-ms (System/currentTimeMillis)]
    (td/static-catalog
     {:id            :scripted
      :stats-by-ref  {tref {:metrics {:total-files            12450
                                      :small-files            8120
                                      :total-bytes            412334566677
                                      :small-file-bytes       91234567
                                      :partition-count        365
                                      :avg-file-size          33121883
                                      :p50-file-size          18004112
                                      :data-files             12000
                                      :delete-files           450
                                      :manifest-count         311
                                      :avg-files-per-manifest 40.0
                                      :total-manifest-bytes   18234556
                                      :current-bytes          410000000000
                                      :all-referenced-bytes   612000000000
                                      :snapshot-count         87}
                            :latest-added-bytes 5000000000
                            :partitions   []
                            :file-formats []
                            :snapshots    []}}
      :snapshots-by-ref
      {tref [{:snapshot-id 1002 :parent-id 1001
              :committed-at-ms (- now-ms 3600000)
              :operation "append" :schema-id 1
              :summary {"added-data-files"  "5"
                        "deleted-data-files" "0"
                        "total-files-size"   "15000"
                        "engine-name"        "spark/3.5.0"}
              :current? true}
             {:snapshot-id 1001 :parent-id nil
              :committed-at-ms (- now-ms 7200000)
              :operation "append" :schema-id 0
              :summary {"added-data-files"  "10"
                        "deleted-data-files" "0"
                        "total-files-size"   "10000"
                        "engine-name"        "spark/3.5.0"}
              :current? false}]}})))

(defn- ds [] (jdbc/get-datasource {:jdbcUrl pg-url}))

(defn- seed-table! [datasource tag tenant-id]
  (let [cid (p/upsert-catalog! datasource {:tenant-id tenant-id
                                           :name (str "cat-" tag)
                                           :type "rest"
                                           :config {:uri "http://example"}})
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
          tref       {:catalog "iceberg" :schema tag :table "customers"}
          cat        (scripted-catalog tref)
          result     (scanner/scan-once!
                      {:datasource datasource :catalog cat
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
          tref       {:catalog "iceberg" :schema tag :table "customers"}
          cat        (scripted-catalog tref)
          mk-cfg     (fn [] {:datasource datasource :catalog cat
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

(deftest ^:integration timeline-scan-writes-and-reads-back
  (if (skip?)
    (println "[skip] timeline-scan -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          tenant-id  (UUID/randomUUID)
          tag        (subs (str (UUID/randomUUID)) 0 8)
          {:keys [catalog-id table-id]} (seed-table! datasource tag tenant-id)
          tref       {:catalog "iceberg" :schema tag :table "customers"}
          cat        (scripted-catalog tref)
          cfg        {:datasource datasource :catalog cat
                      :tenant-id tenant-id
                      :catalog-id catalog-id :table-id table-id
                      :table-ref tref
                      :days 30}]
      (testing "first scan persists every row from the catalog adapter"
        (let [r (scanner/timeline-scan-once! cfg)]
          (is (= :ok (:status r)) (str "got " r))
          (is (= 2 (:rows-written r)) "two scripted snapshots inserted")))

      (testing "second scan is idempotent (ON CONFLICT DO NOTHING)"
        (let [r (scanner/timeline-scan-once! cfg)]
          (is (= :ok (:status r)))
          (is (zero? (:rows-written r))
              "re-running the scan does not duplicate snapshot rows")))

      (testing "read-recent-snapshots returns rows newest first"
        (let [rows (p/read-recent-snapshots datasource
                                            {:table-id table-id :days 30})]
          (is (= 2 (count rows)))
          (is (= [1002 1001] (mapv :snapshot-id rows))
              "newest committed_at first")))

      (testing "scan_runs row records the timeline scan kind"
        (let [r (jdbc/execute-one!
                 datasource
                 ["SELECT scan_kind, status FROM scan_runs
                     WHERE table_id = ? AND scan_kind = 'timeline'
                     ORDER BY started_at DESC LIMIT 1" table-id]
                 {:builder-fn rs/as-unqualified-kebab-maps})]
          (is (= "timeline" (:scan-kind r)))
          (is (= "completed" (:status r))))))))
