(ns lakeview.timeline-integration-test
  "End-to-end integration test for the slice 2 timeline endpoint
   (issue #54).

   Spins the full path:

       Trino fixture (iceberg.demo.{customers,orders,shipments})
         -> lakeview.engine.trino + sql.trino/snapshot-timeline-sql
         -> scanner/scan-once! (:timeline) (advisory lock + upsert-snapshots!)
         -> persistence/read-recent-snapshots
         -> api/handler ring request
         -> JSON body matching docs/API.md §4.2

   Auto-skips when Trino or Postgres is unreachable, or when
   `LAKEVIEW_SKIP_INTEGRATION=1` is set."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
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
  "Seed catalog/namespace/table rows pointing at the live
   `iceberg.demo.<table>` fixture. Uses a unique catalog-name tag per
   run to keep tests independent."
  [datasource ^String table-name]
  (let [tenant-id (UUID/randomUUID)
        cat-name  (str "trino-tl-" (subs (str (UUID/randomUUID)) 0 8))
        cid       (p/upsert-catalog! datasource
                                     {:tenant-id tenant-id
                                      :name      cat-name
                                      :type      "rest"
                                      :config    {:url "http://localhost:8181"}})
        nsid      (p/upsert-namespace! datasource
                                       {:catalog-id cid :parts ["demo"]})
        tid       (p/upsert-table! datasource
                                   {:catalog-id     cid
                                    :namespace-id   nsid
                                    :name           table-name
                                    :table-ref      (str cat-name ".demo." table-name)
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

(deftest ^:integration timeline-endpoint-end-to-end
  (if (skip-full?)
    (println "[skip] timeline-integration -- Trino or Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [tenant-id catalog-name catalog-id table-id]}
          (seed-table! datasource "customers")]
      (with-engine [eng]
        (let [scan-tref {:catalog "iceberg" :schema "demo" :table "customers"}
              first-scan (scanner/scan-once!
                          {:datasource datasource :engine eng
                           :tenant-id tenant-id
                           :catalog-id catalog-id :table-id table-id
                           :table-ref scan-tref
                           :scan-kind :timeline
                           :timeline-days 30})]
          (is (= :ok (:status first-scan)) (str "scan-once! result: " first-scan))

          (testing "snapshot rows landed for the fixture table"
            (let [n (-> (jdbc/execute-one!
                         datasource
                         ["SELECT COUNT(*) AS c FROM snapshots WHERE table_id = ?"
                          table-id]
                         {:builder-fn rs/as-unqualified-kebab-maps})
                        :c long)]
              (is (pos? n)
                  (str "expected snapshots for table-id " table-id
                       "; fixture-generate may not have seeded it"))))

          (testing "second :timeline scan is idempotent (ON CONFLICT DO NOTHING)"
            (let [count-before (-> (jdbc/execute-one!
                                    datasource
                                    ["SELECT COUNT(*) AS c FROM snapshots WHERE table_id = ?"
                                     table-id]
                                    {:builder-fn rs/as-unqualified-kebab-maps})
                                   :c long)
                  again        (scanner/scan-once!
                                {:datasource datasource :engine eng
                                 :tenant-id tenant-id
                                 :catalog-id catalog-id :table-id table-id
                                 :table-ref scan-tref
                                 :scan-kind :timeline
                                 :timeline-days 30})
                  count-after  (-> (jdbc/execute-one!
                                    datasource
                                    ["SELECT COUNT(*) AS c FROM snapshots WHERE table_id = ?"
                                     table-id]
                                    {:builder-fn rs/as-unqualified-kebab-maps})
                                   :c long)]
              (is (= :ok (:status again)))
              (is (= count-before count-after)
                  "re-running :timeline scan must not duplicate rows")
              (is (zero? (:rows-written again))
                  "re-scan reports 0 inserted rows when nothing is new")))

          (testing "GET /timeline returns the §4.2 JSON shape"
            (let [handler (api/handler {:datasource datasource :auth {}})
                  uri     (str "/api/v1/catalogs/" catalog-name
                               "/tables/demo.customers/timeline")
                  resp    (handler {:request-method :get :uri uri})
                  body    (ljson/read (:body resp))]
              (is (= 200 (:status resp)) (str "body=" (:body resp)))
              (is (= "application/json; charset=utf-8"
                     (get-in resp [:headers "Content-Type"])))

              (testing "table-ref echoes the URL params"
                (is (= {:catalog catalog-name :schema "demo" :table "customers"}
                       (:table-ref body))))

              (testing "days defaults to 30"
                (is (= 30 (:days body))))

              (testing "snapshots array carries the engine-row keys (snake_case)"
                (let [first-snap (first (:snapshots body))]
                  (is (some? first-snap))
                  (is (integer? (:snapshot_id first-snap)))
                  (is (string?  (:committed_at first-snap)))
                  (is (#{"append" "overwrite" "delete" "replace"}
                       (:operation first-snap)))))

              (testing "summary block carries totals/operations/engines/daily/transitions"
                (let [s (:summary body)]
                  (is (set? (set (keys s))))
                  (is (= #{:totals :operations :engines :daily :transitions}
                         (set (keys s))))
                  (is (pos? (-> s :totals :commits))
                      "summary.totals.commits must be > 0 per #54 acceptance")
                  ;; #59 High: regression guard for pgjdbc Timestamp.toString
                  ;; producing unparseable :committed_at strings, which would
                  ;; silently empty :daily and :transitions even with non-zero
                  ;; :totals.
                  (is (pos? (count (:daily s)))
                      "summary.daily must have at least one bucket")
                  (is (every? string? (map :day (:daily s)))
                      "each daily bucket must carry an ISO date")))))

          (testing "?days=14 narrows the window"
            (let [handler (api/handler {:datasource datasource :auth {}})
                  resp    (handler
                           {:request-method :get
                            :uri (str "/api/v1/catalogs/" catalog-name
                                      "/tables/demo.customers/timeline")
                            :query-string "days=14"})
                  body    (ljson/read (:body resp))]
              (is (= 200 (:status resp)))
              (is (= 14 (:days body)))))

          (testing "?days=999 -> 400 problem+json"
            (let [handler (api/handler {:datasource datasource :auth {}})
                  resp    (handler
                           {:request-method :get
                            :uri (str "/api/v1/catalogs/" catalog-name
                                      "/tables/demo.customers/timeline")
                            :query-string "days=999"})]
              (is (= 400 (:status resp)))
              (is (= "application/problem+json"
                     (get-in resp [:headers "Content-Type"]))))))))))

(deftest ^:integration timeline-endpoint-404-on-unknown-table
  (if (skip-pg?)
    (println "[skip] timeline-integration 404 -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          {:keys [catalog-name]} (seed-table! datasource "customers")
          handler    (api/handler {:datasource datasource :auth {}})
          uri        (str "/api/v1/catalogs/" catalog-name
                          "/tables/demo.does_not_exist/timeline")
          resp       (handler {:request-method :get :uri uri})
          body       (ljson/read (:body resp))]
      (is (= 404 (:status resp)))
      (is (= "application/problem+json"
             (get-in resp [:headers "Content-Type"])))
      (is (= "Table not found" (:title body))))))

(deftest ^:integration timeline-endpoint-401-on-missing-bearer-token
  (if (skip-pg?)
    (println "[skip] timeline-integration 401 -- Postgres unreachable")
    (let [datasource (ds)
          _          (migrations/migrate! {:jdbcUrl pg-url})
          handler    (api/handler {:datasource datasource
                                   :auth {:dev-token "swordfish"}})
          {:keys [catalog-name]} (seed-table! datasource "customers")
          uri        (str "/api/v1/catalogs/" catalog-name
                          "/tables/demo.customers/timeline")
          resp       (handler {:request-method :get :uri uri})]
      (is (= 401 (:status resp)))
      (is (= "application/problem+json"
             (get-in resp [:headers "Content-Type"]))))))
