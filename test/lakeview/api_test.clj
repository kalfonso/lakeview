(ns lakeview.api-test
  "Pure unit tests for `lakeview.api`. The router can be built and
   exercised without any Postgres connection -- the handler is closed
   over a datasource ref that we replace with a stub that returns
   canned rows."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.api :as api]
            [lakeview.json :as ljson]))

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
  ;; The handler must (a) resolve the catalog from `?catalog-id`,
  ;; (b) call `read-health-trend` with the four mockup metric names,
  ;; and (c) project per-metric points into `{:name :label :points}`
  ;; entries that the SVG sparkline renderer expects.
  (let [catalog-row {:id 7 :name "iceberg-rest" :type "rest"}
        table-row   {:id 42}
        ;; Two distinct timestamps so each series has 2 points.
        t1   (java.time.OffsetDateTime/of 2026 4 7 12 0 0 0
                                           java.time.ZoneOffset/UTC)
        t2   (java.time.OffsetDateTime/of 2026 4 7 12 5 0 0
                                           java.time.ZoneOffset/UTC)
        stub (stub-ds {#"FROM catalogs"      catalog-row
                       #"FROM tables WHERE table_ref" table-row
                       #"FROM metrics"
                       [{:metric-name "health.score"
                         :observed-at t1 :value-num 62.0}
                        {:metric-name "health.score"
                         :observed-at t2 :value-num 70.0}
                        {:metric-name "health.metrics.small-files"
                         :observed-at t1 :value-num 8120.0}
                        {:metric-name "health.metrics.small-files"
                         :observed-at t2 :value-num 7120.0}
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
          (testing "four series in the documented order"
            (is (= ["health.score"
                    "health.metrics.small-files"
                    "health.metrics.snapshot-count"
                    "health.metrics.total-bytes"]
                   (mapv :name (:series body)))))
          (testing "human label per series"
            (is (= ["Health score" "Small files" "Snapshots" "Total bytes"]
                   (mapv :label (:series body)))))
          (testing "points are {t v} pairs in chronological order"
            (let [score (first (:series body))]
              (is (= 2 (count (:points score))))
              (is (every? #(contains? % :t) (:points score)))
              (is (every? #(contains? % :v) (:points score)))
              (is (= [62 70] (mapv (comp long :v) (:points score)))))))))))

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
    (testing "Health-tab specific markup from the mockup"
      (doseq [css-class ["class=\"page-header\""
                         "class=\"stats-row\""
                         "class=\"tabs\""
                         "class=\"health-grid\""
                         "class=\"score-card\""
                         "class=\"components-card\""]]
        (is (.contains body css-class)
            (str "missing mockup class: " css-class))))
    (testing "links the shared mockup stylesheet"
      (is (.contains body "/assets/styles.css")
          "index.html must link the mockup-derived stylesheet"))

    (testing "30-day trend panel from the mockup (issue #74)"
      ;; The spark-card mounts its rows into #spark-rows; the JS path
      ;; must reference /trend so the wiring is observable in the
      ;; static body.
      (doseq [marker ["class=\"spark-card\""
                      "id=\"spark-rows\""
                      "30-day trends"
                      "/trend"]]
        (is (.contains body marker)
            (str "missing trend marker: " marker))))

    (testing "sparkline path uses non-scaling stroke (issue #74 follow-on)"
      ;; preserveAspectRatio=\"none\" stretches the X axis with the
      ;; container width and visually thickens the stroke. Pin the
      ;; stroke to device pixels via vector-effect so it stays at
      ;; 1.5px no matter how wide the spark-svg renders.
      (is (.contains body "vector-effect=\"non-scaling-stroke\"")
          "spark-svg path must carry vector-effect=non-scaling-stroke"))

    (testing "Timeline tab is wired live (issue #55)"
      ;; The placeholder card is gone; the served panel carries the
      ;; totals strip, mix chips, and snapshots table per the mockup.
      (doseq [marker ["id=\"tab-timeline\""
                      "id=\"tl-commits\""
                      "id=\"tl-operations\""
                      "id=\"tl-engines-mix\""
                      "id=\"tl-rows\""
                      "/timeline"]]
        (is (.contains body marker)
            (str "missing timeline marker: " marker)))
      (is (not (.contains body "Change timeline ships in slice 2"))
          "placeholder card removed from #tab-timeline"))))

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
            (str "missing spark rule: " klass))))))
