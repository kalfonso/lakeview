(ns lakeview.persistence
  "Persistence I/O for slice 1 (Table Health view).

   Wraps `next.jdbc` with the minimum CRUD surface needed by the
   scanner and REST endpoint:
     - `upsert-catalog!`     observe a catalog registration
     - `upsert-namespace!`   observe a namespace
     - `upsert-table!`       observe a table
     - `start-scan-run!`     append a pending scan-run row
     - `finish-scan-run!`    flip the row to completed/failed
     - `write-health-metrics!` insert health metrics + score components
                              into the time-series `metrics` table
     - `read-latest-health`  fetch the most recent health row for a
                              `(catalog, schema, table)` triple
     - `upsert-snapshots!`   persist Iceberg snapshot rows produced by
                              `lakeview.sql.trino/snapshot-timeline-sql`
     - `read-recent-snapshots` reconstruct the engine-row shape for the
                              last `:days` days of a table's history

   Storage layout: per `resources/migrations/00{1..3}-*.sql`. Health
   metrics are stored one-row-per-(table_id, metric_name, observed_at)
   in the `metrics` table; the scanner expands a single
   `lakeview.views/health-view` result into ~20 metric rows under a
   stable `metric_name` namespace (e.g. `health.score`,
   `health.metrics.total-files`). Snapshot timeline rows live in the
   `snapshots` table from migration 002, deduped by the
   `(table_id, snapshot_id)` UNIQUE constraint."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [jsonista.core :as json])
  (:import (java.time Instant LocalDateTime OffsetDateTime ZoneOffset)
           (org.postgresql.util PGobject)))

(set! *warn-on-reflection* true)

(def ^:private opts
  "Default builder options for next.jdbc reads in this namespace."
  {:builder-fn rs/as-unqualified-kebab-maps})

(def ^:private json-mapper (json/object-mapper {:decode-key-fn keyword}))

(defn- ->jsonb
  "Coerce a Clojure map/seq into a Postgres JSONB value."
  [v]
  (doto (PGobject.)
    (.setType "jsonb")
    (.setValue (json/write-value-as-string v))))

(defn- read-jsonb
  "Decode a `org.postgresql.util.PGobject` JSONB value back to Clojure data."
  [v]
  (cond
    (instance? PGobject v) (json/read-value (.getValue ^PGobject v) json-mapper)
    (string? v)            (json/read-value v json-mapper)
    :else                  v))

(defn- now-utc ^OffsetDateTime []
  (OffsetDateTime/ofInstant (Instant/now) ZoneOffset/UTC))

;; ---- Catalog/namespace/table upserts ----------------------------------

(defn upsert-catalog!
  "Insert a catalog row (idempotent on (tenant_id, name) where deleted_at
   IS NULL). Returns the row's primary-key `:id`."
  [ds {:keys [tenant-id name type config]}]
  (let [row (jdbc/execute-one!
             ds
             ["INSERT INTO catalogs (tenant_id, name, type, config)
               VALUES (?, ?, ?, ?)
               ON CONFLICT (tenant_id, name) WHERE deleted_at IS NULL
               DO UPDATE SET type = EXCLUDED.type, config = EXCLUDED.config
               RETURNING id"
              tenant-id name type (->jsonb (or config {}))]
             opts)]
    (:id row)))

(defn upsert-namespace!
  "Insert (or touch) a namespace row. `parts` is a vector of strings,
   matching `lakeview.catalog/list-namespaces` output. Returns the row's
   primary-key `:id`."
  [ds {:keys [catalog-id parts]}]
  (let [conn ^java.sql.Connection (jdbc/get-connection ds)]
    (try
      (let [arr (.createArrayOf conn "TEXT" (into-array String parts))
            row (jdbc/execute-one!
                 conn
                 ["INSERT INTO namespaces (catalog_id, parts)
                   VALUES (?, ?)
                   ON CONFLICT (catalog_id, parts)
                   DO UPDATE SET last_seen_at = now()
                   RETURNING id"
                  catalog-id arr]
                 opts)]
        (:id row))
      (finally (.close conn)))))

