(ns lakeview.scanner
  "Single-table scanner.

   `scan-once!` is the unit of work: it acquires a Postgres advisory lock
   keyed on the `(catalog-id, table-id)` (or, for timeline scans, on
   `(table-id, kind-discriminator)`), runs the configured view through
   the query engine, and writes the result to the metrics or snapshots
   store via `lakeview.persistence`.

   `scanner-loop!` runs `scan-once!` on a fixed interval inside a
   `core.async` go-loop. Returns a map containing a `:stop!` thunk that
   shuts the loop cleanly.

   The advisory lock is essential: two replicas of the scanner inserting
   into `metrics` at the same `observed_at` would either deadlock on the
   PK or race to overwrite each other. Take it once per scan, release on
   exit (success or failure)."
  (:require [clojure.core.async :as a]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [lakeview.persistence :as p]
            [lakeview.views :as views]))

(def ^:private scan-kind-codes
  "Discriminator INT4 for advisory-lock slot 2 when scan-kind is not
   `:health`. Chosen well above any plausible `catalog-id` or `table-id`
   value (NFR caps: 50 catalogs, 5000 tables) so the lock space cannot
   collide with the health-scan key `(catalog-id, table-id)`.

   Codes are pre-allocated for all five PRD views so each slice's
   advisory-lock keyspace is visible at a glance. Adding a new
   non-health kind is a one-liner here; do not pick ad-hoc codes."
  {:timeline (unchecked-int 0x40000002)
   :storage  (unchecked-int 0x40000003)
   :debt     (unchecked-int 0x40000004)
   :schema   (unchecked-int 0x40000005)})

(defn- advisory-key
  "Pack the lock key into the `(int4, int4)` pair `pg_try_advisory_lock`
   takes. Health scans keep the slice-1 key `(catalog-id, table-id)` for
   backward compatibility with the existing concurrency tests. Timeline
   scans key on `(table-id, scan-kind-code)` so two timeline scans on the
   same table serialise while different tables (or different kinds on the
   same table) run in parallel -- per issue #54's `(table_id, scan_kind)`
   acceptance."
  [{:keys [catalog-id table-id scan-kind]}]
  (case scan-kind
    :timeline [(int table-id) (scan-kind-codes :timeline)]
    [(int catalog-id) (int table-id)]))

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

(defn- engine-id-str [engine]
  (let [eid (:id engine)]
    (cond
      (keyword? eid) (name eid)
      (nil? eid)     "unknown"
      :else          (str eid))))

(defn- scan-kind-label
  "Persisted `scan_runs.scan_kind` text. `:health` keeps slice 1's
   `table-health` label so existing rows and queries stay valid."
  [k]
  (case k
    :timeline "timeline"
    "table-health"))

(defn- run-health-scan!
  [conn {:keys [engine table-ref table-id]} run]
  (let [view (views/health-view engine table-ref)
        res  (p/write-health-metrics!
              conn
              {:table-id table-id
               :scan-run-id (:id run)
               :health-view-result view})]
    {:status :ok
     :scan-run-id (:id run)
     :rows-written (:rows-written res)}))

(defn- run-timeline-scan!
  [conn {:keys [engine table-ref table-id timeline-days]
         :or {timeline-days 30}} run]
  (let [view (views/timeline-view engine table-ref timeline-days)
        res  (p/upsert-snapshots!
              conn
              {:table-id table-id
               :rows (:snapshots view)})]
    {:status :ok
     :scan-run-id (:id run)
     :rows-written (:rows-written res)
     :rows-seen    (:rows-seen res)
     :rows-skipped (:rows-skipped res)}))

(defn scan-once!
  "Run one scan cycle for `table-ref`, end-to-end:

     1. open a Postgres connection
     2. acquire `pg_try_advisory_lock` for the `(scan-kind, ids)` pair
     3. start a scan-run row
     4. invoke the per-kind view through the engine
     5. persist the result (metrics for health, snapshot rows for timeline)
     6. mark the scan-run completed (or failed)
     7. release the lock

   Config:
     :scan-kind        -- `:health` (default) or `:timeline`
     :timeline-days    -- (timeline only) day window passed to the SQL
                          template; default 30, max enforced upstream.

   Returns one of:
     {:status :ok      :scan-run-id ...}
     {:status :skipped :reason :advisory-lock-busy}
     {:status :failed  :error <ex-info>}"
  [{:keys [datasource engine tenant-id catalog-id table-id
           scan-kind]
    :or {scan-kind :health}
    :as cfg}]
  (let [conn (jdbc/get-connection datasource)]
    (try
      (with-advisory-lock
        conn (advisory-key {:catalog-id catalog-id
                            :table-id   table-id
                            :scan-kind  scan-kind})
        (fn [conn]
          (let [run (p/start-scan-run!
                     conn
                     {:tenant-id   tenant-id
                      :table-id    table-id
                      :catalog-id  catalog-id
                      :engine-id   (engine-id-str engine)
                      :scan-kind   (scan-kind-label scan-kind)
                      :acquisition-mode "query-engine"})]
            (try
              (let [result (case scan-kind
                             :timeline (run-timeline-scan! conn cfg run)
                             (run-health-scan! conn cfg run))]
                (p/finish-scan-run! conn {:scan-run-id (:id run)
                                          :status "completed"
                                          :rows-scanned (:rows-written result)})
                result)
              (catch Throwable t
                (log/warn t "scan failed for" (:table-ref cfg))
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
  "Run `scan-once!` on a fixed interval until `(stop!)` is called.

   Config:
     :datasource           -- next.jdbc datasource for Postgres
     :engine               -- a `lakeview.engine/QueryEngine`
     :tenant-id            -- UUID
     :catalog-id           -- BIGINT primary key in `catalogs`
     :table-id             -- BIGINT primary key in `tables`
     :table-ref            -- {:catalog :schema :table}
     :scan-kind            -- `:health` (default) or `:timeline`
     :interval-ms          -- (default 300_000 ms = 5 min)
     :on-tick              -- optional fn called with each scan result

   `scan-once!` performs blocking JDBC + Trino I/O. Running it inline on
   a `core.async` go-loop dispatch thread would tie up one of the (small)
   default dispatch pool threads for the duration of the scan. We
   therefore offload each tick to `a/thread` and `a/<!` the result back
   into the loop -- the go-loop only ever holds a dispatch thread while
   parking on a channel.

   Returns {:stop! (fn []) :stopped (promise)}."
  [{:keys [interval-ms on-tick] :or {interval-ms 300000} :as cfg}]
  (let [stop-ch (a/chan)
        done    (promise)]
    (a/go-loop []
      (let [scan-ch (a/thread
                      (try
                        (scan-once! cfg)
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
