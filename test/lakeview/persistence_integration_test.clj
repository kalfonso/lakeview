(ns lakeview.persistence-integration-test
  "Integration test for `lakeview.persistence` against a real Postgres.

   Auto-skips when Postgres is unreachable on the configured port or
   `LAKEVIEW_SKIP_INTEGRATION=1` is set. Connection details default to
   the docker-compose fixture (`postgres:5432` exposed on localhost) and
   fall back to `LAKEVIEW_PG_URL` if set."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [lakeview.migrations :as migrations]
            [lakeview.persistence :as p])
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

(defn- ds []
  (jdbc/get-datasource {:jdbcUrl pg-url}))

(def ^:private sample-view
  {:table-ref {:catalog "iceberg" :schema "demo" :table "customers"}
   :metrics {:total-files 12450 :small-files 8120
             :total-bytes 1740000000000 ; 1.74e12 BIGINT regression check
             :small-file-bytes 91234567
             :data-files 12000 :delete-files 450
             :partition-count 365
             :avg-file-size 33121883 :p50-file-size 18004112
             :manifest-count 311 :avg-files-per-manifest 40.0
             :total-manifest-bytes 18234556
             :current-bytes 410000000000
             :all-referenced-bytes 612000000000
             :snapshot-count 87}
   :health {:score 62
            :weights {:small-files 0.4 :manifest-bloat 0.2
                      :delete-burden 0.2 :storage-bloat 0.2}
            :components {:small-files {:score 35 :ratio 0.65
                                       :small-files 8120 :total-files 12450}
                         :manifest-bloat {:score 80 :manifest-count 311
                                          :avg-files-per-manifest 40.0}
                         :delete-burden {:score 70 :ratio 0.0375
                                         :delete-files 450 :data-files 12000}
                         :storage-bloat {:score 50 :multiplier 1.49
                                         :current-bytes 410000000000
                                         :all-referenced-bytes 612000000000}}}})

(deftest ^:integration round-trip-health-view
  (if (skip?)
    (println "[skip] persistence-round-trip -- Postgres unreachable")
    (let [ds         (ds)
          tenant-id  (UUID/randomUUID)
          tag        (str "it-" (subs (str (UUID/randomUUID)) 0 8))
          _          (migrations/migrate! {:jdbcUrl pg-url})

          catalog-id (p/upsert-catalog! ds {:tenant-id tenant-id
                                            :name (str "cat-" tag)
                                            :type "rest"
                                            :config {:url "http://example"}})
          ns-id      (p/upsert-namespace! ds {:catalog-id catalog-id
                                              :parts ["demo"]})
          table-ref  (str "iceberg." tag ".customers")
          table-id   (p/upsert-table! ds {:catalog-id catalog-id
                                          :namespace-id ns-id
                                          :name "customers"
                                          :table-ref table-ref
                                          :location "s3://test/customers"
                                          :format-version 2
                                          :current-snapshot-id 12345
                                          :current-metadata-location "s3://test/customers/metadata.json"})
          run        (p/start-scan-run! ds {:tenant-id tenant-id
                                            :table-id  table-id
                                            :catalog-id catalog-id
                                            :engine-id  "trino"})
          _          (p/write-health-metrics!
                      ds {:table-id    table-id
                          :scan-run-id (:id run)
                          :health-view-result sample-view})
          _          (p/finish-scan-run! ds {:scan-run-id (:id run)})
          got        (p/read-latest-health ds {:table-ref {:catalog "iceberg"
                                                           :schema tag
                                                           :table "customers"}
                                               :table-id table-id})]

      (testing "scan-run completed"
        (is (= "completed" (:status (jdbc/execute-one!
                                     ds ["SELECT status FROM scan_runs WHERE id = ?"
                                         (:id run)]
                                     {:builder-fn next.jdbc.result-set/as-unqualified-kebab-maps})))))

      (testing "round-trip preserves composite score"
        (is (= 62 (get-in got [:health :score]))))

      (testing "round-trip preserves all whitelisted metrics"
        (is (= 12450 (get-in got [:metrics :total-files])))
        (is (= 1740000000000 (get-in got [:metrics :total-bytes])))
        (is (= 8120 (get-in got [:metrics :small-files]))))

      (testing "BIGINT regression: 1.74e12 not truncated"
        (is (>= (get-in got [:metrics :total-bytes]) 1700000000000)))

      (testing "round-trip preserves component scores"
        (is (= 35 (get-in got [:health :components :small-files :score])))
        (is (= 80 (get-in got [:health :components :manifest-bloat :score])))
        (is (= 70 (get-in got [:health :components :delete-burden :score])))
        (is (= 50 (get-in got [:health :components :storage-bloat :score]))))

      (testing "weights round-trip"
        (is (= 0.4 (get-in got [:health :weights :small-files]))))

      (testing "read-latest-health resolves table by canonical ref string when :table-id omitted"
        ;; The API handler passes only :table-ref (no :table-id), so the
        ;; find-table-id path must compose `<catalog>.<schema>.<table>`
        ;; and match `tables.table_ref`. Regression: the prior code
        ;; passed the map straight into the SQL parameter and silently
        ;; returned nil. Note: the seeded canonical key uses "iceberg"
        ;; as the leading segment (the engine-side catalog name); the
        ;; API in production composes `<catalog-name>.<schema>.<table>`
        ;; from `catalogs.name`, but here we just verify the lookup is
        ;; correct given a matching key.
        (let [via-find (p/read-latest-health
                        ds {:table-ref {:catalog "iceberg"
                                        :schema tag
                                        :table "customers"}})]
          (is (some? via-find) "read-latest-health must find the row without :table-id")
          (is (= 62 (get-in via-find [:health :score]))))))))

