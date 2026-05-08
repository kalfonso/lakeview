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

   Storage layout: per `resources/migrations/00{1..3}-*.sql`. Health
   metrics are stored one-row-per-(table_id, metric_name, observed_at)
   in the `metrics` table; the scanner expands a single
   `lakeview.views/health-view` result into ~20 metric rows under a
   stable `metric_name` namespace (e.g. `health.score`,
   `health.metrics.total-files`)."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [jsonista.core :as json])
  (:import (java.time Instant OffsetDateTime ZoneOffset)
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

;; ---- snapshots (timeline; issue #54) ----------------------------------

(defn- ->long
  "Coerce a numeric-looking value (string or number) to a Long, or nil
   when the value is missing or unparseable. Trino returns the
   `summary['added-data-files']` extracts as varchar, so the SQL row
   shape is heterogeneous."
  [v]
  (cond
    (nil? v)         nil
    (number? v)      (long v)
    (string? v)      (try (Long/parseLong v) (catch Exception _ nil))
    :else            nil))

(defn- ->offset-dt ^java.time.OffsetDateTime [v]
  (cond
    (instance? java.time.OffsetDateTime v) v
    (instance? java.sql.Timestamp v) (.atOffset (.toInstant ^java.sql.Timestamp v)
                                                ZoneOffset/UTC)
    (string? v) (java.time.OffsetDateTime/parse v)
    :else nil))

(defn upsert-snapshots!
  "Batch-insert snapshot rows for a table. Idempotent on
   `(table_id, snapshot_id)` -- the existing
   `snapshots_table_snapshot_unique` constraint dedupes silently via
   ON CONFLICT DO NOTHING.

   `:rows` is a seq of maps in the engine's snake-case shape (see
   `lakeview.sql.trino/snapshot-timeline-sql`):
     :snapshot_id :parent_id :committed_at :operation
     :files_added :files_deleted :total_bytes_after :engine

   Returns `{:inserted N}` -- the count of rows the INSERT actually
   accepted (skipped duplicates do not count)."
  [ds {:keys [table-id rows]}]
  (if (or (nil? table-id) (empty? rows))
    {:inserted 0}
    (let [params (mapv (fn [r]
                         [table-id
                          (->long (:snapshot_id r))
                          (->long (:parent_id r))
                          (->offset-dt (:committed_at r))
                          (:operation r)
                          (->long (:schema_id r))
                          (->jsonb r)
                          (:engine r)])
                       rows)
          values (str/join "," (repeat (count params) "(?,?,?,?,?,?,?,?)"))
          flat   (reduce into [] params)
          result (jdbc/execute!
                  ds
                  (into [(str "INSERT INTO snapshots
                                 (table_id, snapshot_id, parent_snapshot_id,
                                  committed_at, operation, schema_id,
                                  summary, engine_name)
                               VALUES " values "
                               ON CONFLICT (table_id, snapshot_id) DO NOTHING
                               RETURNING id")]
                        flat))]
      {:inserted (count result)})))

(defn read-recent-snapshots
  "Read snapshot rows for a table within the last `:days` days,
   newest committed_at first. Returns the persisted shape:
     {:snapshot-id :parent-snapshot-id :committed-at :operation
      :schema-id :engine-name :summary <map>}"
  [ds {:keys [table-id days]}]
  (when (and table-id (pos-int? days))
    (let [rows (jdbc/execute!
                ds
                ["SELECT snapshot_id, parent_snapshot_id, committed_at,
                         operation, schema_id, engine_name, summary
                    FROM snapshots
                   WHERE table_id = ?
                     AND committed_at > now() - (? || ' day')::interval
                   ORDER BY committed_at DESC"
                 table-id (str days)]
                opts)]
      (mapv (fn [r] (update r :summary read-jsonb)) rows))))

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

(def ^:private valid-trend-buckets
  "Safelist for the `date_trunc(field, ...)` argument. Bound here so
   we reject obvious garbage early even though Postgres binds the
   field as a parameter."
  #{"hour" "day" "week" "month"})

(defn read-health-trend
  "Read time-series metric points for a table over a window starting
   at `:since`. Used by the 30-day trend panel (issue #74).

   Args:
     :table-id      BIGINT, the row in `tables`.
     :metric-names  seq of string metric names to fetch (e.g.
                    [\"health.score\" \"health.metrics.small-files\"]).
                    Empty/nil seq returns an empty map.
     :since         OffsetDateTime; only points at or after this
                    timestamp are returned.
     :bucket        optional string in #{\"hour\" \"day\" \"week\" \"month\"}.
                    When set, observed_at is `date_trunc(<bucket>, ...)`
                    and value_num is the LAST observation in each
                    bucket (Postgres `DISTINCT ON`). LAST beats AVG
                    here because monotonic counters (small-files,
                    snapshots, total-bytes) read as a dip-and-climb
                    when averaged across a partial day. Without
                    `:bucket` raw points are returned.

   Returns a map of {metric-name [{:observed-at <ts> :value-num <number>}
                                  ...]} where each per-metric vector is
   sorted ascending by observed_at."
  [ds {:keys [table-id metric-names since bucket]}]
  (when (and bucket (not (contains? valid-trend-buckets bucket)))
    (throw (ex-info (str "invalid bucket: " (pr-str bucket))
                    {:bucket bucket :allowed valid-trend-buckets})))
  (if (or (nil? table-id) (empty? metric-names))
    {}
    (let [placeholders (str/join "," (repeat (count metric-names) "?"))
          ;; Bucket interpolation: Postgres cannot recognise that two
          ;; `date_trunc(?, ...)` placeholders bind the same field, so
          ;; the SELECT/GROUP BY expressions disagree and the query
          ;; fails with "column must appear in the GROUP BY clause".
          ;; Inline the bucket text directly; injection is blocked by
          ;; the `valid-trend-buckets` safelist check above.
          truncated (when bucket (str "date_trunc('" bucket "', observed_at)"))
          sql (if bucket
                ;; DISTINCT ON (metric_name, bucket) keeps the first
                ;; row per group given the ORDER BY. Sorting
                ;; observed_at DESC inside each bucket means we keep
                ;; the latest scan -- the value the user expects to
                ;; see in `.spark-cur` for monotonic counters.
                (str "SELECT bucket AS observed_at, metric_name, value_num
                        FROM (
                          SELECT DISTINCT ON (metric_name, " truncated ")
                                 metric_name,
                                 " truncated " AS bucket,
                                 value_num,
                                 observed_at
                            FROM metrics
                           WHERE table_id = ?
                             AND observed_at >= ?
                             AND metric_name IN (" placeholders ")
                           ORDER BY metric_name, " truncated ", observed_at DESC
                        ) t
                       ORDER BY metric_name, bucket ASC")
                (str "SELECT metric_name, observed_at, value_num
                        FROM metrics
                       WHERE table_id = ?
                         AND observed_at >= ?
                         AND metric_name IN (" placeholders ")
                       ORDER BY metric_name, observed_at ASC"))
          params (into [sql table-id since] metric-names)
          rows (jdbc/execute! ds params opts)]
      (->> rows
           (group-by :metric-name)
           (reduce-kv (fn [acc k vs]
                        (assoc acc k (mapv #(select-keys % [:observed-at :value-num])
                                           vs)))
                      {})))))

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
