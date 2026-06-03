(ns lakeview.api-test
  "Pure unit tests for `lakeview.api`. The router can be built and
   exercised without any Postgres connection -- the handler is closed
   over a datasource ref that we replace with a stub that returns
   canned rows."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.api :as api]
            [lakeview.catalog :as catalog]
            [lakeview.json :as ljson]
            [lakeview.test-doubles :as td]))

(defrecord StubDatasource [responses calls]
  ;; The api handlers call `next.jdbc/execute-one!` and `execute!` with
  ;; a vector of [sql & args]. We dispatch on a substring of the sql so
  ;; the test fixture can route catalog lookups vs metric reads.
  Object
  (toString [_] "stub-ds"))

(defn- stub-ds
  "Build a StubDatasource that responds based on substrings in the SQL."
  ([responses-by-needle]
   (->StubDatasource responses-by-needle (atom []))))

;; The handlers reach into `next.jdbc` directly. Rather than try to fake
;; out a JDBC driver, we redef the two methods we use against a
;; non-DataSource value (a StubDatasource record) at test time.

(defn- match-needle [responses sql]
  (some (fn [[needle resp]]
          (when (re-find needle sql) resp))
        responses))

(defn- with-stub
  "Run `body-fn` with `next.jdbc/execute!` and `execute-one!` redirected
   to read from the stub-datasource's response map."
  [stub body-fn]
  (with-redefs [next.jdbc/execute-one!
                (fn [ds sql-vec & _]
                  (when (instance? StubDatasource ds)
                    (swap! (:calls ds) conj sql-vec)
                    (let [resp (match-needle (:responses ds)
                                             (first sql-vec))]
                      (if (fn? resp) (resp sql-vec) resp))))
                next.jdbc/execute!
                (fn [ds sql-vec & _]
                  (when (instance? StubDatasource ds)
                    (swap! (:calls ds) conj sql-vec)
                    (let [resp (match-needle (:responses ds)
                                             (first sql-vec))]
                      (if (fn? resp) (resp sql-vec) resp))))]
    (body-fn)))

(deftest ^:unit healthz-handler
  (let [h (api/handler {:datasource (stub-ds {}) :auth {}})
        r (h {:request-method :get :uri "/healthz"})]
    (is (= 200 (:status r)))
    (is (= {:status "ok"} (ljson/read (:body r))))))

(deftest ^:unit unknown-path-returns-problem-json
  (let [h (api/handler {:datasource (stub-ds {}) :auth {}})
        r (h {:request-method :get :uri "/api/v1/no-such"})]
    (is (= 404 (:status r)))
    (is (= "application/problem+json" (get-in r [:headers "Content-Type"])))))

(deftest ^:unit health-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/health"})]
          (is (= 404 (:status r)))
          (let [body (ljson/read (:body r))]
            (is (= "Catalog not found" (:title body)))))))))

(deftest ^:unit bearer-token-required-when-configured
  (let [stub (stub-ds {})
        h    (api/handler {:datasource stub :auth {:dev-token "swordfish"}})]
    (with-stub stub
      (fn []
        (testing "missing token -> 401"
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/x/tables/demo.customers/health"
                      :headers {}})]
            (is (= 401 (:status r)))))

        (testing "wrong token -> 401"
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/x/tables/demo.customers/health"
                      :headers {"authorization" "Bearer wrong"}})]
            (is (= 401 (:status r)))))))))

(deftest ^:unit bearer-token-gates-catalog-list
  ;; Regression for issue #46 (High): /api/v1/catalogs was previously
  ;; reachable without a token even when LAKEVIEW_DEV_TOKEN was set.
  (let [stub (stub-ds {#"FROM catalogs" []})
        h    (api/handler {:datasource stub :auth {:dev-token "swordfish"}})]
    (with-stub stub
      (fn []
        (testing "missing token on /api/v1/catalogs -> 401"
          (let [r (h {:request-method :get :uri "/api/v1/catalogs"
                      :headers {}})]
            (is (= 401 (:status r)))))

        (testing "wrong token on /api/v1/catalogs -> 401"
          (let [r (h {:request-method :get :uri "/api/v1/catalogs"
                      :headers {"authorization" "Bearer wrong"}})]
            (is (= 401 (:status r)))))

        (testing "correct token on /api/v1/catalogs -> 200"
          (let [r (h {:request-method :get :uri "/api/v1/catalogs"
                      :headers {"authorization" "Bearer swordfish"}})]
            (is (= 200 (:status r)))))))))

(deftest ^:unit bearer-token-uses-constant-time-compare
  ;; Regression for issue #46 (High): the prior `not=` short-circuited
  ;; on the first byte mismatch, leaking timing info. We don't assert
  ;; on wall-clock here -- instead, sanity-check that mismatched-length
  ;; tokens still produce a proper 401 (the length pre-check is the
  ;; cheapest reachable code path and must not throw).
  (let [stub (stub-ds {})
        h    (api/handler {:datasource stub :auth {:dev-token "swordfish"}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get :uri "/api/v1/catalogs"
                    :headers {"authorization" "Bearer x"}})]
          (is (= 401 (:status r))))
        (let [r (h {:request-method :get :uri "/api/v1/catalogs"
                    :headers {"authorization"
                              "Bearer swordfishswordfishswordfish"}})]
          (is (= 401 (:status r))))))))

(deftest ^:unit bearer-token-skipped-when-not-configured
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/x/tables/demo.customers/health"
                    :headers {}})]
          (is (= 404 (:status r)) "no token but reaches handler -> 404"))))))

(deftest ^:unit list-catalogs-empty
  (let [stub (stub-ds {#"FROM catalogs" []})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get :uri "/api/v1/catalogs"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)))
          (is (= [] (:items body)))
          (is (nil? (:next-cursor body))))))))

