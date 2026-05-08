(ns lakeview.system-integration-test
  "Integration test for `lakeview.system/start!` with the bootstrap +
   multi-scanner wiring used by `make ui-up` (issue #67).

   Auto-skips when Postgres is unreachable. Uses a stubbed engine map
   (no Trino dependency) since the focus here is the system's
   composition, not query execution -- end-to-end engine coverage stays
   in `api_integration_test`."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.engine :as engine]
            [lakeview.migrations :as migrations]
            [lakeview.system :as system])
  (:import (java.io Closeable)
           (java.util UUID)))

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

(defrecord StubEngine [closed?]
  engine/QueryEngine
  (engine-id [_] :stub)
  (execute-sql [_ _sql] [])
  Closeable
  (close [_] (reset! closed? true)))

(defn- count-tables [datasource catalog-id]
  (-> (jdbc/execute-one!
       datasource
       ["SELECT COUNT(*) AS n FROM tables
           WHERE catalog_id = ? AND deleted_at IS NULL" catalog-id]
       {:builder-fn rs/as-unqualified-kebab-maps})
      :n))

(deftest ^:integration system-bootstraps-and-starts-scanner-per-table
  (if (skip?)
    (println "[skip] system-bootstrap -- Postgres unreachable")
    (let [_     (migrations/migrate! {:jdbcUrl pg-url})
          ;; injected engine -- system/start! will normally build a
          ;; TrinoEngine but for this test we want to verify the
          ;; scanner-fan-out and bootstrap wiring without a live engine.
          stub  (->StubEngine (atom false))
          cfg   {:db        {:jdbcUrl pg-url}
                 :http      nil
                 :engine    stub
                 :bootstrap {:tenant-id (UUID/randomUUID)
                             :name      (str "sys-" (subs (str (UUID/randomUUID)) 0 8))
                             :type      "rest"
                             :config    {:url "http://iceberg-rest:8181"}
                             :namespace ["demo"]
                             :tables    ["customers" "orders" "shipments"]
                             ;; large interval so loops don't fire mid-test
                             :interval-ms 600000}}
          sys   (system/start! cfg)]
      (try
        (testing "system runs both health and timeline scanners per table (issue #54/#55)"
          ;; Each bootstrapped table gets a health scanner AND a timeline
          ;; scanner; 3 tables -> 6 loops.
          (is (= 6 (count (:scanners sys)))))

        (testing "datasource is open and tables row count matches"
          (let [cid (-> (jdbc/execute-one!
                         (:datasource sys)
                         ["SELECT id FROM catalogs WHERE name = ?
                             AND deleted_at IS NULL"
                          (get-in cfg [:bootstrap :name])]
                         {:builder-fn rs/as-unqualified-kebab-maps})
                        :id)]
            (is (integer? cid))
            (is (= 3 (count-tables (:datasource sys) cid)))))

        (finally
          (system/stop! sys))))))
