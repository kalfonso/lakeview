(ns lakeview.scanner
  "Single-table health and timeline scanner.

   `scan-once!` runs `lakeview.views/health-view` and persists metrics
   under a `(catalog-id, table-id)` advisory lock.

   `timeline-scan-once!` runs `lakeview.views/timeline-view` and
   upserts snapshot rows under a distinct `(-catalog-id, table-id)`
   advisory lock so health and timeline never serialize against each
   other.

   `scanner-loop!` runs whichever `:scan-fn` it is given on a fixed
   interval inside a `core.async` go-loop. Returns a map with a
   `:stop!` thunk."
  (:require [clojure.core.async :as a]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.catalog :as cat]
            [lakeview.persistence :as p]
            [lakeview.views :as views]))

(defn- advisory-key
  "Pack `(catalog-id, table-id)` into a single signed BIGINT for
   `pg_try_advisory_lock`. Postgres takes either one BIGINT or two INT4
   keys; we go with two INT4 to avoid manual bit-packing.

   `pg_try_advisory_lock(int, int)` accepts INT4; ids past 2^31 will
   wrap. Slice 1 IDs are tiny so this is fine; revisit when fleet
   crosses ~2 billion tables."
  [catalog-id table-id]
  [(int catalog-id) (int table-id)])

(defn- with-advisory-lock
  "Acquire a session-scoped advisory lock on the conn for the duration of
   `body-fn`. Uses `pg_try_advisory_lock` (non-blocking) so a contended
   scan returns `:skipped` immediately rather than queuing.

   `body-fn` is invoked with the open connection on success."
  [conn [k1 k2] body-fn]
  (let [acquired (-> (jdbc/execute-one!
                      conn
                      ["SELECT pg_try_advisory_lock(?, ?) AS got" k1 k2]
                      {:builder-fn rs/as-unqualified-kebab-maps})
                     :got
                     boolean)]
    (if-not acquired
      {:status :skipped :reason :advisory-lock-busy}
      (try
        (body-fn conn)
        (finally
          (jdbc/execute-one!
           conn
           ["SELECT pg_advisory_unlock(?, ?)" k1 k2]))))))

(defn- engine-id-from
  "Pre-#90 we recorded the JDBC engine id (e.g. `:trino`) on each
   scan-run row. Post-#90 every scan goes through the catalog adapter
   (Iceberg SDK), so the id is the adapter's catalog-id. Fall back to
   the explicit `:engine-id` when callers want to override (mostly tests)."
  [{:keys [engine-id catalog]}]
  (or engine-id
      (when catalog
        (let [eid (cat/catalog-id catalog)]
          (if (keyword? eid) (name eid) (str eid))))
      "iceberg-sdk"))

(defn scan-once!
  "Run one scan cycle for `table-ref`, end-to-end:

     1. open a Postgres connection
     2. acquire `pg_try_advisory_lock(catalog-id, table-id)`
     3. start a scan-run row
     4. invoke `views/health-view` through the catalog adapter
     5. persist the result via `write-health-metrics!`
     6. mark the scan-run completed (or failed)
     7. release the lock

   Returns one of:
     {:status :ok      :scan-run-id ...}
     {:status :skipped :reason :advisory-lock-busy}
     {:status :failed  :error <ex-info>}"
  [{:keys [datasource catalog tenant-id catalog-id table-id table-ref] :as cfg}]
  (let [conn (jdbc/get-connection datasource)]
    (try
      (with-advisory-lock
        conn (advisory-key catalog-id table-id)
        (fn [conn]
          (let [run (p/start-scan-run! conn
                                       {:tenant-id tenant-id
                                        :table-id  table-id
                                        :catalog-id catalog-id
                                        :engine-id  (engine-id-from cfg)
                                        :scan-kind  "table-health"
                                        :acquisition-mode "direct-metadata"})]
            (try
              (let [view (views/health-view catalog table-ref)
                    res  (p/write-health-metrics!
                          conn
                          {:table-id table-id
                           :scan-run-id (:id run)
                           :health-view-result view})]
                (p/finish-scan-run! conn {:scan-run-id (:id run)
                                          :status "completed"})
                {:status :ok
                 :scan-run-id (:id run)
                 :rows-written (:rows-written res)})
              (catch Throwable t
                (log/warn t "scan failed for" table-ref)
                (p/finish-scan-run!
                 conn
                 {:scan-run-id (:id run)
                  :status "failed"
                  :error {:type (.getName (class t))
                          :message (.getMessage t)}})
                {:status :failed :error t})))))
      (finally
        (.close conn)))))

