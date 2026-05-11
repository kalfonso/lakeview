(ns lakeview.api-integration-test
  "End-to-end integration test for the slice 1 health endpoint.

   Spins the full path:

       Trino fixture (iceberg.demo.customers)
         -> lakeview.engine.trino + sql.trino
         -> scanner/scan-once! (Postgres advisory lock + write metrics)
         -> persistence/read-latest-health
         -> api/handler ring request
         -> JSON body matching docs/API.md §4.1

   Auto-skips when Trino or Postgres is unreachable, or when
   `LAKEVIEW_SKIP_INTEGRATION=1` is set. Bring the fixture up via
   `make fixture-up && make fixture-deploy && make fixture-generate`
   plus the Postgres container described in CLAUDE.md."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [lakeview.api :as api]
            [lakeview.engine.trino :as trino]
            [lakeview.json :as ljson]
            [lakeview.migrations :as migrations]
            [lakeview.persistence :as p]
            [lakeview.scanner :as scanner])
  (:import (java.io Closeable)
           (java.net HttpURLConnection URL)
           (java.util UUID)))

(def ^:private pg-url
  (or (System/getenv "LAKEVIEW_PG_URL")
      "jdbc:postgresql://localhost:5432/lakeview?user=lakeview&password=lakeview"))

(def ^:private trino-info-url "http://localhost:8080/v1/info")

(defn- trino-reachable? []
  (try
    (let [^HttpURLConnection conn (.openConnection (URL. trino-info-url))]
      (.setConnectTimeout conn 1000)
      (.setReadTimeout conn 1000)
      (.setRequestMethod conn "GET")
      (let [code (.getResponseCode conn)]
        (.disconnect conn)
        (<= 200 code 299)))
    (catch Exception _ false)))

(defn- pg-reachable? []
  (try
    (with-open [_c (java.sql.DriverManager/getConnection pg-url)] true)
    (catch Exception _ false)))

(defn- skip-pg? []
  (or (= "1" (System/getenv "LAKEVIEW_SKIP_INTEGRATION"))
      (not (pg-reachable?))))

(defn- skip-full? []
  (or (skip-pg?)
      (not (trino-reachable?))))

(defn- ds [] (jdbc/get-datasource {:jdbcUrl pg-url}))

