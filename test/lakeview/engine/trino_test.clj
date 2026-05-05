(ns lakeview.engine.trino-test
  "Pure unit tests for `lakeview.engine.trino`. Integration tests live in
   `trino_integration_test.clj` and require a running fixture."
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.engine :as engine]
            [lakeview.engine.trino :as trino])
  (:import (com.zaxxer.hikari HikariDataSource)
           (java.io Closeable)))

(deftest ^:unit jdbc-url-composition
  (testing "explicit :url wins over decomposition"
    (is (= "jdbc:trino://example.com:443"
           (#'trino/jdbc-url
            {:url "jdbc:trino://example.com:443" :host "ignored" :port 1}))))

  (testing "host + default port"
    (is (= "jdbc:trino://t.local:8080"
           (#'trino/jdbc-url {:host "t.local"}))))

  (testing "host + explicit port + catalog + schema"
    (is (= "jdbc:trino://t.local:8443/iceberg/demo"
           (#'trino/jdbc-url {:host "t.local" :port 8443
                              :catalog "iceberg" :schema "demo"}))))

  (testing "host + catalog only"
    (is (= "jdbc:trino://t.local:8080/iceberg"
           (#'trino/jdbc-url {:host "t.local" :catalog "iceberg"}))))

  (testing "missing :url and :host throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'trino/jdbc-url {})))))

(deftest ^:unit build-properties-translation
  (testing "user is required"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":user"
                          (#'trino/build-properties {}))))

  (testing "minimal config carries only :user"
    (let [p (#'trino/build-properties {:user "lakeview"})]
      (is (= "lakeview" (.getProperty p "user")))
      (is (nil? (.getProperty p "password")))
      (is (nil? (.getProperty p "SSL")))))

  (testing "password and ssl are passed through"
    (let [p (#'trino/build-properties
             {:user "lakeview" :password "s3cret" :ssl true})]
      (is (= "s3cret" (.getProperty p "password")))
      (is (= "true" (.getProperty p "SSL")))))

  (testing "session properties are encoded as comma-separated k=v"
    (let [p (#'trino/build-properties
             {:user "u"
              :session-properties (sorted-map "query_max_run_time" "5m"
                                              "join_distribution_type" "BROADCAST")})]
      ;; sorted-map ensures deterministic ordering
      (is (= "join_distribution_type=BROADCAST,query_max_run_time=5m"
             (.getProperty p "sessionProperties"))))))

(deftest ^:unit normalize-row-lower-cases-keywords
  (let [out (#'trino/normalize-row {:Total_Files 12 :SMALL_FILES 3})]
    (is (= {:total_files 12 :small_files 3} out))))

(deftest ^:unit engine-protocol-id
  (let [eng (#'lakeview.engine.trino/->TrinoEngine :trino-test nil (atom true))]
    (is (= :trino-test (engine/engine-id eng)))))

(deftest ^:unit closed-engine-rejects-execute
  (let [eng (#'lakeview.engine.trino/->TrinoEngine :trino-test nil (atom true))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"closed"
                          (engine/execute-sql eng "SELECT 1")))))

(deftest ^:unit make-pool-applies-config-bounds
  (testing "explicit :max-pool-size wins over default"
    (let [^HikariDataSource pool (#'trino/make-pool
                                  {:user "u" :host "h" :max-pool-size 7})]
      (try
        (is (= 7 (.getMaximumPoolSize pool)))
        (is (= "jdbc:trino://h:8080" (.getJdbcUrl pool)))
        (is (= "lakeview-trino" (.getPoolName pool)))
        (finally (.close pool)))))

  (testing "default :max-pool-size matches scanner concurrency cap"
    (let [^HikariDataSource pool (#'trino/make-pool {:user "u" :host "h"})]
      (try
        (is (= 4 (.getMaximumPoolSize pool)))
        (is (= trino/default-max-pool-size (.getMaximumPoolSize pool)))
        (finally (.close pool)))))

  (testing "lazy initialization: bogus host does not throw at construction"
    (let [^HikariDataSource pool (#'trino/make-pool
                                  {:user "u" :host "no-such-host.invalid"
                                   :port 1})]
      (try
        (is (instance? HikariDataSource pool))
        (finally (.close pool))))))

(deftest ^:unit engine-factory-returns-pooled-datasource
  (let [eng (trino/engine {:user "u" :host "h.example"})]
    (try
      (is (instance? HikariDataSource (:datasource eng)))
      (is (instance? Closeable eng))
      (is (= :trino (engine/engine-id eng)))
      (finally (.close ^Closeable eng)))))

(deftest ^:unit engine-close-shuts-down-pool-and-is-idempotent
  (let [eng                    (trino/engine {:user "u" :host "h.example"})
        ^HikariDataSource pool (:datasource eng)]
    (is (not (.isClosed pool)))
    (.close ^Closeable eng)
    (is (.isClosed pool))
    ;; second close must not throw
    (.close ^Closeable eng)
    (is (.isClosed pool))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"closed"
                          (engine/execute-sql eng "SELECT 1")))))