(defn- timeline-advisory-key
  "Distinct lock space from `advisory-key`: negate the catalog-id so
   health and timeline scans for the same table do not serialize
   against each other. INT4 includes negatives, so the value is a
   valid `pg_try_advisory_lock(int, int)` argument."
  [catalog-id table-id]
  [(int (- (int catalog-id))) (int table-id)])

(defn timeline-scan-once!
  "Run one timeline scan cycle for `table-ref`:

     1. acquire `pg_try_advisory_lock(-catalog-id, table-id)`
     2. start a `scan_kind = 'timeline'` row
     3. invoke `views/timeline-view` through the catalog adapter
     4. upsert the rows via `persistence/upsert-snapshots!`
     5. mark the scan-run completed (or failed)

   `:days` defaults to 30 and bounds the snapshot window. The window is
   client-side now (post-#90 the catalog adapter returns the full
   snapshot list and `timeline-view` filters it)."
  [{:keys [datasource catalog tenant-id catalog-id table-id table-ref days] :as cfg
    :or   {days 30}}]
  (let [conn (jdbc/get-connection datasource)]
    (try
      (with-advisory-lock
        conn (timeline-advisory-key catalog-id table-id)
        (fn [conn]
          (let [run (p/start-scan-run! conn
                                       {:tenant-id  tenant-id
                                        :table-id   table-id
                                        :catalog-id catalog-id
                                        :engine-id  (engine-id-from cfg)
                                        :scan-kind  "timeline"
                                        :acquisition-mode "direct-metadata"})]
            (try
              (let [view (views/timeline-view catalog table-ref days)
                    res  (p/upsert-snapshots! conn
                                              {:table-id table-id
                                               :rows (:snapshots view)})]
                (p/finish-scan-run! conn {:scan-run-id (:id run)
                                          :status "completed"
                                          :rows-scanned (count (:snapshots view))})
                {:status :ok
                 :scan-run-id (:id run)
                 :rows-written (:inserted res)})
              (catch Throwable t
                (log/warn t "timeline scan failed for" table-ref)
                (p/finish-scan-run!
                 conn
                 {:scan-run-id (:id run)
                  :status "failed"
                  :error {:type (.getName (class t))
                          :message (.getMessage t)}})
                {:status :failed :error t})))))
      (finally
        (.close conn)))))

(defn scanner-loop!
  "Run a scan function on a fixed interval until `(stop!)` is called.

   Config:
     :datasource    next.jdbc datasource for Postgres
     :catalog       a `lakeview.catalog/CatalogAdapter` (Iceberg SDK)
     :tenant-id     UUID
     :catalog-id    BIGINT primary key in `catalogs`
     :table-id      BIGINT primary key in `tables`
     :table-ref     {:catalog :schema :table}
     :scan-fn       function called as (scan-fn cfg). Defaults to
                    `scan-once!` (health scan); pass
                    `timeline-scan-once!` for the snapshot-history loop.
     :interval-ms   default 300_000 ms = 5 min
     :on-tick       optional fn called with each scan result

   The scan-fn runs blocking JDBC + Iceberg manifest I/O. Running it
   inline on a `core.async` go-loop dispatch thread would tie up one
   of the (small) default dispatch pool threads for the duration of
   the scan. We therefore offload each tick to `a/thread`.

   Returns {:stop! (fn []) :stopped (promise)}."
  [{:keys [interval-ms on-tick scan-fn]
    :or   {interval-ms 300000 scan-fn scan-once!}
    :as   cfg}]
  (let [stop-ch (a/chan)
        done    (promise)]
    (a/go-loop []
      (let [scan-ch (a/thread
                      (try
                        (scan-fn cfg)
                        (catch Throwable t
                          (log/error t "scanner-loop! tick errored")
                          {:status :failed :error t})))
            [r port] (a/alts! [stop-ch scan-ch])]
        (if (= port stop-ch)
          (deliver done :stopped)
          (do
            (when on-tick (on-tick r))
            (let [[_ port2] (a/alts! [stop-ch (a/timeout interval-ms)])]
              (if (= port2 stop-ch)
                (deliver done :stopped)
                (recur)))))))
    {:stop! (fn []
              (a/close! stop-ch)
              done)
     :stopped done}))