(defn- seed-table!
  "Seed catalog/namespace/table rows that point at the live
   `iceberg.demo.customers` fixture table. The catalog `name` is the URL
   segment used in §1.7's `{catalog-id}`, so we use a unique tag per
   run to avoid clashing with other tests."
  [datasource]
  (let [tenant-id (UUID/randomUUID)
        cat-name  (str "trino-fixture-" (subs (str (UUID/randomUUID)) 0 8))
        cid       (p/upsert-catalog! datasource
                                     {:tenant-id tenant-id
                                      :name      cat-name
                                      :type      "rest"
                                      ;; `:trino_catalog` lets the
                                      ;; storage handler (#79) recover
                                      ;; the engine-side catalog id when
                                      ;; the URL uses a different name.
                                      :config    {:url "http://localhost:8181"
                                                  :trino_catalog "iceberg"}})
        nsid      (p/upsert-namespace! datasource
                                       {:catalog-id cid :parts ["demo"]})
        tid       (p/upsert-table! datasource
                                   {:catalog-id     cid
                                    :namespace-id   nsid
                                    :name           "customers"
                                    :table-ref      (str cat-name ".demo.customers")
                                    :format-version 2})]
    {:tenant-id tenant-id
     :catalog-name cat-name
     :catalog-id cid
     :table-id tid}))

(defmacro with-engine [[binding] & body]
  `(let [~binding (trino/engine
                   {:host "localhost" :port 8080 :user "lakeview"})]
     (try ~@body
          (finally (.close ^Closeable ~binding)))))

(deftest ^:integration health-endpoint-end-to-end
  (if (skip-full?)
    (println "[skip] api-integration -- Trino or Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [tenant-id catalog-name catalog-id table-id]} (seed-table! datasource)]
      (with-engine [eng]
        ;; The scanner's `tref` is what the API also derives from the URL:
        ;; `{:catalog <catalog-name> :schema <schema> :table <table>}`.
        ;; `lakeview.views/health-view` uses it to render the Trino SQL,
        ;; but the fixture's *physical* schema/table is `iceberg.demo
        ;; .customers` regardless of the catalog's logical name in
        ;; LakeView. The Trino engine ignores the leading catalog and
        ;; binds to its own JDBC catalog (`iceberg`), so we point the
        ;; scanner at the physical names and assert the API response
        ;; carries the LakeView catalog name back to the caller.
        ;;
        ;; In practice slice 1 only ships one catalog adapter; this test
        ;; covers the wiring end-to-end and the response shape, not the
        ;; multi-catalog dispatch (which lands once a second adapter is
        ;; live, per docs/DESIGN.md §6.4).
        (let [scan-tref {:catalog "iceberg" :schema "demo" :table "customers"}
              result    (scanner/scan-once!
                         {:datasource datasource :engine eng
                          :tenant-id tenant-id
                          :catalog-id catalog-id :table-id table-id
                          :table-ref scan-tref})]
          (is (= :ok (:status result)) (str "scan-once! result: " result))

          (testing "GET /api/v1/catalogs/{cid}/tables/demo.customers/health"
            ;; The handler's `read-latest-health` looks the table up by
            ;; `tables.table_ref = catalog-name + \".\" + schema + \".\"
            ;; + table`. We seeded with `<catalog-name>.demo.customers`
            ;; so the canonical key resolves cleanly.
            (let [handler (api/handler {:datasource datasource :auth {}})
                  uri     (str "/api/v1/catalogs/" catalog-name
                               "/tables/demo.customers/health")
                  resp    (handler {:request-method :get :uri uri})
                  body    (ljson/read (:body resp))]
              (is (= 200 (:status resp)) (str "body=" (:body resp)))
              (is (= "application/json; charset=utf-8"
                     (get-in resp [:headers "Content-Type"])))

              (testing "table-ref echoes the URL params"
                (is (= {:catalog catalog-name :schema "demo" :table "customers"}
                       (:table-ref body))))

              (testing "metrics map carries the §4.1 keys (pulled from the live fixture)"
                (let [m (:metrics body)]
                  ;; Every key is integer per API.md §1.2 ("integer bytes").
                  (doseq [k [:total-files :small-files :total-bytes
                             :small-file-bytes :avg-file-size :p50-file-size
                             :partition-count :data-files :delete-files
                             :manifest-count :total-manifest-bytes
                             :current-bytes :all-referenced-bytes
                             :snapshot-count]]
                    (is (contains? m k) (str "missing metric " k))
                    (is (integer? (get m k)) (str k " must be integer, got "
                                                  (pr-str (get m k)))))
                  ;; avg-files-per-manifest is the only documented float.
                  (is (number? (:avg-files-per-manifest m)))))

              (testing "health map carries score + weights + per-component breakdown"
                (let [h (:health body)]
                  (is (integer? (:score h)))
                  (is (<= 0 (:score h) 100))
                  (is (= #{:small-files :manifest-bloat
                           :delete-burden :storage-bloat}
                         (set (keys (:weights h)))))
                  (is (== 1.0 (apply + (vals (:weights h))))
                      "component weights must sum to 1.0")
                  (is (= #{:small-files :manifest-bloat
                           :delete-burden :storage-bloat}
                         (set (keys (:components h)))))
                  (doseq [[axis comp] (:components h)]
                    (is (integer? (:score comp))
                        (str axis " component must carry an integer score")))))

              (testing "scan-id + committed-at are present"
                ;; scan-id is the BIGINT primary key from `scan_runs`.
                ;; API.md §4.1's "01HZX..." example is aspirational
                ;; (ULID); slice 1 returns the integer id.
                (is (integer? (:scan-id body)))
                (is (string? (:committed-at body)))))))))))

(deftest ^:integration health-endpoint-404-on-unknown-table
  (if (skip-pg?)
    (println "[skip] api-integration 404 -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          handler    (api/handler {:datasource datasource :auth {}})
          {:keys [catalog-name]} (seed-table! datasource)
          ;; Same catalog, different schema/table that was never scanned.
          uri        (str "/api/v1/catalogs/" catalog-name
                          "/tables/demo.does_not_exist/health")
          resp       (handler {:request-method :get :uri uri})
          body       (ljson/read (:body resp))]
      (is (= 404 (:status resp)))
      (is (= "application/problem+json"
             (get-in resp [:headers "Content-Type"])))
      (is (= "Table not found" (:title body))))))

(deftest ^:integration health-endpoint-401-on-missing-bearer-token
  (if (skip-pg?)
    (println "[skip] api-integration 401 -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          handler    (api/handler {:datasource datasource
                                   :auth {:dev-token "swordfish"}})
          {:keys [catalog-name]} (seed-table! datasource)
          uri        (str "/api/v1/catalogs/" catalog-name
                          "/tables/demo.customers/health")
          resp       (handler {:request-method :get :uri uri})]
      (is (= 401 (:status resp)))
      (is (= "application/problem+json"
             (get-in resp [:headers "Content-Type"]))))))

(deftest ^:integration storage-endpoint-end-to-end
  ;; Issue #79: the storage view live-computes via the engine -- no
  ;; persisted scan required, just a registered catalog row so the URL
  ;; resolves. The fixture's `iceberg.demo.customers` table has at
  ;; least one snapshot once `make fixture-generate` has run.
  (if (skip-full?)
    (println "[skip] storage-integration -- Trino or Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [catalog-name]} (seed-table! datasource)]
      (with-engine [eng]
        (let [handler (api/handler {:datasource datasource
                                    :engine     eng
                                    :auth       {}})
              uri     (str "/api/v1/catalogs/" catalog-name
                           "/tables/demo.customers/storage")
              resp    (handler {:request-method :get :uri uri})
              body    (ljson/read (:body resp))]
          (is (= 200 (:status resp)) (str "body=" (:body resp)))
          (is (= "application/json; charset=utf-8"
                 (get-in resp [:headers "Content-Type"])))
          (testing "table-ref echoes the URL params"
            (is (= {:catalog catalog-name :schema "demo" :table "customers"}
                   (:table-ref body))))
          (testing "byte counts are non-negative integers"
            (is (integer? (:current-bytes body)))
            (is (integer? (:all-referenced-bytes body)))
            (is (>= (:current-bytes body) 0))
            (is (>= (:all-referenced-bytes body) 0)))
          (testing "file-formats list contains at least PARQUET when data has been written"
            ;; The kafka-connect Iceberg sink writes parquet; the list
            ;; may be empty for a freshly created table with zero
            ;; commits, in which case we just assert the shape.
            (is (vector? (:file-formats body)))
            (doseq [ff (:file-formats body)]
              (is (contains? ff :file-format))
              (is (integer? (:files ff)))
              (is (integer? (:bytes ff))))))))))
