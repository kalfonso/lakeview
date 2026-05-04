(ns lakeview.audit-integration-test
  "Integration test for `lakeview.audit/record!` against a real Postgres.
   Auto-skips when Postgres is unreachable or `LAKEVIEW_SKIP_INTEGRATION=1`
   is set."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.audit :as audit]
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

(defn- ds [] (jdbc/get-datasource {:jdbcUrl pg-url}))

(deftest ^:integration record-event-round-trip
  (if (skip?)
    (println "[skip] audit-record-round-trip -- Postgres unreachable")
    (let [ds         (ds)
          tenant-id  (UUID/randomUUID)
          tag        (str "audit-it-" (subs (str (UUID/randomUUID)) 0 8))
          _          (migrations/migrate! {:jdbcUrl pg-url})
          catalog-id (p/upsert-catalog! ds {:tenant-id tenant-id
                                            :name (str "cat-" tag)
                                            :type "rest"
                                            :config {:url "http://x"}})
          ns-id      (p/upsert-namespace! ds {:catalog-id catalog-id
                                              :parts ["demo"]})
          table-id   (p/upsert-table! ds {:catalog-id catalog-id
                                          :namespace-id ns-id
                                          :name "customers"
                                          :table-ref (str "iceberg." tag ".customers")
                                          :location "s3://x/customers"
                                          :format-version 2
                                          :current-snapshot-id 1
                                          :current-metadata-location "s3://x/m.json"})
          rid        (str (UUID/randomUUID))
          row-id     (audit/record!
                      ds
                      {:tenant-id   tenant-id
                       :user-id     "deadbeef"
                       :request-id  rid
                       :action      "table.health.read"
                       :method      "GET"
                       :path        (str "/api/v1/catalogs/" tag "/tables/demo.customers/health")
                       :catalog-id  catalog-id
                       :namespace-id ns-id
                       :table-id    table-id
                       :http-status 200
                       :duration-ms 17
                       :remote-addr "10.0.0.5"})
          row        (jdbc/execute-one!
                      ds
                      ["SELECT * FROM audit_events WHERE id = ?" row-id]
                      {:builder-fn rs/as-unqualified-kebab-maps})]
      (is (some? row-id) "record! returns the inserted id")
      (is (= rid (:request-id row)))
      (is (= "table.health.read" (:action row)))
      (is (= 200 (int (:http-status row))))
      (is (= tenant-id (:tenant-id row)))
      (is (= table-id (:table-id row)))
      (is (= "GET" (:method row)))
      (is (= "10.0.0.5" (:remote-addr row)))
      (is (some? (:occurred-at row)) "occurred_at defaulted by COALESCE(?, now())"))))

(deftest ^:integration record-event-rejects-bad-status
  (if (skip?)
    (println "[skip] audit-bad-status -- Postgres unreachable")
    (let [ds (ds)
          _  (migrations/migrate! {:jdbcUrl pg-url})]
      (testing "http_status outside 100-599 is rejected by the CHECK"
        (is (thrown? Exception
              (audit/record!
               ds
               {:request-id (str (UUID/randomUUID))
                :action     "weird"
                :method     "GET"
                :path       "/x"
                :http-status 0})))))))

(deftest ^:integration record-event-rejects-bad-method
  (if (skip?)
    (println "[skip] audit-bad-method -- Postgres unreachable")
    (let [ds (ds)
          _  (migrations/migrate! {:jdbcUrl pg-url})]
      (testing "method outside the allowed set is rejected"
        (is (thrown? Exception
              (audit/record!
               ds
               {:request-id (str (UUID/randomUUID))
                :action     "weird"
                :method     "BOGUS"
                :path       "/x"
                :http-status 200})))))))