(deftest ^:unit trend-endpoint-returns-four-series-from-persistence
  ;; Issue #74: 30-day trend panel feeds off the metrics time-series.
  ;; Post-#94 the composite `health.score` line is gone; the trend now
  ;; tracks the underlying scalars (small-files / total-files /
  ;; snapshots / total-bytes).
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        t1   (java.time.OffsetDateTime/of 2026 4 7 12 0 0 0
                                           java.time.ZoneOffset/UTC)
        t2   (java.time.OffsetDateTime/of 2026 4 7 12 5 0 0
                                           java.time.ZoneOffset/UTC)
        stub (stub-ds {#"FROM catalogs"      catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM metrics"
                       [{:metric-name "health.metrics.small-files"
                         :observed-at t1 :value-num 8120.0}
                        {:metric-name "health.metrics.small-files"
                         :observed-at t2 :value-num 7120.0}
                        {:metric-name "health.metrics.total-files"
                         :observed-at t1 :value-num 12450.0}
                        {:metric-name "health.metrics.total-files"
                         :observed-at t2 :value-num 12455.0}
                        {:metric-name "health.metrics.snapshot-count"
                         :observed-at t1 :value-num 3.0}
                        {:metric-name "health.metrics.snapshot-count"
                         :observed-at t2 :value-num 5.0}
                        {:metric-name "health.metrics.total-bytes"
                         :observed-at t1 :value-num 1.0e9}
                        {:metric-name "health.metrics.total-bytes"
                         :observed-at t2 :value-num 1.5e9}]})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/trend"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (testing "table-ref + days echoed"
            (is (= {:catalog "iceberg-rest" :schema "demo" :table "customers"}
                   (:table-ref body)))
            (is (= 30 (:days body)) "default window is 30 days"))
          (testing "four scalar series in the documented order (no composite score)"
            (is (= ["health.metrics.small-files"
                    "health.metrics.total-files"
                    "health.metrics.snapshot-count"
                    "health.metrics.total-bytes"]
                   (mapv :name (:series body)))))
          (testing "human label per series"
            (is (= ["Small files" "Total files" "Snapshots" "Total bytes"]
                   (mapv :label (:series body)))))
          (testing "points are {t v} pairs in chronological order"
            (let [smalls (first (:series body))]
              (is (= 2 (count (:points smalls))))
              (is (every? #(contains? % :t) (:points smalls)))
              (is (every? #(contains? % :v) (:points smalls)))
              (is (= [8120 7120] (mapv (comp long :v) (:points smalls)))))))))))

(deftest ^:unit trend-endpoint-respects-days-query-param
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        stub (stub-ds {#"FROM catalogs"      catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM metrics"       []})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (testing "?days=7 narrows the window"
          (let [r (h {:request-method :get
                      :uri          "/api/v1/catalogs/iceberg-rest/tables/demo.customers/trend"
                      :query-string "days=7"})
                body (ljson/read (:body r))]
            (is (= 7 (:days body)))))
        (testing "?days=400 clamps to 365 (matches /timeline contract)"
          (let [r (h {:request-method :get
                      :uri          "/api/v1/catalogs/iceberg-rest/tables/demo.customers/trend"
                      :query-string "days=400"})
                body (ljson/read (:body r))]
            (is (= 365 (:days body)))))
        (testing "?days=0 falls back to default"
          (let [r (h {:request-method :get
                      :uri          "/api/v1/catalogs/iceberg-rest/tables/demo.customers/trend"
                      :query-string "days=0"})
                body (ljson/read (:body r))]
            (is (= 30 (:days body)))))))))

(deftest ^:unit trend-endpoint-picks-bucket-from-window
  ;; Issue #74 follow-on: the spark-card visual fell apart with raw
  ;; per-tick points. The bucket the server hands back must scale with
  ;; the window so the rendered density stays in the 24-100 point band.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        stub (stub-ds {#"FROM catalogs"      catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM metrics"       []})
        h    (api/handler {:datasource stub :auth {}})
        bucket-for (fn [days-q]
                     (-> (h {:request-method :get
                             :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/trend"
                             :query-string (str "days=" days-q)})
                         :body
                         ljson/read
                         :bucket))]
    (with-stub stub
      (fn []
        (testing "<= 2 days uses hour buckets (~24-48 points)"
          (is (= "hour" (bucket-for 1)))
          (is (= "hour" (bucket-for 2))))
        (testing "3-90 days uses day buckets (~3-90 points)"
          (is (= "day" (bucket-for 3)))
          (is (= "day" (bucket-for 30)))
          (is (= "day" (bucket-for 90))))
        (testing "> 90 days uses week buckets (~13-52 points)"
          (is (= "week" (bucket-for 91)))
          (is (= "week" (bucket-for 365))))))))

(deftest ^:unit timeline-endpoint-shape
  ;; docs/API.md §4.2 ground truth. The handler resolves the catalog,
  ;; reads persisted snapshots, projects each row back to the engine's
  ;; snake_case shape under :snapshots, and runs `timeline/analyze`
  ;; for the kebab-case :summary block.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        committed   (java.time.OffsetDateTime/of
                     2026 4 29 22 0 0 0 java.time.ZoneOffset/UTC)
        snapshot-row {:snapshot-id        1001
                      :parent-snapshot-id nil
                      :committed-at       committed
                      :operation          "append"
                      :schema-id          2
                      :engine-name        "spark/3.5.0"
                      :summary            {:files_added "14"
                                           :files_deleted "0"
                                           :total_bytes_after "412334566677"}}
        stub (stub-ds {#"FROM catalogs"      catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM snapshots"     [snapshot-row]})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/timeline"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (is (= {:catalog "iceberg-rest" :schema "demo" :table "customers"}
                 (:table-ref body)))
          (is (= 30 (:days body)) "default window is 30 days")
          (testing "snapshot rows preserve the engine's snake_case shape"
            (let [s (first (:snapshots body))]
              (is (= 1001 (:snapshot_id s)))
              (is (= "append" (:operation s)))
              (is (= "14" (:files_added s)))
              (is (= "spark/3.5.0" (:engine s)))))
          (testing "summary block carries the analyze output"
            (let [summary (:summary body)]
              (is (= 1 (get-in summary [:totals :commits])))
              (is (= 14 (get-in summary [:totals :files-added])))
              (is (contains? (:operations summary) :append)
                  "operations is keyed by op string"))))))))