(defn upsert-table!
  "Insert (or touch) a table row. Returns the row's primary-key `:id`.
   `:table-ref` is the canonical \"catalog.schema.name\" string; the
   tuple `(catalog-id, namespace-id, name)` is the active uniqueness key
   (partial unique index ignores soft-deleted)."
  [ds {:keys [catalog-id namespace-id name table-ref location format-version
              current-snapshot-id current-metadata-location]}]
  (let [row (jdbc/execute-one!
             ds
             ["INSERT INTO tables (catalog_id, namespace_id, name, table_ref,
                                   location, format_version,
                                   current_snapshot_id,
                                   current_metadata_location)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (catalog_id, namespace_id, name)
               WHERE deleted_at IS NULL
               DO UPDATE SET last_seen_at = now(),
                             location = COALESCE(EXCLUDED.location, tables.location),
                             format_version = COALESCE(EXCLUDED.format_version,
                                                       tables.format_version),
                             current_snapshot_id = EXCLUDED.current_snapshot_id,
                             current_metadata_location = EXCLUDED.current_metadata_location
               RETURNING id"
              catalog-id namespace-id name table-ref
              location format-version
              current-snapshot-id current-metadata-location]
             opts)]
    (:id row)))

(defn find-table-id
  "Look up a table's primary-key id by canonical table_ref string. Returns
   nil when not registered or soft-deleted."
  [ds table-ref]
  (some-> (jdbc/execute-one!
           ds
           ["SELECT id FROM tables WHERE table_ref = ? AND deleted_at IS NULL"
            table-ref]
           opts)
          :id))

;; ---- scan_runs --------------------------------------------------------

(defn start-scan-run!
  "Insert a `pending`->`running` scan-run row and return its id."
  [ds {:keys [tenant-id table-id catalog-id scan-kind acquisition-mode engine-id]
       :or   {scan-kind "table-health"
              acquisition-mode "query-engine"}}]
  (let [row (jdbc/execute-one!
             ds
             ["INSERT INTO scan_runs
                 (tenant_id, table_id, catalog_id, scan_kind,
                  acquisition_mode, engine_id, status)
               VALUES (?, ?, ?, ?, ?, ?, 'running')
               RETURNING id, started_at"
              tenant-id table-id catalog-id scan-kind
              acquisition-mode engine-id]
             opts)]
    {:id (:id row) :started-at (:started-at row)}))

(defn finish-scan-run!
  "Flip a scan-run row to `completed` or `failed` and stamp finished_at +
   duration_ms. `error` is optional and stored as JSONB."
  [ds {:keys [scan-run-id status error rows-scanned bytes-scanned]
       :or {status "completed"}}]
  (jdbc/execute-one!
   ds
   ["UPDATE scan_runs
       SET status = ?,
           finished_at = now(),
           duration_ms = EXTRACT(EPOCH FROM (now() - started_at)) * 1000,
           error = ?,
           rows_scanned = ?,
           bytes_scanned = ?
       WHERE id = ?
       RETURNING id, status, duration_ms"
    status (when error (->jsonb error))
    rows-scanned bytes-scanned scan-run-id]
   opts))

;; ---- health metrics ---------------------------------------------------

(def ^:private metric-keys
  "Whitelist of metrics-map keys persisted under the `health.metrics.*`
   namespace. Order is stable so the migration of metrics is deterministic
   and tests can assert against a known set."
  [:total-files :small-files :data-files :delete-files :partition-count
   :total-bytes :small-file-bytes :avg-file-size :p50-file-size
   :manifest-count :avg-files-per-manifest :total-manifest-bytes
   :current-bytes :all-referenced-bytes :snapshot-count])

