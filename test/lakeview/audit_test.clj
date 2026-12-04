(ns lakeview.audit-test
  "Pure unit tests for `lakeview.audit`. The middleware is exercised
   against an in-memory datasource stub that captures the recorded
   event maps, so no Postgres is required."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [lakeview.audit :as audit]))

;; ---- Stub datasource: captures every record! call --------------------
;;
;; `audit/record!` is redefined via a once-fixture so every test in this
;; namespace sees the StubDS's calls atom updated in lieu of a JDBC write.

(defrecord StubDS [calls])

(defn- stub-ds [] (->StubDS (atom [])))
(defn- only-call [stub] (first @(:calls stub)))

(use-fixtures :once
  (fn [t]
    (with-redefs [audit/record! (fn [ds ev]
                                  (when (instance? StubDS ds)
                                    (swap! (:calls ds) conj ev))
                                  42)]
      (t))))

;; ---- The middleware produces an audit row on success ----------------

(deftest ^:unit middleware-records-success
  (let [ds   (stub-ds)
        h    (audit/wrap-audit-log
              (fn [_req] {:status 200 :body "ok"})
              {:datasource ds :async? false})
        resp (h {:request-method :get :uri "/api/v1/catalogs"
                 :remote-addr "10.0.0.1"
                 :headers {}})
        ev   (only-call ds)]
    (is (= 200 (:status resp)))
    (is (string? (get-in resp [:headers "x-request-id"])))
    (is (= "GET" (:method ev)))
    (is (= "/api/v1/catalogs" (:path ev)))
    (is (= 200 (:http-status ev)))
    (is (= "10.0.0.1" (:remote-addr ev)))
    (is (string? (:request-id ev)))
    (is (nil? (:tenant-id ev)))
    (is (nil? (:user-id ev)) "no bearer token, no user")
    (is (number? (:duration-ms ev)))
    (is (>= (:duration-ms ev) 0))))

(deftest ^:unit middleware-honours-incoming-request-id
  (let [ds   (stub-ds)
        rid  "client-supplied-1234"
        h    (audit/wrap-audit-log
              (fn [_req] {:status 204})
              {:datasource ds :async? false})
        resp (h {:request-method :delete :uri "/api/v1/x"
                 :headers {"x-request-id" rid}})]
    (is (= rid (get-in resp [:headers "x-request-id"])))
    (is (= rid (:request-id (only-call ds))))))

(deftest ^:unit middleware-fingerprints-bearer-token
  (let [ds (stub-ds)
        h  (audit/wrap-audit-log
            (fn [_req] {:status 200})
            {:datasource ds :async? false})]
    (h {:request-method :get :uri "/api/v1/catalogs"
        :headers {"authorization" "Bearer secret-dev-token"}})
    (let [user (:user-id (only-call ds))]
      (is (string? user))
      (is (= 8 (count user)) "fingerprint is first 8 hex chars of sha256")
      (is (re-matches #"[0-9a-f]{8}" user))
      (is (not= "secret-dev-token" user) "raw token never recorded"))))

(deftest ^:unit middleware-falls-back-on-missing-status
  (let [ds (stub-ds)
        h  (audit/wrap-audit-log
            (fn [_req] {:body "broken"})  ; no :status
            {:datasource ds :async? false})]
    (h {:request-method :get :uri "/api/v1/oops" :headers {}})
    (is (= 500 (:http-status (only-call ds)))
        "missing status should default to 500 to satisfy the DB CHECK")))

(deftest ^:unit middleware-prefers-route-name-over-template
  (let [ds (stub-ds)
        h  (audit/wrap-audit-log
            (fn [_req] {:status 200})
            {:datasource ds :async? false})]
    (testing "named route wins"
      (h {:request-method :get :uri "/x"
          :headers {}
          :reitit.core/match
          {:template "/api/v1/catalogs"
           :data {:name :catalogs.list}}})
      (is (= "catalogs.list" (:action (only-call ds)))))
    (let [ds2 (stub-ds)
          h2  (audit/wrap-audit-log (fn [_req] {:status 200})
                                    {:datasource ds2 :async? false})]
      (testing "template falls back to method+template"
        (h2 {:request-method :get :uri "/x"
             :headers {}
             :reitit.core/match
             {:template "/api/v1/catalogs"}})
        (is (= "GET /api/v1/catalogs" (:action (only-call ds2))))))
    (let [ds3 (stub-ds)
          h3  (audit/wrap-audit-log (fn [_req] {:status 200})
                                    {:datasource ds3 :async? false})]
      (testing "unmatched route falls back to method+uri"
        (h3 {:request-method :get :uri "/no-such" :headers {}})
        (is (= "GET /no-such" (:action (only-call ds3))))))))

(deftest ^:unit middleware-honours-x-forwarded-for
  (let [ds (stub-ds)
        h  (audit/wrap-audit-log (fn [_req] {:status 200})
                                 {:datasource ds :async? false})]
    (h {:request-method :get :uri "/x"
        :remote-addr "127.0.0.1"
        :headers {"x-forwarded-for" "203.0.113.7"}})
    (is (= "203.0.113.7" (:remote-addr (only-call ds))))))

(deftest ^:unit middleware-tenant-fn-pluggable
  (let [ds  (stub-ds)
        tid (java.util.UUID/randomUUID)
        h   (audit/wrap-audit-log
             (fn [_req] {:status 200})
             {:datasource ds :async? false
              :tenant-fn  (constantly tid)})]
    (h {:request-method :get :uri "/x" :headers {}})
    (is (= tid (:tenant-id (only-call ds))))))

(deftest ^:unit middleware-survives-record-failure
  (testing "DB blow-up must not propagate to the caller"
    (with-redefs [audit/record! (fn [_ _] (throw (RuntimeException. "boom")))]
      (let [h    (audit/wrap-audit-log
                  (fn [_req] {:status 200 :body "ok"})
                  {:datasource (stub-ds) :async? false})
            resp (h {:request-method :get :uri "/x" :headers {}})]
        (is (= 200 (:status resp)))
        (is (= "ok" (:body resp)))))))

(deftest ^:unit assert-datasource-required
  (is (thrown? AssertionError
        (audit/wrap-audit-log identity {}))))