(deftest ^:unit timeline-endpoint-respects-days
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        stub (stub-ds {#"FROM catalogs"      catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM snapshots"     []})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (testing "?days=7 narrows the window"
          (let [r (h {:request-method :get
                      :uri          "/api/v1/catalogs/iceberg-rest/tables/demo.customers/timeline"
                      :query-string "days=7"})
                body (ljson/read (:body r))]
            (is (= 7 (:days body)))
            (is (= [] (:snapshots body)) "no rows -> empty snapshot list")))
        (testing "?days=400 clamps to 365"
          (let [r (h {:request-method :get
                      :uri          "/api/v1/catalogs/iceberg-rest/tables/demo.customers/timeline"
                      :query-string "days=400"})
                body (ljson/read (:body r))]
            (is (= 365 (:days body)))))))))

(deftest ^:unit timeline-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/timeline"})]
          (is (= 404 (:status r))))))))

(deftest ^:unit trend-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/trend"})]
          (is (= 404 (:status r)))
          (is (= "application/problem+json"
                 (get-in r [:headers "Content-Type"]))))))))

;; ----- Storage tab (#79) -----------------------------------------------

(def ^:private demo-customers-tref
  {:catalog "iceberg-rest" :schema "demo" :table "customers"})

(defn- closeable-static-catalog
  "Build a Closeable wrapper around a static-catalog double so the
   handlers' `(.close adapter)` works."
  [{:keys [schema-payload schema-json schemas snapshots current-snap stats
           metadata orphans]}]
  (let [inner (td/static-catalog
               {:id                 "iceberg-rest"
                :schema-by-ref      {demo-customers-tref schema-payload}
                :schema-json-by-ref {demo-customers-tref schema-json}
                :schemas-by-ref     {demo-customers-tref (or schemas [])}
                :snapshots-by-ref   {demo-customers-tref (or snapshots [])}
                :snapshot-by-ref    {demo-customers-tref current-snap}
                :stats-by-ref       {demo-customers-tref stats}
                :metadata-by-ref    {demo-customers-tref metadata}
                :orphans-by-ref     {demo-customers-tref orphans}})]
    (reify
      catalog/CatalogAdapter
      (catalog-id [_] (catalog/catalog-id inner))
      (list-namespaces [_] (catalog/list-namespaces inner))
      (list-tables [_ ns] (catalog/list-tables inner ns))
      (current-snapshot [_ tref] (catalog/current-snapshot inner tref))
      (load-table-metadata [_ tref] (catalog/load-table-metadata inner tref))
      (load-table-schema [_ tref] (catalog/load-table-schema inner tref))
      (load-table-schema-json [_ tref] (catalog/load-table-schema-json inner tref))
      (list-schemas [_ tref] (catalog/list-schemas inner tref))
      (list-snapshots [_ tref] (catalog/list-snapshots inner tref))
      (compute-table-stats [_ tref opts] (catalog/compute-table-stats inner tref opts))
      (detect-orphan-files [_ tref opts] (catalog/detect-orphan-files inner tref opts))
      java.io.Closeable
      (close [_] nil))))

(deftest ^:unit trend-endpoint-floors-since-at-earliest-iceberg-snapshot
  ;; A fully-qualified table name can be dropped and recreated under the
  ;; same fqn; `tables.id` stays the same and old metric rows persist
  ;; alongside new ones. The trend chart must only show the live table's
  ;; own history -- hovering should never report a value that the
  ;; iceberg metadata never actually held. The fix gates the metric
  ;; `:since` floor at the earliest live snapshot's committed-at-ms.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        adapter (closeable-static-catalog
                 {:snapshots [{:snapshot-id     1
                               :parent-id       nil
                               :committed-at-ms 1778000000000   ; ~2026-05-15
                               :operation       "append"
                               :summary         {}
                               :schema-id       1
                               :current?        true}]
                  :current-snap {:snapshot-id 1 :sequence-number 1
                                 :committed-at-ms 1778000000000
                                 :schema-id 1}})
        captured (atom nil)
        stub (stub-ds {#"FROM catalogs"               catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM metrics"                (fn [sql-vec]
                                                       (reset! captured sql-vec)
                                                       [])})
        h    (api/handler {:datasource     stub
                           :auth           {}
                           :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/trend"})]
          (is (= 200 (:status r)))
          ;; metrics SQL vector is [sql table-id since metric-name ...];
          ;; `since` lives at index 2.
          (let [sql-vec @captured
                since   (nth sql-vec 2)
                snap-ts (-> (java.time.Instant/ofEpochMilli 1778000000000)
                            (.atOffset java.time.ZoneOffset/UTC))]
            (is (some? since) "metrics query must bind a since-floor")
            (is (not (.isBefore ^java.time.OffsetDateTime since snap-ts))
                (str "since must be >= earliest iceberg snapshot "
                     snap-ts " instead of " since))))))))