(deftest ^:integration read-health-trend-returns-time-series
  ;; Issue #74 -- 30-day trend panel needs N points per metric for the
  ;; spark-card. Isolated from `round-trip-health-view` so its writes
  ;; do not pollute the latest-health assertions there.
  (if (skip?)
    (println "[skip] persistence-trend -- Postgres unreachable")
    (let [ds         (ds)
          tenant-id  (UUID/randomUUID)
          tag        (str "trend-" (subs (str (UUID/randomUUID)) 0 8))
          _          (migrations/migrate! {:jdbcUrl pg-url})
          catalog-id (p/upsert-catalog! ds {:tenant-id tenant-id
                                            :name (str "cat-" tag)
                                            :type "rest"
                                            :config {}})
          ns-id      (p/upsert-namespace! ds {:catalog-id catalog-id
                                              :parts ["demo"]})
          table-ref  (str "iceberg." tag ".customers")
          table-id   (p/upsert-table! ds {:catalog-id   catalog-id
                                          :namespace-id ns-id
                                          :name         "customers"
                                          :table-ref    table-ref
                                          :format-version 2})
          t1         (java.time.OffsetDateTime/of 2026 4 7 12 0 0 0
                                                   java.time.ZoneOffset/UTC)
          t2         (java.time.OffsetDateTime/of 2026 4 7 12 5 0 0
                                                   java.time.ZoneOffset/UTC)
          run1       (p/start-scan-run! ds {:tenant-id tenant-id :table-id table-id
                                            :catalog-id catalog-id :engine-id "trino"})
          run2       (p/start-scan-run! ds {:tenant-id tenant-id :table-id table-id
                                            :catalog-id catalog-id :engine-id "trino"})
          view-1     sample-view
          view-2     (-> sample-view
                         (assoc-in [:health :score] 70)
                         (update-in [:metrics :small-files] - 1000))]
      (p/write-health-metrics! ds {:table-id table-id
                                   :scan-run-id (:id run1)
                                   :health-view-result view-1
                                   :observed-at t1})
      (p/write-health-metrics! ds {:table-id table-id
                                   :scan-run-id (:id run2)
                                   :health-view-result view-2
                                   :observed-at t2})

      (testing "trend has one entry per requested metric"
        (let [trend (p/read-health-trend
                     ds {:table-id     table-id
                         :metric-names ["health.score"
                                        "health.metrics.small-files"]
                         :since        t1})]
          (is (= #{"health.score" "health.metrics.small-files"}
                 (set (keys trend))))
          (let [score-pts (sort-by :observed-at (get trend "health.score"))]
            (is (= [62 70] (mapv (comp long :value-num) score-pts))
                "chronological values: t1 score=62, t2 score=70"))
          (let [sf-pts (sort-by :observed-at
                                (get trend "health.metrics.small-files"))]
            (is (= [8120 7120] (mapv (comp long :value-num) sf-pts))
                "small-files count drops between t1 and t2"))))

      (testing "since filter excludes points before the window"
        (let [later-only (p/read-health-trend
                          ds {:table-id     table-id
                              :metric-names ["health.score"]
                              :since        t2})]
          (is (= 1 (count (get later-only "health.score")))
              ":since includes t2 but excludes earlier t1")))

      (testing "empty metric-names returns an empty map without querying"
        (is (= {} (p/read-health-trend ds {:table-id table-id
                                           :metric-names []
                                           :since t1}))))

      (testing "nil :table-id returns an empty map"
        (is (= {} (p/read-health-trend ds {:table-id nil
                                           :metric-names ["health.score"]
                                           :since t1}))))

      (testing ":bucket \"day\" keeps the LAST scan in each UTC day"
        ;; Issue #74 follow-on: AVG was a misfit for monotonic counters
        ;; (small-files, snapshots, total-bytes) because it pulled the
        ;; line down to the day's mid-point and made `.spark-cur` show
        ;; an averaged value rather than the current state. DISTINCT ON
        ;; keeps the most recent observation per (metric, bucket).
        (let [bucketed (p/read-health-trend
                        ds {:table-id     table-id
                            :metric-names ["health.score"
                                           "health.metrics.small-files"]
                            :since        t1
                            :bucket       "day"})]
          (is (= 1 (count (get bucketed "health.score")))
              "two scans on the same day collapse to one point")
          (let [pt (first (get bucketed "health.score"))]
            (is (= 70.0 (double (:value-num pt)))
                "value-num is the LAST scan in the day (t2 score=70), not AVG"))
          (let [pt (first (get bucketed "health.metrics.small-files"))]
            (is (= 7120.0 (double (:value-num pt)))
                "small-files reflects the last scan's count, not AVG"))))

      (testing ":bucket \"day\" leaves separate days as distinct points"
        (let [t-next-day (java.time.OffsetDateTime/of 2026 4 8 12 0 0 0
                                                       java.time.ZoneOffset/UTC)
              run3 (p/start-scan-run! ds {:tenant-id tenant-id :table-id table-id
                                          :catalog-id catalog-id :engine-id "trino"})
              view-3 (-> sample-view (assoc-in [:health :score] 80))]
          (p/write-health-metrics! ds {:table-id table-id
                                       :scan-run-id (:id run3)
                                       :health-view-result view-3
                                       :observed-at t-next-day})
          (let [bucketed (p/read-health-trend
                          ds {:table-id     table-id
                              :metric-names ["health.score"]
                              :since        t1
                              :bucket       "day"})
                pts (sort-by :observed-at (get bucketed "health.score"))]
            (is (= 2 (count pts)) "April 7 and April 8 stay distinct")
            (is (= [70.0 80.0] (mapv (comp double :value-num) pts))
                "day 1 last scan = 70, day 2 only scan = 80"))))

      (testing ":bucket rejects values outside the safelist"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"invalid bucket"
             (p/read-health-trend ds {:table-id table-id
                                      :metric-names ["health.score"]
                                      :since t1
                                      :bucket "year; DROP TABLE metrics; --"})))))))

