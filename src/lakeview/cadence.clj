(ns lakeview.cadence
  "Scan cadence resolution and bounds.

   PRD::Performance: \"Scan cadence per table: floor 1 minute, default
   5 minutes, ceiling 24 hours, configurable per table and overridable
   per catalog.\" This namespace owns the precedence rule and the
   numeric envelope so callers (the multi-table scheduler that lands
   with slice 3+, plus any admin endpoint that accepts a cadence value)
   never have to repeat the bounds inline.

   Precedence, highest first:
     1. tables.scan_interval_ms                (per-table override)
     2. catalogs.scan_interval_ms_override     (per-catalog override)
     3. deployment default                     (caller-supplied)

   The DB-level CHECK constraints in migration 006 enforce the same
   bounds for any value that reaches Postgres; this code path is the
   first line of defence so a misconfigured value fails fast before
   the round-trip.")

(def floor-ms
  "Lower cadence bound: 1 minute. Tighter than this would put the
   metadata-view scan budget under the engine's p95 latency target
   and starve the connection pool."
  60000)

(def ceiling-ms
  "Upper cadence bound: 24 hours. Beyond this the scan stops being
   operational observability and becomes a once-a-day report."
  86400000)

(def default-ms
  "Deployment default cadence: 5 minutes. Matches the PRD default and
   the slice-1 `scanner-loop!` default."
  300000)

(defn clamp
  "Clamp `ms` into `[floor-ms, ceiling-ms]`. Returns nil when `ms` is
   nil so the precedence resolution can distinguish \"unset\" from
   \"set to the default\"."
  [ms]
  (when ms
    (-> ms long (max floor-ms) (min ceiling-ms))))

(defn effective-interval-ms
  "Resolve the scan cadence for a table, applying the precedence
   rule above. Each input may be nil. Out-of-range numeric inputs
   are clamped, not rejected -- the caller is expected to validate
   on the way in (admin form, REST handler) so a clamp here is the
   safety net, not the contract.

     {:table-override   nil-or-ms
      :catalog-override nil-or-ms
      :default          nil-or-ms-or-omitted}

   Returns a positive long. Falls back to `default-ms` when every
   layer is nil."
  [{:keys [table-override catalog-override default]}]
  (or (clamp table-override)
      (clamp catalog-override)
      (clamp default)
      default-ms))