(deftest ^:unit schema-history-endpoint-shape
  ;; Issue #97. /schema/history must return the wire shape the new UI
  ;; tab consumes: a list of schemas (newest first) and a flat list of
  ;; per-transition diff rows. Two schemas: a base + one with a single
  ;; added column. The endpoint should report one `add` change for
  ;; the new schema.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        s0 {:schema-id 0
            :fields [{:id 1 :name "a" :type "int"
                      :required? false :doc ""}]}
        s1 {:schema-id 1
            :fields [{:id 1 :name "a" :type "int"
                      :required? false :doc ""}
                     {:id 2 :name "b" :type "string"
                      :required? false :doc ""}]}
        adapter (closeable-static-catalog
                 {:schemas   [s0 s1]
                  :snapshots [{:snapshot-id 100 :committed-at-ms 1000
                               :schema-id   0   :summary {}}
                              {:snapshot-id 101 :committed-at-ms 2000
                               :schema-id   1   :summary {}}]})
        stub (stub-ds {#"FROM catalogs" catalog-row})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/schema/history"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (testing "table-ref + totals"
            (is (= {:catalog "iceberg-rest" :schema "demo" :table "customers"}
                   (:table-ref body)))
            (is (= 2 (get-in body [:totals :schema-count]))))
          (testing "schemas listed newest first"
            (let [ids (mapv :schema-id (:schemas body))]
              (is (= [1 0] ids))))
          (testing "changes include initial-schema adds + the transition add"
            (let [chgs   (:changes body)
                  adds   (filter #(= "add" (:kind %)) chgs)
                  add-b  (first (filter #(= "b" (:field %)) adds))
                  add-a  (first (filter #(= "a" (:field %)) adds))]
              ;; Two adds: `a` at schema 0 (creation), `b` at schema 1.
              (is (= 2 (count adds)))
              (is (= 2 (get-in body [:totals :change-count]) (count chgs)))
              (is (some? add-a) "creation row for `a` at schema 0")
              (is (= 0 (:schema-id add-a)))
              (is (= 1 (:column-id add-a)))
              (is (some? add-b) "transition row for `b` at schema 1")
              (is (= 1 (:schema-id add-b)))
              (is (= 2 (:column-id add-b)))
              (is (string? (:committed-at add-b))
                  "committed-at must be the ISO string of the schema's earliest snapshot"))))))))

(deftest ^:unit schema-history-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/schema/history"})]
          (is (= 404 (:status r))))))))

;; ----- Partitions tab (#104) ------------------------------------------

(def ^:private partitions-stats
  {:metrics    {}
   :partitions (vec
                (for [i (range 1 16)]
                  {:partition (str "event_date=2026-05-" (format "%02d" i))
                   :files     i
                   :bytes     (* i 1000)
                   :records   (* i 100)}))})

(deftest ^:unit partitions-endpoint-shape
  ;; Issue #104. /partitions returns the partition list sorted by
  ;; key desc with the totals the UI header consumes.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        adapter     (closeable-static-catalog {:stats partitions-stats})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/partitions"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (is (= demo-customers-tref (:table-ref body)))
          (testing "totals + default limit echoed for the UI header"
            (is (= 15 (:partition-count body)))
            (is (= 15 (:filtered-count body)))
            (is (= 10 (:limit body)))
            (is (= "" (:search body))))
          (testing "default limit caps at 10 and sort is partition key desc"
            (is (= 10 (count (:partitions body))))
            (is (= "event_date=2026-05-15"
                   (-> body :partitions first :partition)))))))))

(deftest ^:unit partitions-endpoint-respects-limit-and-search
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        adapter     (closeable-static-catalog {:stats partitions-stats})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_] adapter)})
        call (fn [qs]
               (let [r (h {:request-method :get
                           :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/partitions"
                           :query-string qs})]
                 (ljson/read (:body r))))]
    (with-stub stub
      (fn []
        (testing "?limit=3 caps the list"
          (let [body (call "limit=3")]
            (is (= 3 (count (:partitions body))))
            (is (= 3 (:limit body)))))
        (testing "?limit=0 falls back to default 10"
          (let [body (call "limit=0")]
            (is (= 10 (:limit body)))))
        (testing "?limit=10000 clamps to 500"
          (let [body (call "limit=10000")]
            (is (= 500 (:limit body)))))
        (testing "?search=2026-05-1 narrows then ?limit caps"
          ;; Substring "2026-05-1" hits the six dates 10..15 (`05-01`
          ;; renders as `2026-05-01`, not `2026-05-1`).
          (let [body (call "limit=4&search=2026-05-1")]
            (is (= 6 (:filtered-count body)))
            (is (= 4 (count (:partitions body))))
            (is (= "2026-05-1" (:search body)))))))))

(deftest ^:unit partitions-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] nil)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/partitions"})]
          (is (= 404 (:status r))))))))

(deftest ^:unit partitions-endpoint-502-when-adapter-fails
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        h           (api/handler
                     {:datasource stub :auth {}
                      :catalog-opener (fn [_] (throw (ex-info "boom" {})))})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/partitions"})]
          (is (= 502 (:status r))))))))

