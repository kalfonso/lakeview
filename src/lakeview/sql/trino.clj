(ns lakeview.sql.trino
  "Trino-dialect SQL templates for Iceberg metadata views.

   Reference dialect for v1 query-engine polling per docs/DESIGN.md §7.3.
   Adapters for other engines (Snowflake, Athena, Spark) translate from these.

   Iceberg metadata views used:
     $files, $snapshots, $all_files, $manifests
   See https://iceberg.apache.org/docs/latest/spark-queries/#inspecting-tables")

(def ^:const small-file-threshold-bytes
  "Files below this size count toward small-file debt. 32 MiB matches the
   DESIGN.md health-score definition."
  33554432)

(defn- escape-ident
  "Escape an identifier string for inclusion inside a Trino quoted identifier.
   Per SQL standard and Trino docs, an embedded double-quote is doubled.
   Same convention works for Athena, Spark and Snowflake."
  ^String [^String s]
  (.replace s "\"" "\"\""))

(defn- qualify
  "Render a fully qualified Iceberg table reference for a metadata view.

   `view` is a metadata view name without the leading `$`. All three
   identifier parts are quoted and embedded double-quotes are escaped to
   block SQL identifier injection via catalog/schema/table values."
  [{:keys [catalog schema table]} view]
  (when (some nil? [catalog schema table])
    (throw (ex-info "catalog, schema, table are required"
                    {:catalog catalog :schema schema :table table})))
  (format "\"%s\".\"%s\".\"%s$%s\""
          (escape-ident catalog)
          (escape-ident schema)
          (escape-ident table)
          (escape-ident view)))

(defn table-health-sql
  "Aggregate file-level health stats for the current snapshot of a table.

   Returns one row: total_files, total_bytes, avg_file_size, p50_file_size,
   small_files, small_file_bytes, partition_count."
  [table-ref]
  (str
   "SELECT\n"
   "  COUNT(*) AS total_files,\n"
   "  COALESCE(SUM(file_size_in_bytes), 0) AS total_bytes,\n"
   "  COALESCE(AVG(file_size_in_bytes), 0) AS avg_file_size,\n"
   "  COALESCE(APPROX_PERCENTILE(file_size_in_bytes, 0.5), 0) AS p50_file_size,\n"
   "  SUM(CASE WHEN file_size_in_bytes < " small-file-threshold-bytes
   " THEN 1 ELSE 0 END) AS small_files,\n"
   "  SUM(CASE WHEN file_size_in_bytes < " small-file-threshold-bytes
   " THEN file_size_in_bytes ELSE 0 END) AS small_file_bytes,\n"
   "  COUNT(DISTINCT partition) AS partition_count\n"
   "FROM " (qualify table-ref "files") "\n"
   "WHERE content = 0"))

(defn snapshot-timeline-sql
  "Snapshot history for a table within the last `days` days, newest first.

   Uses `element_at` (null on missing key) over `summary['key']` (strict).
   Iceberg snapshot summaries omit keys that don't apply -- append-only
   commits have no `deleted-data-files`, Kafka Connect sinks don't set
   `engine-name` -- and strict subscript would fail the whole query."
  [table-ref days]
  (when-not (and (integer? days) (pos? days))
    (throw (ex-info "days must be a positive integer" {:days days})))
  (str
   "SELECT snapshot_id, parent_id, committed_at, operation,\n"
   ;; Trino's `$snapshots` metadata view does not expose a `schema_id`
   ;; column (verified via SHOW COLUMNS); reading it raises a parse
   ;; error before the query even reaches the engine. The schema-id
   ;; transitions list (API.md §4.2) is therefore empty in v1 -- a
   ;; v2 acquisition path that touches the Iceberg Java library can
   ;; populate it. Iceberg sometimes leaves the value in
   ;; summary['schema-id']; expose it through element_at so analytics
   ;; that DO get a value (e.g. spark commits) still benefit.
   "  CAST(element_at(summary, 'schema-id') AS BIGINT) AS schema_id,\n"
   "  element_at(summary, 'added-data-files') AS files_added,\n"
   "  element_at(summary, 'deleted-data-files') AS files_deleted,\n"
   "  element_at(summary, 'total-files-size') AS total_bytes_after,\n"
   "  element_at(summary, 'engine-name') AS engine\n"
   "FROM " (qualify table-ref "snapshots") "\n"
   "WHERE committed_at > CURRENT_TIMESTAMP - INTERVAL '" days "' DAY\n"
   "ORDER BY committed_at DESC"))

(defn current-storage-bytes-sql
  "Bytes referenced by the current snapshot."
  [table-ref]
  (str
   "SELECT COALESCE(SUM(file_size_in_bytes), 0) AS current_bytes\n"
   "FROM " (qualify table-ref "files") "\n"
   "WHERE content = 0"))

(defn all-referenced-bytes-sql
  "Bytes referenced across all retained snapshots (time-travel cost).

   Trino's Iceberg connector does NOT expose a `$all_files` /
   `$all_data_files` metadata view (Spark does, Trino does not -- see
   docs/connector-trino-review.md). The slice 1 implementation
   originally targeted `$all_data_files` and never ran end-to-end
   until the api integration test caught it.

   v1 fallback: derive the cumulative bytes added across the snapshot
   history from `$snapshots.summary['added-files-size']`. This sums
   the bytes added at each commit -- equal to total bytes ever
   stored in the table (assuming no orphan-file cleanup, which is
   v3+ scope per PRD non-goals). The gap between this and
   `current-snapshot-bytes` is the time-travel retention overhead."
  [table-ref]
  (str
   "SELECT COALESCE(SUM(CAST(summary['added-files-size'] AS BIGINT)), 0)\n"
   "         AS all_referenced_bytes,\n"
   "  COUNT(*) AS snapshot_count\n"
   "FROM " (qualify table-ref "snapshots")))

(defn latest-snapshot-added-bytes-sql
  "Bytes added by the newest snapshot only. Storage view 3 computes
   `time-travel-bytes` as
     SUM(added-files-size across all) - latest_added
   so a table with N snapshots reports the cumulative size of every
   commit EXCEPT the newest. The old definition
     all_referenced - current_bytes
   returned 0 for any append-only table (every file added is still
   referenced by the latest snapshot, so all_referenced == current).
   The new definition is non-zero for any table with >1 snapshot and
   represents `size of snapshot history` more usefully than strict
   on-disk time-travel cost (issue #79 follow-up)."
  [table-ref]
  (str
   "SELECT COALESCE(CAST(summary['added-files-size'] AS BIGINT), 0) AS latest_added\n"
   "FROM " (qualify table-ref "snapshots") "\n"
   "ORDER BY committed_at DESC\n"
   "LIMIT 1"))

(defn- escape-literal
  "Escape a value for inclusion inside a single-quoted SQL string
   literal. Doubles embedded single-quotes per SQL standard."
  ^String [^String s]
  (.replace s "'" "''"))

(defn current-schema-sql
  "Current schema field list from Trino's `information_schema.columns`.

   Returns one row per column with ordinal position, name, data type,
   nullability, and comment. Used by the Schema tab (issue #81 / PRD
   schema-evolution slice's current-state component).

   `table-ref.catalog` is the Trino-side catalog id (recovered by the
   API handler from `catalogs.config['trino_catalog']`). `information_
   schema` lives at the catalog root in Trino so the qualified name is
   `<catalog>.information_schema.columns`."
  [{:keys [catalog schema table] :as table-ref}]
  (when (some nil? [catalog schema table])
    (throw (ex-info "catalog, schema, table are required"
                    {:table-ref table-ref})))
  (str
   "SELECT ordinal_position, column_name, data_type, is_nullable,\n"
   "  COALESCE(comment, '') AS comment\n"
   "FROM \"" (escape-ident catalog) "\".information_schema.columns\n"
   "WHERE table_schema = '" (escape-literal schema) "'\n"
   "  AND table_name = '"   (escape-literal table)  "'\n"
   "ORDER BY ordinal_position"))

(defn file-format-sql
  "File-format breakdown for the current snapshot's data files. PRD
   storage view 3 calls out file-format breakdown as a v1 deliverable;
   codec breakdown (parquet/zstd vs parquet/snappy) is v2+ because
   Trino's `$files` view does not expose the codec column.

   Returns one row per format with the file count and total bytes."
  [table-ref]
  (str
   "SELECT file_format,\n"
   "  COUNT(*) AS files,\n"
   "  COALESCE(SUM(file_size_in_bytes), 0) AS bytes\n"
   "FROM " (qualify table-ref "files") "\n"
   "WHERE content = 0\n"
   "GROUP BY file_format\n"
   "ORDER BY bytes DESC"))

(defn partition-cost-sql
  "Top `limit` partitions by stored bytes for the current snapshot."
  [table-ref limit]
  (when-not (and (integer? limit) (pos? limit))
    (throw (ex-info "limit must be a positive integer" {:limit limit})))
  (str
   "SELECT partition,\n"
   "  COALESCE(SUM(file_size_in_bytes), 0) AS partition_bytes,\n"
   "  COALESCE(SUM(record_count), 0) AS partition_records,\n"
   "  COUNT(*) AS partition_files\n"
   "FROM " (qualify table-ref "files") "\n"
   "WHERE content = 0\n"
   "GROUP BY partition\n"
   "ORDER BY partition_bytes DESC\n"
   "LIMIT " limit))

(defn manifest-health-sql
  "Manifest counts and average data files per manifest."
  [table-ref]
  (str
   "SELECT COUNT(*) AS manifest_count,\n"
   "  COALESCE(SUM(length), 0) AS total_manifest_bytes,\n"
   "  COALESCE(AVG(added_data_files_count + existing_data_files_count), 0)\n"
   "    AS avg_files_per_manifest\n"
   "FROM " (qualify table-ref "manifests")))

(defn delete-file-count-sql
  "Counts of data files vs delete files for the current snapshot.

   `$files` exposes a `content` column: 0 = data, 1 = position deletes,
   2 = equality deletes. The health scorer needs both totals to compute
   the delete-burden component."
  [table-ref]
  (str
   "SELECT\n"
   "  SUM(CASE WHEN content = 0 THEN 1 ELSE 0 END) AS data_files,\n"
   "  SUM(CASE WHEN content > 0 THEN 1 ELSE 0 END) AS delete_files\n"
   "FROM " (qualify table-ref "files")))

(defn distinct-schema-ids-sql
  "Schema IDs observed across the snapshot history (oldest first).

   Trino's `$snapshots` view does not expose a top-level `schema_id`
   column; the value (when present) is carried in `summary['schema-id']`.
   Writers vary: Spark/Trino populate it on append/overwrite commits,
   Kafka Connect Iceberg sinks typically do not, in which case the
   result set is empty. Schema field details require an Iceberg-Java
   `loadTable` call; this query just enumerates the IDs."
  [table-ref]
  (str
   "SELECT DISTINCT TRY_CAST(element_at(summary, 'schema-id') AS INTEGER)"
   " AS schema_id\n"
   "FROM " (qualify table-ref "snapshots") "\n"
   "WHERE element_at(summary, 'schema-id') IS NOT NULL\n"
   "ORDER BY schema_id"))