(defn- metric-rows
  "Expand a single health-view result into the time-series rows the
   `metrics` table expects. One row per scalar metric plus four
   component scores plus the composite score, all under a dotted
   `metric_name` namespace.

   `score-result` is the map returned by `lakeview.health/score-table`
   (`:score`, `:components`); `metrics-map` is the flat metrics map."
  [{:keys [observed-at table-id scan-run-id metrics-map score-result]}]
  (let [base   {:observed_at observed-at
                :table_id    table-id
                :scan_run_id scan-run-id}
        scalar (for [k metric-keys
                     :let [v (get metrics-map k)]
                     :when (some? v)]
                 (assoc base
                        :metric_name (str "health.metrics." (name k))
                        :value_num (double v)))
        comps  (for [[axis {:keys [score]}] (:components score-result)]
                 (assoc base
                        :metric_name (str "health.component." (name axis))
                        :value_num (double score)
                        :labels (->jsonb (-> (get-in score-result
                                                     [:components axis])
                                             (dissoc :score)))))
        compo  (assoc base
                      :metric_name "health.score"
                      :value_num (double (:score score-result))
                      :labels (->jsonb (:weights score-result)))]
    (concat scalar comps [compo])))

(defn write-health-metrics!
  "Persist a `lakeview.views/health-view` output as a fan of rows in the
   `metrics` table. Idempotent on the `(table_id, metric_name,
   observed_at)` PK so re-runs at the same instant overwrite cleanly."
  [ds {:keys [table-id scan-run-id health-view-result observed-at]}]
  (let [observed-at (or observed-at (now-utc))
        rows (metric-rows
              {:observed-at  observed-at
               :table-id     table-id
               :scan-run-id  scan-run-id
               :metrics-map  (:metrics health-view-result)
               :score-result (:health health-view-result)})
        sql  (str "INSERT INTO metrics "
                  "(observed_at, table_id, metric_name, scan_run_id, "
                  " value_num, labels) "
                  "VALUES (?, ?, ?, ?, ?, ?) "
                  "ON CONFLICT (table_id, metric_name, observed_at) "
                  "DO UPDATE SET value_num = EXCLUDED.value_num, "
                  "              labels = EXCLUDED.labels, "
                  "              scan_run_id = EXCLUDED.scan_run_id")]
    (jdbc/with-transaction [tx ds]
      (doseq [r rows]
        (jdbc/execute-one!
         tx
         [sql
          (:observed_at r) (:table_id r) (:metric_name r) (:scan_run_id r)
          (:value_num r) (or (:labels r) (->jsonb {}))])))
    {:rows-written (count rows)
     :observed-at observed-at}))

;; ---- snapshot timeline -----------------------------------------------