(deftest ^:unit info-endpoint-shape
  ;; Issue #100. /info bundles the iceberg metadata pointer (uuid,
  ;; format-version, location, sort-order, current snapshot id) with
  ;; the orphan-files rollup. Catalog type comes from the catalogs
  ;; row, not from iceberg.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        metadata    {:uuid               "f4d2-8b3a-...-deadbeef"
                     :location           "s3://bucket/wh/demo.db/customers"
                     :metadata-location  "s3://bucket/wh/demo.db/customers/metadata/v3.metadata.json"
                     :format-version     2
                     :schema-id          1
                     :partition-spec-id  0
                     :sort-order-id      0
                     :sort-order         "unsorted"
                     :current-snapshot-id "8827491023"}
        orphans     {:supported?      true
                     :total-files     2
                     :total-bytes     20480
                     :older-than-days 3
                     :older-than-ms   1
                     :location        "s3://bucket/wh/demo.db/customers"
                     :partitions      [{:partition "event_date=2026-05-21"
                                        :files     2 :bytes 20480}]
                     :files           [{:path "s3://bucket/wh/demo.db/customers/data/event_date=2026-05-21/orphan-1.parquet"
                                        :bytes 10240
                                        :partition "event_date=2026-05-21"
                                        :created-at-ms 1}
                                       {:path "s3://bucket/wh/demo.db/customers/data/event_date=2026-05-21/orphan-2.parquet"
                                        :bytes 10240
                                        :partition "event_date=2026-05-21"
                                        :created-at-ms 1}]
                     :notes           []}
        adapter     (closeable-static-catalog {:metadata metadata
                                               :orphans  orphans})
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/info"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (testing "table-ref echoed"
            (is (= {:catalog "iceberg-rest" :schema "demo" :table "customers"}
                   (:table-ref body))))
          (testing "metadata pane fields"
            (let [m (:metadata body)]
              (is (= "f4d2-8b3a-...-deadbeef" (:uuid m)))
              (is (= 2 (:format-version m)))
              (is (= "s3://bucket/wh/demo.db/customers" (:location m)))
              (is (= "unsorted" (:sort-order m)))
              (is (= "8827491023" (:current-snapshot-id m)))
              (is (= "rest" (:catalog-type m))
                  "catalog type is sourced from the catalogs row, not iceberg")))
          (testing "orphans pane fields"
            (let [o (:orphans body)]
              (is (true? (:supported? o)))
              (is (= 2 (:total-files o)))
              (is (= 20480 (:total-bytes o)))
              (is (= 1 (count (:partitions o))))
              (is (= "event_date=2026-05-21"
                     (-> o :partitions first :partition))))))))))

(deftest ^:unit info-endpoint-respects-older-than-days
  ;; Query-string override should propagate to detect-orphan-files. We
  ;; capture the opts the adapter receives by reifying directly here
  ;; (the static catalog discards opts).
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "glue"}
        captured (atom nil)
        adapter (reify
                  catalog/CatalogAdapter
                  (catalog-id [_] "iceberg-rest")
                  (list-namespaces [_] [])
                  (list-tables [_ _ns] [])
                  (current-snapshot [_ _t] nil)
                  (load-table-metadata [_ _t]
                    {:uuid "u" :format-version 2 :location "s3://x"
                     :sort-order "unsorted"})
                  (load-table-schema [_ _t] nil)
                  (load-table-schema-json [_ _t] nil)
                  (list-schemas [_ _t] [])
                  (list-snapshots [_ _t] [])
                  (compute-table-stats [_ _t _o] nil)
                  (detect-orphan-files [_ _t opts]
                    (reset! captured opts)
                    {:supported? true :total-files 0 :total-bytes 0
                     :older-than-days (:older-than-days opts)
                     :location "s3://x" :partitions [] :files [] :notes []})
                  java.io.Closeable
                  (close [_] nil))
        stub (stub-ds {#"FROM catalogs" catalog-row})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (testing "?older-than-days=0 overrides default"
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/info"
                      :query-string "older-than-days=0"})]
            (is (= 200 (:status r)))
            (is (= 0 (:older-than-days @captured)))))
        (testing "default is 3 when not specified"
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/info"})]
            (is (= 200 (:status r)))
            (is (= 3 (:older-than-days @captured)))))))))

(deftest ^:unit info-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/info"})]
          (is (= 404 (:status r))))))))

(def ^:private storage-stats
  {:metrics            {:current-bytes        410000000000
                        :all-referenced-bytes 612000000000
                        :snapshot-count       87}
   :latest-added-bytes 5000000000
   :partitions         [{:partition "day=2026-04-29" :files 312
                         :bytes 14000000000 :records 90123456}
                        {:partition "day=2026-04-28" :files 280
                         :bytes 12000000000 :records 80000000}]
   :file-formats       [{:file-format "PARQUET" :files 14000
                         :bytes 410000000000}
                        {:file-format "ORC"     :files 429
                         :bytes 246000000000}]})

(deftest ^:unit storage-endpoint-shape
  ;; docs/API.md §4.3 ground truth. The handler resolves the catalog,
  ;; opens an Iceberg-SDK-backed adapter, and renders the live storage
  ;; view (#90: no Trino in the path).
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub (stub-ds {#"FROM catalogs" catalog-row})
        adapter (closeable-static-catalog {:stats storage-stats})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/storage"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (is (= demo-customers-tref (:table-ref body)))
          (testing "top-level byte numbers come from the adapter stats"
            (is (= 410000000000 (:current-bytes body)))
            (is (= 612000000000 (:all-referenced-bytes body)))
            (is (= (- 612000000000 5000000000) (:time-travel-bytes body))
                "time-travel = all-referenced - latest-added (issue #79 contract)"))
          (testing "partitions list is populated"
            (is (= 2 (count (:partitions body)))))
          (testing "file-formats sorted by bytes desc"
            (let [ff (:file-formats body)]
              (is (= 2 (count ff)))
              (is (= "PARQUET" (-> ff first :file-format))))))))))

(deftest ^:unit storage-endpoint-clamps-top-partitions
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub (stub-ds {#"FROM catalogs" catalog-row})
        adapter (closeable-static-catalog {:stats storage-stats})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] adapter)})
        call (fn [qs]
               (h {:request-method :get
                   :uri          "/api/v1/catalogs/iceberg-rest/tables/demo.customers/storage"
                   :query-string qs}))]
    (with-stub stub
      (fn []
        (testing "?top-partitions=400 clamps to 200"
          (let [r (call "top-partitions=400")]
            (is (= 200 (:status r)))))
        (testing "?top-partitions=0 falls back to default 20"
          (let [r (call "top-partitions=0")]
            (is (= 200 (:status r)))))
        (testing "non-numeric falls back without throwing"
          (let [r (call "top-partitions=foo")]
            (is (= 200 (:status r)))))))))

(deftest ^:unit storage-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] nil)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/storage"})]
          (is (= 404 (:status r)))
          (is (= "application/problem+json"
                 (get-in r [:headers "Content-Type"]))))))))

