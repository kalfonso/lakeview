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

(deftest ^:unit serves-static-index
  (let [h (api/handler {:datasource (stub-ds {}) :auth {}})
        r (h {:request-method :get :uri "/"})]
    (is (= 200 (:status r)))
    (is (.contains ^String (:body r) "LakeView"))))

;; -- timeline endpoint (issue #54) -----------------------------------------

(def ^:private sample-snapshot-rows
  "Two snapshots one day apart, the shape `read-recent-snapshots`
   returns to the handler."
  [{:snapshot_id 2 :parent_id 1
    :committed_at "2026-04-29T07:15:00Z"
    :operation "overwrite" :files_added 10 :files_deleted 7
    :total_bytes_after 412334566677 :engine "trino" :schema_id 2}
   {:snapshot_id 1 :parent_id nil
    :committed_at "2026-04-28T10:00:00Z"
    :operation "append" :files_added 5 :files_deleted 0
    :total_bytes_after 100000 :engine "spark" :schema_id 1}])

(defn- timeline-stub
  ([] (timeline-stub sample-snapshot-rows))
  ([rows]
   (with-redefs [next.jdbc/execute-one!
                 (fn [_ds sql-vec & _]
                   (when (re-find #"FROM catalogs" (first sql-vec))
                     {:id 7 :name "iceberg" :type "rest" :config nil}))
                 next.jdbc/execute!
                 (fn [_ds _sql-vec & _] [])
                 lakeview.persistence/read-recent-snapshots
                 (fn [_ds _opts] rows)])))

(deftest ^:unit timeline-endpoint-default-window
  (let [stub (stub-ds {#"FROM catalogs"
                       {:id 7 :name "iceberg" :type "rest" :config nil}})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (with-redefs [lakeview.persistence/read-recent-snapshots
                      (fn [_ds opts]
                        (is (= 30 (:days opts)) "default days = 30")
                        sample-snapshot-rows)]
          (let [r    (h {:request-method :get
                         :uri "/api/v1/catalogs/iceberg/tables/demo.customers/timeline"})
                body (ljson/read (:body r))]
            (is (= 200 (:status r)))
            (is (= {:catalog "iceberg" :schema "demo" :table "customers"}
                   (:table-ref body)))
            (is (= 30 (:days body)))
            (is (= 2 (count (:snapshots body))))
            (is (= 2 (-> body :summary :totals :commits)))
            (is (= "trino" (-> body :snapshots first :engine)))))))))

(deftest ^:unit timeline-endpoint-custom-days
  (let [stub (stub-ds {#"FROM catalogs"
                       {:id 7 :name "iceberg" :type "rest" :config nil}})
        h    (api/handler {:datasource stub :auth {}})
        seen (atom nil)]
    (with-stub stub
      (fn []
        (with-redefs [lakeview.persistence/read-recent-snapshots
                      (fn [_ds opts]
                        (reset! seen (:days opts))
                        sample-snapshot-rows)]
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/iceberg/tables/demo.customers/timeline"
                      :query-string "days=14"})]
            (is (= 200 (:status r)))
            (is (= 14 @seen))))))))

(deftest ^:unit timeline-endpoint-rejects-out-of-range-days
  (let [stub (stub-ds {#"FROM catalogs"
                       {:id 7 :name "iceberg" :type "rest" :config nil}})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (doseq [bad ["0" "-1" "366" "abc" "1.5"]]
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/iceberg/tables/demo.customers/timeline"
                      :query-string (str "days=" bad)})]
            (is (= 400 (:status r))
                (str "days=" bad " should be 400, got " (:status r)))
            (is (= "application/problem+json"
                   (get-in r [:headers "Content-Type"])))))))))

(deftest ^:unit timeline-endpoint-404-when-table-unknown
  (let [stub (stub-ds {#"FROM catalogs"
                       {:id 7 :name "iceberg" :type "rest" :config nil}})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (with-redefs [lakeview.persistence/read-recent-snapshots
                      (fn [_ds _opts] nil)]
          (let [r (h {:request-method :get
                      :uri "/api/v1/catalogs/iceberg/tables/demo.does_not_exist/timeline"})]
            (is (= 404 (:status r)))
            (is (= "Table not found" (:title (ljson/read (:body r)))))))))))

(deftest ^:unit timeline-endpoint-404-when-catalog-unknown
  (let [stub (stub-ds {#"FROM catalogs" nil})
        h    (api/handler {:datasource stub :auth {}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/missing/tables/demo.customers/timeline"})]
          (is (= 404 (:status r)))
          (is (= "Catalog not found" (:title (ljson/read (:body r))))))))))

(deftest ^:unit timeline-endpoint-401-when-token-missing
  (let [stub (stub-ds {})
        h    (api/handler {:datasource stub :auth {:dev-token "swordfish"}})]
    (with-stub stub
      (fn []
        (let [r (h {:request-method :get
                    :uri "/api/v1/catalogs/iceberg/tables/demo.customers/timeline"})]
          (is (= 401 (:status r))))))))