(def ^:private snapshot-allowed-operations
  "snapshots_operation_check (migration 002) whitelists these four
   Iceberg operations plus NULL. Anything else (e.g. an unrecognised
   value from a future spec) is coerced to NULL rather than failing the
   whole scan."
  #{"append" "overwrite" "delete" "replace"})

(defn- coerce-operation
  [op]
  (when (and op (snapshot-allowed-operations op)) op))

(defn- parse-committed-string
  "Best-effort parse of a `:committed_at` String. Trino's JDBC driver
   returns a Timestamp/Instant in production, but test fixtures and
   future engines may hand back any of three textual forms:
     - `2026-04-29T07:15:00Z`         (ISO_INSTANT)
     - `2026-04-29T07:15:00+00:00`    (ISO_OFFSET_DATE_TIME)
     - `2026-04-29 07:15:00`          (Postgres-text style, naive UTC)
   Returns nil when none of the three formats apply."
  ^OffsetDateTime [^String s]
  (or (try (OffsetDateTime/ofInstant (Instant/parse s) ZoneOffset/UTC)
           (catch Exception _ nil))
      (try (OffsetDateTime/parse s)
           (catch Exception _ nil))
      (try (-> (LocalDateTime/parse (str/replace s \space \T))
               (.atOffset ZoneOffset/UTC))
           (catch Exception _ nil))))

(defn- ->utc-offset
  "Coerce a `:committed_at` value into the OffsetDateTime that the
   `committed_at TIMESTAMPTZ` column expects, regardless of whether the
   JDBC driver handed back a String (test fixtures), Instant (Trino),
   OffsetDateTime, or java.sql.Timestamp."
  ^OffsetDateTime [v]
  (cond
    (nil? v) nil
    (instance? OffsetDateTime v) v
    (instance? Instant v)
    (OffsetDateTime/ofInstant ^Instant v ZoneOffset/UTC)
    (instance? java.sql.Timestamp v)
    (OffsetDateTime/ofInstant (.toInstant ^java.sql.Timestamp v) ZoneOffset/UTC)
    (string? v)
    (parse-committed-string v)))

(defn- ->iso-string
  "Render a time-like value to ISO-8601 UTC for storage in the JSONB
   summary. Non-time scalars pass through unchanged."
  [x]
  (cond
    (nil? x) nil
    (instance? Instant x) (str x)
    (instance? OffsetDateTime x)
    (.toString (.toInstant ^OffsetDateTime x))
    (instance? java.sql.Timestamp x)
    (str (.toInstant ^java.sql.Timestamp x))
    :else x))

(defn- normalize-summary
  "Snapshot rows from `snapshot-timeline-sql` may carry java.time values
   (Trino driver) or strings (test doubles). The `summary` JSONB column
   stores the row verbatim with timestamps stringified so jsonista can
   serialise without a custom JavaTimeModule."
  [row]
  (reduce-kv (fn [m k v] (assoc m k (->iso-string v))) {} row))

(defn upsert-snapshots!
  "Insert Iceberg snapshot rows for `table-id`. `rows` is the seq returned
   by `lakeview.sql.trino/snapshot-timeline-sql` after engine execution.
   Idempotent on (table_id, snapshot_id): re-running a scan over the
   same window is a no-op for already-recorded snapshots, satisfying the
   issue #54 acceptance criterion that two back-to-back scans do not
   duplicate rows.

   `summary` JSONB stores the row verbatim (snake_case keys, ISO-8601
   strings for timestamps). Break-out columns: `committed_at`,
   `operation`, `engine_name`, `schema_id`. Returns
   `{:rows-written N :rows-seen M :rows-skipped K}` where written counts
   the rows the ON CONFLICT clause actually inserted (a re-run reports 0)
   and skipped counts rows dropped because of missing/unparseable inputs.

   Skips rows whose `:committed_at` is missing or unparseable -- the
   column is NOT NULL and there is no useful interpretation for a
   timeline entry without a timestamp. Each skipped row is logged at
   WARN level and counted under `:rows-skipped` so partial-fixture
   issues surface instead of silently shrinking the timeline."
  [ds {:keys [table-id rows]}]
  (let [sql (str "INSERT INTO snapshots "
                 "  (table_id, snapshot_id, parent_snapshot_id, "
                 "   committed_at, operation, schema_id, engine_name, "
                 "   summary) "
                 "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                 "ON CONFLICT (table_id, snapshot_id) DO NOTHING "
                 "RETURNING id")
        n       (atom 0)
        seen    (atom 0)
        skipped (atom 0)]
    (jdbc/with-transaction [tx ds]
      (doseq [r rows]
        (swap! seen inc)
        (let [committed (->utc-offset (:committed_at r))
              snap-id   (:snapshot_id r)]
          (cond
            (nil? committed)
            (do (swap! skipped inc)
                (log/warnf "upsert-snapshots! skipping table=%s snapshot=%s: unparseable committed_at=%s"
                           table-id snap-id (pr-str (:committed_at r))))

            (nil? snap-id)
            (do (swap! skipped inc)
                (log/warnf "upsert-snapshots! skipping table=%s row=%s: missing snapshot_id"
                           table-id @seen))

            :else
            (let [res (jdbc/execute-one!
                       tx
                       [sql
                        table-id
                        (long snap-id)
                        (some-> (:parent_id r) long)
                        committed
                        (coerce-operation (:operation r))
                        (some-> (:schema_id r) int)
                        (:engine r)
                        (->jsonb (normalize-summary r))]
                       opts)]
              (when res (swap! n inc)))))))
    {:rows-written @n :rows-seen @seen :rows-skipped @skipped}))

(defn read-recent-snapshots
  "Fetch snapshot rows for a table within the last `days` days, ordered
   `committed_at DESC`. Returns rows in the engine-row shape consumed by
   `lakeview.timeline/analyze`:
     {:snapshot_id :parent_id :committed_at :operation
      :files_added :files_deleted :total_bytes_after :engine :schema_id}

   `:table-ref` is the `{:catalog :schema :table}` map; resolved via
   `find-table-id`. `:table-id` may be supplied to skip the lookup.
   Returns nil when the table is unknown, [] when known with no rows."
  [ds {:keys [table-ref table-id days] :or {days 30}}]
  (let [tid (or table-id
                (when-let [{:keys [catalog schema table]} table-ref]
                  (find-table-id ds (str catalog "." schema "." table))))]
    (when tid
      (let [rows (jdbc/execute!
                  ds
                  [(str "SELECT snapshot_id, parent_snapshot_id, "
                        "       committed_at, operation, schema_id, "
                        "       engine_name, summary "
                        "  FROM snapshots "
                        " WHERE table_id = ? "
                        "   AND committed_at > now() - make_interval(days => ?) "
                        " ORDER BY committed_at DESC")
                   tid (int days)]
                  opts)]
        (mapv
         (fn [{:keys [snapshot-id parent-snapshot-id committed-at
                      operation schema-id engine-name summary]}]
           (let [s (read-jsonb summary)]
             (assoc s
                    :snapshot_id  (some-> snapshot-id long)
                    :parent_id    (some-> parent-snapshot-id long)
                    ;; pgjdbc returns java.sql.Timestamp for TIMESTAMPTZ.
                    ;; (str ts) yields "2026-04-29 07:15:00.0" which the
                    ;; timeline parser cannot read; ->iso-string handles
                    ;; Timestamp / OffsetDateTime / Instant uniformly.
                    :committed_at (->iso-string committed-at)
                    :operation    operation
                    :schema_id    schema-id
                    :engine       engine-name)))
         rows)))))

(defn read-latest-health
  "Reconstruct the latest `health-view`-shaped map for a table, by
   pivoting the `metrics` rows back from the time-series store.

   Returns nil when no metrics exist for the table.

   `:table-ref` is the `{:catalog :schema :table}` map shape used in the
   API response; `find-table-id` needs the canonical
   `\"catalog.schema.name\"` string stored in `tables.table_ref`, so we
   compose it here.

   Output shape matches `docs/API.md` §4.1:
     {:table-ref ... :metrics {...} :health {...}
      :scan-id ... :committed-at <ISO-8601>}"
  [ds {:keys [table-ref] :as args}]
  (let [{:keys [catalog schema table]} table-ref
        table-id (or (:table-id args)
                     (find-table-id ds (str catalog "." schema "." table)))]
    (when table-id
      (let [;; latest observed_at for this table
            latest (-> (jdbc/execute-one!
                        ds
                        ["SELECT MAX(observed_at) AS observed_at
                            FROM metrics WHERE table_id = ?
                              AND metric_name LIKE 'health.%'"
                         table-id]
                        opts)
                       :observed-at)]
        (when latest
          (let [rows (jdbc/execute!
                      ds
                      ["SELECT metric_name, value_num, labels, scan_run_id
                          FROM metrics
                         WHERE table_id = ? AND observed_at = ?
                           AND metric_name LIKE 'health.%'"
                       table-id latest]
                      opts)
                composite (some #(when (= "health.score" (:metric-name %)) %) rows)
                metrics   (->> rows
                               (filter #(str/starts-with? (:metric-name %)
                                                          "health.metrics."))
                               (map (fn [{:keys [metric-name value-num]}]
                                      [(keyword (subs metric-name
                                                      (count "health.metrics.")))
                                       (long value-num)]))
                               (into {}))
                comps     (->> rows
                               (filter #(str/starts-with? (:metric-name %)
                                                          "health.component."))
                               (map (fn [{:keys [metric-name value-num labels]}]
                                      [(keyword (subs metric-name
                                                      (count "health.component.")))
                                       (assoc (read-jsonb labels)
                                              :score (long value-num))]))
                               (into {}))]
            (when composite
              {:table-ref    {:catalog catalog :schema schema :table table}
               :metrics      metrics
               :health       {:score   (long (:value-num composite))
                              :weights (read-jsonb (:labels composite))
                              :components comps}
               :scan-id      (:scan-run-id composite)
               :committed-at (str latest)})))))))