;; ----- Schema tab (#81) -----------------------------------------------

(deftest ^:unit schema-endpoint-shape
  ;; docs/API.md §4.4 (issue #81 form). The handler resolves the catalog
  ;; row, opens an Iceberg-Java-SDK-backed adapter via the injected
  ;; catalog-opener, and renders the schema in Iceberg-native vocabulary.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        adapter     (closeable-static-catalog
                     {:schema-payload
                      {:schema-id 3
                       :fields [{:id 1 :name "order_id" :type "long"
                                 :required? true :doc "Primary key"}
                                {:id 2 :name "status"   :type "string"
                                 :required? false :doc ""}]}})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_cat] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/schema"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (is (= demo-customers-tref (:table-ref body)))
          (is (= 3 (:schema-id body)))
          (testing "fields list carries the projected shape"
            (let [fs (:fields body)]
              (is (= 2 (count fs)))
              (let [f1 (first fs)]
                (is (= 1 (:id f1)))
                (is (= "order_id" (:name f1)))
                (is (= "long"     (:type f1)))
                (is (true?  (:required? f1)))
                (is (= "Primary key" (:doc f1))))
              (testing "nullable column reports required? false"
                (is (false? (:required? (second fs))))))))))))

(deftest ^:unit schema-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] nil)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/schema"})]
          (is (= 404 (:status r)))
          (is (= "application/problem+json"
                 (get-in r [:headers "Content-Type"]))))))))

(deftest ^:unit schema-full-endpoint-returns-iceberg-json
  ;; /schema/full returns the Iceberg-native JSON (SchemaParser.toJson)
  ;; verbatim so the UI popup can display the canonical recursive shape.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        json-body   "{\"type\":\"struct\",\"schema-id\":3,\"fields\":[{\"id\":1,\"name\":\"k\",\"required\":false,\"type\":\"string\"}]}"
        adapter     (closeable-static-catalog {:schema-json json-body})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/schema/full"})]
          (is (= 200 (:status r)))
          (is (= "application/json; charset=utf-8"
                 (get-in r [:headers "Content-Type"])))
          (is (= json-body (:body r))
              "body is the raw SchemaParser.toJson output, not re-encoded"))))))

(deftest ^:unit schema-full-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] nil)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/schema/full"})]
          (is (= 404 (:status r))))))))

(defn- closeable-tree-catalog
  "Closeable adapter wrapping a static-catalog double pre-populated
   with the namespace/table tree exposed by /namespaces."
  [namespaces tables-by-ns]
  (let [inner (td/static-catalog
               {:id           "iceberg-rest"
                :namespaces   namespaces
                :tables-by-ns tables-by-ns})]
    (reify
      catalog/CatalogAdapter
      (catalog-id [_] (catalog/catalog-id inner))
      (list-namespaces [_] (catalog/list-namespaces inner))
      (list-tables [_ ns] (catalog/list-tables inner ns))
      (current-snapshot [_ tref] (catalog/current-snapshot inner tref))
      (load-table-metadata [_ tref] (catalog/load-table-metadata inner tref))
      (load-table-schema [_ tref] (catalog/load-table-schema inner tref))
      (load-table-schema-json [_ tref] (catalog/load-table-schema-json inner tref))
      (list-snapshots [_ tref] (catalog/list-snapshots inner tref))
      java.io.Closeable
      (close [_] nil))))

(deftest ^:unit namespaces-endpoint-shape
  ;; Issue #87: /namespaces is the sidebar tree's data source -- one
  ;; entry per namespace with its table names.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        adapter     (closeable-tree-catalog
                     [["demo"] ["prod"]]
                     {["demo"] [{:catalog "iceberg-rest" :schema "demo" :table "customers"}
                                {:catalog "iceberg-rest" :schema "demo" :table "orders"}]
                      ["prod"] [{:catalog "iceberg-rest" :schema "prod" :table "audits"}]})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/namespaces"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)))
          (is (= "iceberg-rest" (:catalog body)))
          (is (= [{:name "demo" :tables ["customers" "orders"]}
                  {:name "prod" :tables ["audits"]}]
                 (:namespaces body))))))))

(deftest ^:unit namespaces-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] nil)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/namespaces"})]
          (is (= 404 (:status r))))))))

(deftest ^:unit namespaces-endpoint-502-when-adapter-fails
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        h           (api/handler
                     {:datasource stub :auth {}
                      :catalog-opener (fn [_] (throw (ex-info "boom" {})))})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/namespaces"})]
          (is (= 502 (:status r))))))))

(deftest ^:unit snapshots-endpoint-shape
  ;; Issue #86: /snapshots returns the table's snapshot list (newest
  ;; first) sourced from the catalog adapter (Iceberg SDK), with the
  ;; Iceberg summary map travelling through verbatim so the UI's
  ;; click-to-detail stat-card can render without re-fetching.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        snaps       [{:snapshot-id 2 :parent-id 1
                      :committed-at-ms 2000 :operation "overwrite"
                      :schema-id 1
                      :summary {"engine-name" "trino"
                                "added-data-files" "3"}
                      :current? true}
                     {:snapshot-id 1 :parent-id nil
                      :committed-at-ms 1000 :operation "append"
                      :schema-id 0
                      :summary {"engine-name" "kafka-connect"
                                "added-data-files" "12"
                                "added-records" "1200"}
                      :current? false}]
        adapter     (closeable-static-catalog {:snapshots snaps
                                                :current-snap {:snapshot-id 2}})
        h           (api/handler {:datasource stub :auth {}
                                  :catalog-opener (fn [_] adapter)})]
    (with-stub stub
      (fn []
        (let [r    (h {:request-method :get
                       :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/snapshots"})
              body (ljson/read (:body r))]
          (is (= 200 (:status r)) (str "body=" (:body r)))
          (is (= demo-customers-tref (:table-ref body)))
          (is (= "2" (:current-snapshot-id body)))
          (is (= 2 (count (:snapshots body))))
          (let [s0 (first (:snapshots body))]
            (is (= "2"         (:snapshot-id s0)))
            (is (= "overwrite" (:operation s0)))
            (is (true?  (:current? s0)))
            (is (= {:engine-name "trino" :added-data-files "3"}
                   (:summary s0))
                "summary keys round-trip through JSON as keywords"))
          (let [s1 (second (:snapshots body))]
            (is (= "1" (:snapshot-id s1)))
            (is (nil? (:parent-id s1))
                "parent-id null for the first snapshot")
            (is (false? (:current? s1)))))))))

