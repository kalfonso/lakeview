(ns lakeview.bootstrap-integration-test
  "Integration test for `lakeview.bootstrap/bootstrap!` against real Postgres.

   Auto-skips when Postgres is unreachable or
   `LAKEVIEW_SKIP_INTEGRATION=1` is set."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.bootstrap :as bootstrap]
            [lakeview.migrations :as migrations])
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

(defn- ds [] (jdbc/get-datasource {:jdbcUrl pg-url}))

(defn- count-tables [datasource catalog-id]
  (-> (jdbc/execute-one!
       datasource
       ["SELECT COUNT(*) AS n FROM tables
           WHERE catalog_id = ? AND deleted_at IS NULL" catalog-id]
       {:builder-fn rs/as-unqualified-kebab-maps})
      :n))

(deftest ^:integration bootstrap-registers-catalog-namespace-and-tables
  (if (skip?)
    (println "[skip] bootstrap-integration -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          tenant-id  (UUID/randomUUID)
          cat-name   (str "fixture-" (subs (str (UUID/randomUUID)) 0 8))
          spec       {:tenant-id   tenant-id
                      :name        cat-name
                      :type        "rest"
                      :config      {:uri "http://iceberg-rest:8181"}
                      :namespace   ["demo"]
                      :tables      ["customers" "orders" "shipments"]
                      :interval-ms 30000}
          {:keys [catalog-id namespace-id scanner-targets]}
          (bootstrap/bootstrap! datasource spec)]

      (testing "returns the catalog and namespace ids"
        (is (integer? catalog-id))
        (is (integer? namespace-id)))

      (testing "registers one row per table"
        (is (= 3 (count scanner-targets)))
        (is (= 3 (count-tables datasource catalog-id))))

      (testing "scanner targets carry the lakeview catalog name in the table-ref"
        (let [customers (first (filter #(= "customers" (get-in % [:table-ref :table]))
                                       scanner-targets))]
          (is (= {:catalog cat-name :schema "demo" :table "customers"}
                 (:table-ref customers))
              "post-#90 the catalog adapter handles every read, so the
               table-ref carries the lakeview catalog name directly")
          (is (= tenant-id (:tenant-id customers)))
          (is (= catalog-id (:catalog-id customers)))
          (is (integer? (:table-id customers)))
          (is (= 30000 (:interval-ms customers)))))

      (testing "is idempotent across re-runs"
        (let [{:keys [scanner-targets]} (bootstrap/bootstrap! datasource spec)]
          (is (= 3 (count scanner-targets)))
          (is (= 3 (count-tables datasource catalog-id))))))))

(deftest ^:integration bootstrap-table-ref-uses-lakeview-catalog-name
  (if (skip?)
    (println "[skip] bootstrap-integration table-ref -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          tenant-id  (UUID/randomUUID)
          cat-name   (str "samename-" (subs (str (UUID/randomUUID)) 0 8))
          {:keys [scanner-targets]}
          (bootstrap/bootstrap! datasource
                                {:tenant-id tenant-id
                                 :name      cat-name
                                 :type      "rest"
                                 :config    {}
                                 :namespace ["demo"]
                                 :tables    ["customers"]})]
      (is (= cat-name (get-in (first scanner-targets) [:table-ref :catalog]))
          "the table-ref carries the lakeview catalog name -- post-#90
           the catalog adapter is the only data path"))))
