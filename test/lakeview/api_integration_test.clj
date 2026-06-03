(ns lakeview.api-integration-test
  "End-to-end integration test for the slice 1 health + storage
   endpoints. Spins the full path against the live iceberg-rest
   fixture (no Trino post-#90):

       iceberg-rest fixture
         -> lakeview.catalog.rest (Iceberg Java SDK)
         -> scanner/scan-once! (Postgres advisory lock + write metrics)
         -> api/handler ring request
         -> JSON body matching docs/API.md §4.1

   Auto-skips when the REST catalog or Postgres is unreachable, or
   when `LAKEVIEW_SKIP_INTEGRATION=1` is set. Bring the fixture up
   via `make fixture-up && make fixture-deploy && make fixture-generate`."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [lakeview.api :as api]
            [lakeview.catalog.rest :as rest-catalog]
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

(def ^:private rest-url
  (or (System/getenv "LAKEVIEW_REST_FIXTURE_URL")
      "http://localhost:8181"))

(def ^:private s3-endpoint
  (or (System/getenv "LAKEVIEW_S3_ENDPOINT")
      "http://localhost:4566"))

(defn- rest-reachable? []
  (try
    (let [^HttpURLConnection conn (.openConnection (URL. (str rest-url "/v1/config")))]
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
  (or (skip-pg?) (not (rest-reachable?))))

(defn- ds [] (jdbc/get-datasource {:jdbcUrl pg-url}))

(defn- catalog-config []
  {:id                    "iceberg-rest"
   :uri                   rest-url
   :warehouse             "s3://warehouse/"
   :s3-endpoint           s3-endpoint
   :s3-region             "us-east-1"
   :s3-access-key         "test"
   :s3-secret-key         "test"
   :s3-path-style-access? true})

(defn- seed-table!
  "Seed catalog/namespace/table rows that point at the live
   `demo.customers` table on the iceberg-rest fixture."
  [datasource]
  (let [tenant-id (UUID/randomUUID)
        cat-name  (str "rest-fixture-" (subs (str (UUID/randomUUID)) 0 8))
        cid       (p/upsert-catalog! datasource
                                     {:tenant-id tenant-id
                                      :name      cat-name
                                      :type      "rest"
                                      :config    (assoc (catalog-config)
                                                        :id cat-name)})
        nsid      (p/upsert-namespace! datasource
                                       {:catalog-id cid :parts ["demo"]})
        tid       (p/upsert-table! datasource
                                   {:catalog-id     cid
                                    :namespace-id   nsid
                                    :name           "customers"
                                    :table-ref      (str cat-name ".demo.customers")
                                    :format-version 2})]
    {:tenant-id    tenant-id
     :catalog-name cat-name
     :catalog-id   cid
     :table-id     tid}))

(defmacro with-adapter [[binding] & body]
  `(let [~binding (rest-catalog/open (catalog-config))]
     (try ~@body
          (finally (.close ^Closeable ~binding)))))

(deftest ^:integration health-endpoint-end-to-end
  (if (skip-full?)
    (println "[skip] api-integration -- iceberg-rest or Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [tenant-id catalog-name catalog-id table-id]} (seed-table! datasource)]
      (with-adapter [cat]
        (let [scan-tref {:catalog catalog-name :schema "demo" :table "customers"}
              result    (scanner/scan-once!
                         {:datasource datasource :catalog cat
                          :tenant-id tenant-id
                          :catalog-id catalog-id :table-id table-id
                          :table-ref scan-tref})]
          (is (= :ok (:status result)) (str "scan-once! result: " result))

          (testing "GET /api/v1/catalogs/{cid}/tables/demo.customers/health"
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
                  (doseq [k [:total-files :small-files :total-bytes
                             :small-file-bytes :avg-file-size :p50-file-size
                             :partition-count :data-files :delete-files
                             :manifest-count :total-manifest-bytes
                             :current-bytes :all-referenced-bytes
                             :snapshot-count]]
                    (is (contains? m k) (str "missing metric " k))
                    (is (integer? (get m k)) (str k " must be integer, got "
                                                  (pr-str (get m k)))))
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
                (is (integer? (:scan-id body)))
                (is (string? (:committed-at body)))))))))))

(deftest ^:integration health-endpoint-404-on-unknown-table
  (if (skip-pg?)
    (println "[skip] api-integration 404 -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          handler    (api/handler {:datasource datasource :auth {}})
          {:keys [catalog-name]} (seed-table! datasource)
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

(deftest ^:integration partitions-endpoint-end-to-end
  ;; Issue #104: the Partitions tab walks data files through the same
  ;; adapter the storage view uses. Same fixture seeding -- once
  ;; `make fixture-generate` has run, `demo.customers` has at least
  ;; one partition; the endpoint must return the contract the UI
  ;; tab consumes (sorted list + totals + limit echo).
  (if (skip-full?)
    (println "[skip] partitions-integration -- iceberg-rest or Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [catalog-name]} (seed-table! datasource)
          handler (api/handler {:datasource datasource :auth {}})
          call    (fn [qs]
                    (let [uri (str "/api/v1/catalogs/" catalog-name
                                   "/tables/demo.customers/partitions")]
                      (handler (cond-> {:request-method :get :uri uri}
                                 qs (assoc :query-string qs)))))
          resp    (call nil)
          body    (ljson/read (:body resp))]
      (is (= 200 (:status resp)) (str "body=" (:body resp)))
      (is (= "application/json; charset=utf-8"
             (get-in resp [:headers "Content-Type"])))
      (testing "default response carries the totals + 10-row cap"
        (is (= {:catalog catalog-name :schema "demo" :table "customers"}
               (:table-ref body)))
        (is (integer? (:partition-count body)))
        (is (integer? (:filtered-count body)))
        (is (= 10 (:limit body)))
        (is (= "" (:search body)))
        (is (vector? (:partitions body)))
        (is (<= (count (:partitions body)) 10)))
      (testing "row shape: partition + files + records + bytes"
        (doseq [p (:partitions body)]
          (is (contains? p :partition))
          (is (integer? (:files p)))
          (is (integer? (:bytes p)))
          (is (integer? (:records p)))))
      (testing "?limit=2 caps the response"
        (let [body2 (ljson/read (:body (call "limit=2")))]
          (is (= 2 (:limit body2)))
          (is (<= (count (:partitions body2)) 2)))))))

(deftest ^:integration storage-endpoint-end-to-end
  ;; Issue #79: the storage view live-computes. Post-#90 it goes
  ;; through the catalog adapter (Iceberg SDK) rather than a query
  ;; engine. The fixture's `demo.customers` table has at least one
  ;; snapshot once `make fixture-generate` has run.
  (if (skip-full?)
    (println "[skip] storage-integration -- iceberg-rest or Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [catalog-name]} (seed-table! datasource)
          handler (api/handler {:datasource datasource :auth {}})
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
      (testing "file-formats list shape"
        (is (vector? (:file-formats body)))
        (doseq [ff (:file-formats body)]
          (is (contains? ff :file-format))
          (is (integer? (:files ff)))
          (is (integer? (:bytes ff))))))))