(deftest ^:unit snapshots-endpoint-404-when-catalog-missing
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] nil)})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/snapshots"})]
          (is (= 404 (:status r))))))))

(deftest ^:unit snapshots-endpoint-502-when-adapter-fails
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        h           (api/handler
                     {:datasource stub :auth {}
                      :catalog-opener (fn [_] (throw (ex-info "boom" {})))})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/snapshots"})]
          (is (= 502 (:status r))))))))

(deftest ^:unit schema-endpoint-502-when-catalog-open-fails
  ;; If the Iceberg SDK throws while opening or loading the table
  ;; (network blip, missing warehouse, bad creds), surface a 502 with
  ;; a problem+json body rather than a 500/stack.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub        (stub-ds {#"FROM catalogs" catalog-row})
        h           (api/handler
                     {:datasource stub :auth {}
                      :catalog-opener (fn [_] (throw (ex-info "boom" {})))})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/schema"})]
          (is (= 502 (:status r)))
          (is (= "application/problem+json"
                 (get-in r [:headers "Content-Type"]))))))))

(deftest ^:unit storage-endpoint-502-when-catalog-open-fails
  ;; Issue #90: storage no longer depends on a separate engine. The
  ;; catalog adapter (Iceberg SDK) is the sole source. If the adapter
  ;; cannot be opened (e.g. S3 unreachable), surface 502 problem+json
  ;; rather than 503.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        stub (stub-ds {#"FROM catalogs" catalog-row})
        h    (api/handler {:datasource stub :auth {}
                           :catalog-opener (fn [_] (throw (ex-info "boom" {})))})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg-rest/tables/demo.customers/storage"})]
          (is (= 502 (:status r)))
          (is (= "application/problem+json"
                 (get-in r [:headers "Content-Type"]))))))))

(deftest ^:unit serves-static-index
  (let [h (api/handler {:datasource (stub-ds {}) :auth {}})
        r (h {:request-method :get :uri "/"})]
    (is (= 200 (:status r)))
    (is (.contains ^String (:body r) "LakeView"))))

