(ns lakeview.system
  "Component graph for LakeView slice 1.

   `start!` boots a runnable system from a config map:
     1. open the Postgres datasource and run pending migrations
     2. build a Trino engine
     3. stand up the Reitit-ring HTTP handler on Jetty
     4. (optionally) start a single-table scanner loop

   `stop!` reverses all of the above. Idempotent: safe to call on a
   partially-started system or on a stub."
  (:require [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [ring.adapter.jetty :as jetty]
            [lakeview.api :as api]
            [lakeview.engine :as engine-proto]
            [lakeview.engine.trino :as trino]
            [lakeview.migrations :as migrations]
            [lakeview.scanner :as scanner]))

(defn start!
  "Start the system from `config`:
     {:db        {:jdbc-url ... :user ... :password ...}
      :engine    {:host ... :user ... :catalog ... :schema ...}
      :http      {:port 8090 :join? false}
      :auth      {:dev-token \"...\"}
      :scanner   nil OR {:catalog-id ... :table-id ...
                         :tenant-id ... :table-ref {...}
                         :interval-ms 300000}}

   Each top-level section is optional except :db; missing sections leave
   that subsystem disabled. Returns the started system map."
  [{:keys [db engine http auth scanner]}]
  (let [datasource (jdbc/get-datasource (or db
                                            (throw (ex-info ":db config required" {}))))
        _          (do (log/info "Running migrations...")
                       (migrations/migrate! db))
        engine-rec (when engine
                     (let [e (trino/engine engine)]
                       (try
                         (engine-proto/execute-sql e "SELECT 1")
                         (log/info "Trino engine probe ok:" (:url engine))
                         (catch Throwable t
                           (log/warn t "Trino engine probe failed for"
                                     (:url engine)
                                     "-- scans will fail until reachable")))
                       e))
        handler    (api/handler {:datasource datasource
                                 :auth (or auth {})})
        server     (when http
                     (jetty/run-jetty handler
                                      (merge {:port 8090 :join? false} http)))
        scanner-h  (when (and scanner engine-rec)
                     (scanner/scanner-loop!
                      (assoc scanner
                             :datasource datasource
                             :engine engine-rec)))]
    {:datasource datasource
     :engine     engine-rec
     :handler    handler
     :server     server
     :scanner    scanner-h}))

(defn stop!
  "Stop a running system map. Idempotent."
  [{:keys [server engine scanner datasource]}]
  (when scanner
    (try @((:stop! scanner)) (catch Throwable t (log/warn t "scanner stop"))))
  (when server
    (try (.stop server) (catch Throwable t (log/warn t "server stop"))))
  (when engine
    (try (.close engine) (catch Throwable t (log/warn t "engine close"))))
  (when (instance? java.io.Closeable datasource)
    (try (.close ^java.io.Closeable datasource)
         (catch Throwable t (log/warn t "datasource close"))))
  :stopped)
