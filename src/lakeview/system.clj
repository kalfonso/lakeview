(ns lakeview.system
  "Component graph for LakeView slice 1.

   `start!` boots a runnable system from a config map:
     1. open the Postgres datasource and run pending migrations
     2. (optionally) run the bootstrap registration for a catalog +
        tables (issue #67) -- emits scanner targets
     3. open one catalog adapter (Iceberg Java SDK) per registered
        catalog -- the scanner loops and the API handlers share it
     4. stand up the Reitit-ring HTTP handler on Jetty
     5. start one scanner loop per scanner target

   `stop!` reverses all of the above. Idempotent."
  (:require [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [ring.adapter.jetty :as jetty]
            [lakeview.api :as api]
            [lakeview.bootstrap :as bootstrap]
            [lakeview.migrations :as migrations]
            [lakeview.scanner :as scanner])
  (:import (java.io Closeable)))

(defn- open-bootstrap-adapter
  "Open a `CatalogAdapter` from a bootstrap row. Reuses the same
   `default-catalog-opener` the API handlers use so production and
   tests stay on one open path."
  [bootstrap]
  (let [row {:name (:name bootstrap)
             :type (:type bootstrap)
             :config (-> (or (:config bootstrap) {})
                         (cond-> (:trino-catalog bootstrap)
                           (assoc :trino_catalog (:trino-catalog bootstrap))))}]
    (api/default-catalog-opener row)))

(defn- collect-scanner-targets
  "Flatten the legacy `:scanner` slot, the `:scanners` slot, and the
   bootstrap-derived scanner targets into a single seq."
  [{:keys [scanner scanners]} bootstrap-targets]
  (cond-> []
    scanner                  (conj scanner)
    (seq scanners)           (into scanners)
    (seq bootstrap-targets)  (into bootstrap-targets)))

(defn start!
  "Start the system from `config`:
     {:db        {:jdbc-url ... :user ... :password ...}
      :http      {:port 8090 :join? false}
      :auth      {:dev-token \"...\"}
      :bootstrap nil OR {:tenant-id :name :type :config
                         :namespace :tables :interval-ms} ; see bootstrap
      :scanner   nil OR {single scanner target -- legacy}
      :scanners  nil OR [scanner-target ...]}

   Each top-level section is optional except :db. Returns the started
   system map with `:datasource :handler :server :scanners :adapters`
   so `stop!` can close them in order."
  [{:keys [db http auth bootstrap catalog auto-migrate?]
    :or   {auto-migrate? true}
    :as   cfg}]
  (let [datasource    (jdbc/get-datasource
                       (or db (throw (ex-info ":db config required" {}))))
        _             (if auto-migrate?
                        (do (log/info "Running migrations...")
                            (migrations/migrate! db))
                        (log/info
                         "Auto-migrate disabled (LAKEVIEW_AUTO_MIGRATE);"
                         "expecting an out-of-band `lakeview migrate`"
                         "to have already applied pending migrations."))
        bootstrap-out (when bootstrap
                        (log/info "Bootstrapping catalog" (:name bootstrap))
                        (bootstrap/bootstrap! datasource bootstrap))
        ;; The catalog adapter is shared by every scanner loop. Tests
        ;; inject a pre-built `:catalog` to avoid touching the network;
        ;; production lets us derive it from the bootstrap row.
        owned-adapter? (and bootstrap (nil? catalog))
        adapter        (or catalog
                           (when bootstrap (open-bootstrap-adapter bootstrap)))
        handler       (api/handler {:datasource datasource
                                    :auth       (or auth {})})
        server        (when http
                        (jetty/run-jetty handler
                                         (merge {:port 8090 :join? false} http)))
        targets       (collect-scanner-targets cfg (:scanner-targets bootstrap-out))
        scanner-hs    (when (and (seq targets) adapter)
                        ;; Each target spawns TWO loops: a health scan
                        ;; (default :scan-fn) and a timeline scan. Distinct
                        ;; advisory-lock keys keep them from serializing.
                        (vec
                         (mapcat
                          (fn [t]
                            (let [base (assoc t
                                              :datasource datasource
                                              :catalog adapter)]
                              [(scanner/scanner-loop! base)
                               (scanner/scanner-loop!
                                (assoc base
                                       :scan-fn scanner/timeline-scan-once!
                                       :days 30))]))
                          targets)))]
    {:datasource datasource
     :handler    handler
     :server     server
     :scanners   (vec scanner-hs)
     ;; Only close adapters we opened ourselves. Tests pass `:catalog`
     ;; in directly and own its lifecycle.
     :adapters   (vec (when (and adapter owned-adapter?) [adapter]))}))

(defn stop!
  "Stop a running system map. Idempotent."
  [{:keys [server scanners datasource adapters]}]
  (doseq [h scanners]
    (try @((:stop! h)) (catch Throwable t (log/warn t "scanner stop"))))
  (when server
    (try (.stop server) (catch Throwable t (log/warn t "server stop"))))
  (doseq [^Closeable a adapters]
    (try (.close a) (catch Throwable t (log/warn t "adapter close"))))
  (when (instance? java.io.Closeable datasource)
    (try (.close ^java.io.Closeable datasource)
         (catch Throwable t (log/warn t "datasource close"))))
  :stopped)