(deftest ^:unit served-index-matches-mockup-app-shell
  ;; The Health UI must render against the mockup's app shell so subsequent
  ;; views (Storage, Timeline, ...) plug into the same layout. Issue #71
  ;; pinned mockups/lakeview_ui.html as the source of truth; this test
  ;; locks the served index.html to the same class names so a regression
  ;; back to the v1 vanilla layout fails CI rather than silently shipping.
  (let [h    (api/handler {:datasource (stub-ds {}) :auth {}})
        body ^String (:body (h {:request-method :get :uri "/"}))]
    (testing "outer app shell classes are present"
      (doseq [css-class ["class=\"app\""
                         "class=\"sidebar\""
                         "class=\"main\""
                         "class=\"topbar\""
                         "class=\"content\""]]
        (is (.contains body css-class)
            (str "missing mockup class: " css-class))))
    (testing "Health-tab specific markup (issue #94 -- score card retired)"
      ;; The composite 0-100 score card was dropped in #94; the Health
      ;; tab now hosts a file-size histogram and a findings list. Pin
      ;; the IDs the CLJS bundle reaches into.
      (doseq [css-class ["class=\"page-header\""
                         "class=\"stats-row\""
                         "class=\"tabs\""
                         "id=\"health-buckets\""
                         "id=\"health-findings\""
                         "class=\"components-card\""]]
        (is (.contains body css-class)
            (str "missing mockup class: " css-class))))
    (testing "links the shared mockup stylesheet"
      (is (.contains body "/assets/styles.css")
          "index.html must link the mockup-derived stylesheet"))

    (testing "30-day trend panel from the mockup (issue #74)"
      ;; The spark-card mounts its rows into #spark-rows; the CLJS
      ;; bundle (issue #92) owns the path/sparkline construction.
      (doseq [marker ["class=\"spark-card\""
                      "id=\"spark-rows\""
                      "30-day trends"]]
        (is (.contains body marker)
            (str "missing trend marker: " marker))))

    (testing "Storage tab is wired live (issue #79)"
      ;; Replaces the slice-3 placeholder with the retention bar +
      ;; format bar + partition table.
      (doseq [marker ["id=\"tab-storage\""
                      "id=\"storage-retention-bar\""
                      "id=\"storage-format-bar\""
                      "id=\"partition-rows\""]]
        (is (.contains body marker)
            (str "missing storage marker: " marker)))
      (is (not (.contains body "Storage view ships in slice 3"))
          "placeholder card removed from #tab-storage"))

    (testing "Schema tab is wired live (issue #81)"
      ;; Replaces the slice-5 placeholder with the current-schema
      ;; field table + filter input.
      (doseq [marker ["id=\"tab-schema\""
                      "id=\"schema-head\""
                      "id=\"schema-filter\""
                      "id=\"schema-rows\""]]
        (is (.contains body marker)
            (str "missing schema marker: " marker)))
      (is (not (.contains body "Schema evolution ships in slice 5"))
          "placeholder card removed from #tab-schema"))

    (testing "Schema tab has View JSON popup wired to /schema/full"
      (doseq [marker ["id=\"schema-view-json\""
                      "id=\"schema-json-modal\""
                      "id=\"schema-json-body\""
                      "id=\"schema-json-close\""]]
        (is (.contains body marker)
            (str "missing schema-json marker: " marker))))

    (testing "the index page loads the compiled CLJS bundle"
      ;; Issue #92 moved the inline JS into shadow-cljs (lakeview.ui.*).
      ;; The script tag is the single integration point between the
      ;; HTML markup and the compiled namespaces; pinning it prevents
      ;; an accidental revert to an HTML-only build with no behavior.
      (is (.contains body "/js/main.js")
          "index.html must reference the compiled CLJS bundle")
      (is (not (.contains body "function escapeHtml"))
          "inline JS must not leak back into the served HTML"))

    (testing "Sidebar exposes an expandable catalog tree (issue #87)"
      ;; CLJS post-#92 owns the click + fetch logic; the HTML markup
      ;; just exposes the catalog-tree-root and the seed catalog row.
      (doseq [marker ["id=\"catalog-tree\""
                      "catalog-tree-catalog"
                      "data-catalog=\"iceberg-rest\""]]
        (is (.contains body marker)
            (str "missing catalog-tree marker: " marker))))

    (testing "Partitions tab is wired live (issue #104)"
      ;; Tab strip entry + panel container + table body + limit/search
      ;; controls all need to be in the served HTML; the CLJS panel
      ;; reaches into the IDs to render rows and bind events.
      (doseq [marker ["data-tab=\"partitions\""
                      "id=\"tab-partitions\""
                      "id=\"partitions-head\""
                      "id=\"partitions-rows\""
                      "id=\"partitions-limit\""
                      "id=\"partitions-search\""]]
        (is (.contains body marker)
            (str "missing partitions marker: " marker))))

    (testing "Snapshots tab is wired live (issue #86)"
      ;; Replaces the per-snapshot placeholder card with a live table
      ;; sourced from /snapshots; clicking a row drops the Iceberg
      ;; summary properties into the stat-card below.
      (doseq [marker ["id=\"tab-snapshots\""
                      "id=\"snapshots-head\""
                      "id=\"snapshots-rows\""
                      "id=\"snapshot-detail-card\""
                      "id=\"snapshot-detail-body\""]]
        (is (.contains body marker)
            (str "missing snapshots marker: " marker)))
      (is (not (.contains body "Per-snapshot detail (operation, files added/deleted, engine) ships in a follow-up"))
          "placeholder card removed from #tab-snapshots"))))

(deftest ^:unit serves-mockup-stylesheet
  (let [h (api/handler {:datasource (stub-ds {}) :auth {}})
        r (h {:request-method :get :uri "/assets/styles.css"})
        css ^String (slurp (:body r))]
    (is (= 200 (:status r)) "stylesheet must resolve under /assets/")
    (is (.contains css ".health-grid")
        "served stylesheet must include the mockup classes")
    (testing "spark-card classes are served (issue #74)"
      ;; Without the .spark-* rules the sparkline rows stack vertically
      ;; and the card has no rounded chrome -- exactly the regression
      ;; the user reported. Pin the rules so a future trim of the
      ;; stylesheet trips CI.
      (doseq [klass [".spark-card"
                     ".spark-row"
                     ".spark-label"
                     ".spark-svg"
                     ".spark-cur"]]
        (is (.contains css klass)
            (str "missing spark rule: " klass))))
    (testing "storage classes are served (issue #79)"
      (doseq [klass [".storage-grid"
                     ".storage-bar-card"
                     ".storage-stack"
                     ".storage-seg"
                     ".storage-legend-row"
                     ".partition-bar"]]
        (is (.contains css klass)
            (str "missing storage rule: " klass))))
    (testing "schema type-pill class is served (issue #81)"
      (is (.contains css ".type-pill")
          "Schema tab's type-pill chip rule must be in the stylesheet"))
    (testing "snapshot op-dot classes are served (issue #86)"
      (doseq [klass [".snapshot-row-op"
                     ".op-dot"
                     ".op-append"
                     ".op-overwrite"
                     ".op-delete"
                     ".op-replace"]]
        (is (.contains css klass)
            (str "missing snapshot rule: " klass))))
    (testing "catalog-tree classes are served (issue #87)"
      (doseq [klass [".catalog-tree-row"
                     ".catalog-tree-caret"
                     ".catalog-tree-catalog"
                     ".catalog-tree-namespace"
                     ".catalog-tree-table"]]
        (is (.contains css klass)
            (str "missing catalog-tree rule: " klass))))))

(deftest ^:unit serves-cljs-bundle
  ;; #92: the inline JS moved into shadow-cljs (lakeview.ui.*). The
  ;; compiled bundle lands at resources/public/js/main.js; without a
  ;; /js/* resource handler the static index.html would 404 on the
  ;; <script src="/js/main.js"> reference and the UI would render
  ;; with no behavior. Pin the route so it survives a future refactor.
  ;;
  ;; The compiled bundle is produced by `npx shadow-cljs release app`
  ;; and baked into the lakeview docker image by Dockerfile; in CI
  ;; the JVM test step does not run shadow-cljs (we'd pay several
  ;; minutes on every PR for a smoke check), so the bundle is only
  ;; on the classpath when a build has run locally. Skip when it's
  ;; absent rather than fail -- the route wiring is identical either
  ;; way; the prod uberjar build is what proves the bundle ships.
  (if-not (clojure.java.io/resource "public/js/main.js")
    (println "[skip] serves-cljs-bundle -- compiled bundle absent (run `npx shadow-cljs release app`)")
    (let [h (api/handler {:datasource (stub-ds {}) :auth {}})
          r (h {:request-method :get :uri "/js/main.js"})]
      (is (= 200 (:status r)) "compiled CLJS bundle must resolve under /js/"))))
