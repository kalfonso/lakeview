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