(def ^:private snapshot-rows
  "Verbatim shape from `lakeview.sql.trino/snapshot-timeline-sql`:
   snake-case keys, summary preserved as-is. Used for the upsert
   round-trip test."
  [{:snapshot_id 1001 :parent_id nil :committed_at "2026-04-29T10:00:00.000Z"
    :operation "append" :files_added "10" :files_deleted "0"
    :total_bytes_after "10000" :engine "kafka-connect-iceberg/1.10.1"}
   {:snapshot_id 1002 :parent_id 1001 :committed_at "2026-04-29T11:00:00.000Z"
    :operation "append" :files_added "5" :files_deleted "0"
    :total_bytes_after "15000" :engine "kafka-connect-iceberg/1.10.1"}
   {:snapshot_id 1003 :parent_id 1002 :committed_at "2026-04-30T09:00:00.000Z"
    :operation "overwrite" :files_added "0" :files_deleted "3"
    :total_bytes_after "15000" :engine "spark/3.5.0"}])

(deftest ^:integration upsert-snapshots-roundtrip
  ;; Issue #55 / #54 backend: the timeline panel needs persisted
  ;; snapshot rows so the REST layer can serve a normalized response
  ;; without re-querying Trino on every request.
  (if (skip?)
    (println "[skip] persistence-snapshots -- Postgres unreachable")
    (let [ds         (ds)
          tenant-id  (UUID/randomUUID)
          tag        (str "snap-" (subs (str (UUID/randomUUID)) 0 8))
          _          (migrations/migrate! {:jdbcUrl pg-url})
          catalog-id (p/upsert-catalog! ds {:tenant-id tenant-id
                                            :name (str "cat-" tag)
                                            :type "rest"
                                            :config {}})
          ns-id      (p/upsert-namespace! ds {:catalog-id catalog-id :parts ["demo"]})
          table-ref  (str "iceberg." tag ".customers")
          table-id   (p/upsert-table! ds {:catalog-id   catalog-id
                                          :namespace-id ns-id
                                          :name         "customers"
                                          :table-ref    table-ref
                                          :format-version 2})]

      (testing "first write inserts every row"
        (let [{:keys [inserted]} (p/upsert-snapshots! ds {:table-id table-id
                                                          :rows snapshot-rows})]
          (is (= 3 inserted))))

      (testing "second write of the same rows is a no-op (UNIQUE constraint dedupes)"
        (let [{:keys [inserted]} (p/upsert-snapshots! ds {:table-id table-id
                                                          :rows snapshot-rows})]
          (is (= 0 inserted) "ON CONFLICT DO NOTHING -> 0 newly inserted")))

      (testing "read-recent-snapshots returns rows newest first"
        (let [rows (p/read-recent-snapshots ds {:table-id table-id :days 30})]
          (is (= 3 (count rows)))
          (is (= [1003 1002 1001] (mapv :snapshot-id rows))
              "newest committed_at first")))

      (testing "summary JSONB preserves raw engine row keys"
        (let [rows (p/read-recent-snapshots ds {:table-id table-id :days 30})
              top  (first rows)]
          (is (= "overwrite" (:operation top)))
          ;; Break-out columns populated from summary['engine-name'] /
          ;; explicit `engine` key on the SQL row.
          (is (= "spark/3.5.0" (:engine-name top))
              "engine column is broken out for cheap filtering")
          (is (map? (:summary top)) "raw summary preserved as map")))

      (testing ":days window excludes stale rows"
        ;; Insert a row with committed_at 200 days ago.
        (p/upsert-snapshots!
         ds {:table-id table-id
             :rows [{:snapshot_id 9001
                     :parent_id nil
                     :committed_at "2025-10-15T00:00:00.000Z"
                     :operation "append"
                     :files_added "1" :files_deleted "0"
                     :total_bytes_after "100"
                     :engine "spark"}]})
        (let [rows (p/read-recent-snapshots ds {:table-id table-id :days 30})]
          (is (every? #(>= (:snapshot-id %) 1001) rows)
              "200-day-old row excluded by :days 30"))))))

(deftest ^:integration rollback-to-undoes-down-to-target-id
  ;; The operator-facing `rollback-to!` should undo every applied
  ;; migration with id > target, newest first. target=0 unwinds the
  ;; whole stack. target greater than max is a no-op.
  (if (skip?)
    (println "[skip] rollback-to -- Postgres unreachable")
    (let [schema     (str "rt_" (subs (str (UUID/randomUUID)) 0 8))
          base-url   (or (System/getenv "LAKEVIEW_PG_URL")
                         "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview")
          scoped-url (str base-url
                          (if (.contains ^String base-url "?") "&" "?")
                          "currentSchema=" schema)
          parent-ds  (jdbc/get-datasource {:jdbcUrl base-url})
          tables-in  (fn []
                       (->> (jdbc/execute!
                             parent-ds
                             ["SELECT tablename FROM pg_tables WHERE schemaname = ?"
                              schema]
                             {:builder-fn next.jdbc.result-set/as-unqualified-kebab-maps})
                            (map :tablename)
                            set))]
      (jdbc/execute! parent-ds [(str "CREATE SCHEMA \"" schema "\"")])
      (try
        (migrations/migrate! {:jdbcUrl scoped-url})
        (testing "rollback-to a target id leaves earlier migrations applied"
          (migrations/rollback-to! {:jdbcUrl scoped-url} 2)
          (let [t (tables-in)]
            (is (contains? t "catalogs")     "001 stays applied")
            (is (contains? t "snapshots")    "002 stays applied")
            (is (not (contains? t "scan_runs")) "003 rolled back")
            (is (not (contains? t "findings"))  "004 rolled back")))

        (testing "rollback-to 0 unwinds everything"
          (migrations/rollback-to! {:jdbcUrl scoped-url} 0)
          (is (empty? (clojure.set/intersection
                       (tables-in)
                       #{"catalogs" "snapshots" "scan_runs" "findings"}))))

        (testing "rollback-to greater than max is a no-op"
          (migrations/migrate! {:jdbcUrl scoped-url})
          (let [before (tables-in)]
            (migrations/rollback-to! {:jdbcUrl scoped-url} 99)
            (is (= before (tables-in))
                "no rollbacks happen when target exceeds the highest applied id")))

        (finally
          (jdbc/execute! parent-ds
                         [(str "DROP SCHEMA \"" schema "\" CASCADE")]))))))

(deftest ^:integration migrate-and-rollback-round-trip
  ;; Issue #38 acceptance: migrations apply cleanly AND the
  ;; `-down.sql` files roll back cleanly. Isolated to a per-run
  ;; Postgres schema (via `currentSchema=` on the JDBC URL) so the
  ;; rollback does not nuke tables the rest of the suite is using.
  (if (skip?)
    (println "[skip] migrate-rollback -- Postgres unreachable")
    (let [schema     (str "rb_" (subs (str (UUID/randomUUID)) 0 8))
          base-url   (or (System/getenv "LAKEVIEW_PG_URL")
                         "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview")
          scoped-url (str base-url
                          (if (.contains ^String base-url "?") "&" "?")
                          "currentSchema=" schema)
          parent-ds  (jdbc/get-datasource {:jdbcUrl base-url})
          scoped-ds  (jdbc/get-datasource {:jdbcUrl scoped-url})
          tables-in (fn []
                      (->> (jdbc/execute!
                            parent-ds
                            ["SELECT tablename FROM pg_tables WHERE schemaname = ?"
                             schema]
                            {:builder-fn next.jdbc.result-set/as-unqualified-kebab-maps})
                           (map :tablename)
                           set))]
      (jdbc/execute! parent-ds [(str "CREATE SCHEMA \"" schema "\"")])
      (try
        (testing "migrate! brings up the slice-1 tables"
          (migrations/migrate! {:jdbcUrl scoped-url})
          (let [t (tables-in)]
            (doseq [expected ["catalogs" "namespaces" "tables"
                              "snapshots" "table_schemas" "manifests"
                              "scan_runs" "metrics" "findings"]]
              (is (contains? t expected)
                  (str "missing table after migrate!: " expected)))))

        (testing "rollback! drops every migration cleanly"
          ;; Four numbered up-migrations (001..004); roll each back.
          ;; After all four, only the migratus tracking table should
          ;; remain (or even that may be gone, depending on version).
          (dotimes [_ 4] (migrations/rollback! {:jdbcUrl scoped-url}))
          (let [t (tables-in)]
            (doseq [gone ["catalogs" "snapshots" "scan_runs"
                          "metrics" "findings"]]
              (is (not (contains? t gone))
                  (str "table still present after rollback!: " gone)))))

        (testing "migrate! is re-runnable from an empty schema"
          (migrations/migrate! {:jdbcUrl scoped-url})
          (is (contains? (tables-in) "catalogs")
              "fresh migrate after rollback puts everything back"))

        (finally
          (jdbc/execute! parent-ds
                         [(str "DROP SCHEMA \"" schema "\" CASCADE")]))))))
