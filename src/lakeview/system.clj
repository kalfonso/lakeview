(ns lakeview.system
  "Component graph for LakeView slice 1.

   `start!` boots a runnable system from a config map:
     1. open the Postgres datasource and run pending migrations
     2. (optionally) run the bootstrap registration for a catalog +
        tables (issue #67) -- emits scanner targets
     3. build a Trino engine (or accept a pre-built one)
     4. stand up the Reitit-ring HTTP handler on Jetty
     5. start one scanner loop per scanner target

   `stop!` reverses all of the above. Idempotent: safe to call on a
   partially-started system or on a stub."
  (:require [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [ring.adapter.jetty :as jetty]
            [lakeview.api :as api]
            [lakeview.bootstrap :as bootstrap]
            [lakeview.engine :as engine-proto]
            [lakeview.engine.trino :as trino]
            [lakeview.migrations :as migrations]
            [lakeview.scanner :as scanner]))

(defn- build-engine
  "Resolve the `:engine` config slot.

   Accepts either:
     - a config map (e.g. {:url \"jdbc:trino://...\" :user \"lakeview\"})
       which is passed to `trino/engine` and probed once with `SELECT 1`;
     - or an already-satisfying `QueryEngine` record/instance, which is
       returned as-is. Tests inject stubs through this path."
  [engine]
  (cond
    (nil? engine) nil
    (satisfies? engine-proto/QueryEngine engine) engine
    :else
    (let [e (trino/engine engine)]
      (try
        (engine-proto/execute-sql e "SELECT 1")
        (log/info "Trino engine probe ok:" (:url engine))
        (catch Throwable t
          (log/warn t "Trino engine probe failed for"
                    (:url engine)
                    "-- scans will fail until reachable")))
      e)))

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
      :engine    {:host ... :user ...}                      ; or a pre-built
                                                            ; QueryEngine
      :http      {:port 8090 :join? false}
      :auth      {:dev-token \"...\"}
      :bootstrap nil OR {:tenant-id :name :type :config
                         :namespace :tables :trino-catalog
                         :interval-ms}                      ; see lakeview.bootstrap
      :scanner   nil OR {single scanner target -- legacy}
      :scanners  nil OR [scanner-target ...]}

   Each top-level section is optional except :db; missing sections leave
   that subsystem disabled. Returns the started system map with
     :datasource :engine :handler :server :scanners (vector)."
  [{:keys [db engine http auth bootstrap auto-migrate?]
    :or   {auto-migrate? true}
    :as cfg}]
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
        engine-rec    (build-engine engine)
        ;; The engine reaches the API handler so /storage (issue #79)
        ;; can live-compute via the QueryEngine. Other endpoints stay
        ;; PG-cached.
        handler       (api/handler {:datasource datasource
                                    :engine     engine-rec
                                    :auth       (or auth {})})
        server        (when http
                        (jetty/run-jetty handler
                                         (merge {:port 8090 :join? false} http)))
        targets       (collect-scanner-targets cfg (:scanner-targets bootstrap-out))
        scanner-hs    (when (and (seq targets) engine-rec)
                        ;; Each target spawns TWO loops: a health scan
                        ;; (default :scan-fn) and a timeline scan that
                        ;; persists snapshot history. Distinct advisory-
                        ;; lock keys keep them from serializing.
                        (vec
                         (mapcat
                          (fn [t]
                            (let [base (assoc t
                                              :datasource datasource
                                              :engine engine-rec)]
                              [(scanner/scanner-loop! base)
                               (scanner/scanner-loop!
                                (assoc base
                                       :scan-fn scanner/timeline-scan-once!
                                       :days 30))]))
                          targets)))]
    {:datasource datasource
     :engine     engine-rec
     :handler    handler
     :server     server
     :scanners   (vec scanner-hs)}))

(defn stop!
  "Stop a running system map. Idempotent."
  [{:keys [server engine scanners datasource]}]
  (doseq [h scanners]
    (try @((:stop! h)) (catch Throwable t (log/warn t "scanner stop"))))
  (when server
    (try (.stop server) (catch Throwable t (log/warn t "server stop"))))
  (when engine
    (try (.close engine) (catch Throwable t (log/warn t "engine close"))))
  (when (instance? java.io.Closeable datasource)
    (try (.close ^java.io.Closeable datasource)
         (catch Throwable t (log/warn t "datasource close"))))
  :stopped)
