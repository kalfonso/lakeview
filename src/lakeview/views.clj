(ns lakeview.views
  "Composes a CatalogAdapter, a QueryEngine and the SQL templates into
   the five PRD operational views.

   Each view function takes the engine + a table-ref (or seq of them) and
   returns a plain Clojure map ready for the REST API layer to serialize.
   Side effects are limited to `engine/execute-sql` calls; everything else
   is pure data transformation.

   View map: PRD §6.3
     1. table-health        -> health-view
     2. change-timeline     -> timeline-view
     3. storage-size        -> storage-view
     4. maintenance-debt    -> debt-view
     5. schema-evolution    -> schema-view"
  (:require [lakeview.engine :as engine]
            [lakeview.health :as health]
            [lakeview.catalog :as catalog]
            [lakeview.timeline :as timeline]
            [lakeview.sql.trino :as trino]))

(defn- one-row
  "Run `sql` and return the first row, or an empty map if no rows."
  [eng sql]
  (or (first (engine/execute-sql eng sql)) {}))

(defn- num0
  "Normalize a possibly-nil numeric value to 0."
  [x]
  (or x 0))

(defn- merge-metrics
  "Merge raw row maps from the metric queries into the keyword shape
   the health scorer expects. Source rows use snake_case; output uses
   kebab-case."
  [files-row delete-row manifest-row current-row referenced-row]
  {:total-files            (num0 (:total_files files-row))
   :small-files            (num0 (:small_files files-row))
   :total-bytes            (num0 (:total_bytes files-row))
   :small-file-bytes       (num0 (:small_file_bytes files-row))
   :partition-count        (num0 (:partition_count files-row))
   :avg-file-size          (num0 (:avg_file_size files-row))
   :p50-file-size          (num0 (:p50_file_size files-row))
   :data-files             (num0 (:data_files delete-row))
   :delete-files           (num0 (:delete_files delete-row))
   :manifest-count         (num0 (:manifest_count manifest-row))
   :avg-files-per-manifest (num0 (:avg_files_per_manifest manifest-row))
   :total-manifest-bytes   (num0 (:total_manifest_bytes manifest-row))
   :current-bytes          (num0 (:current_bytes current-row))
   :all-referenced-bytes   (num0 (:all_referenced_bytes referenced-row))
   :snapshot-count         (num0 (:snapshot_count referenced-row))})

(defn collect-metrics
  "Run the four metric queries against `eng` for `table-ref` and return
   the merged metrics map ready for the health scorer."
  [eng table-ref]
  (merge-metrics
   (one-row eng (trino/table-health-sql table-ref))
   (one-row eng (trino/delete-file-count-sql table-ref))
   (one-row eng (trino/manifest-health-sql table-ref))
   (one-row eng (trino/current-storage-bytes-sql table-ref))
   (one-row eng (trino/all-referenced-bytes-sql table-ref))))

(defn health-view
  "PRD view 1: table health.

   Returns {:table-ref :metrics :health} where :health is the scorer
   output (overall :score plus per-component breakdown)."
  [eng table-ref]
  (let [metrics (collect-metrics eng table-ref)]
    {:table-ref table-ref
     :metrics   metrics
     :health    (health/score-table metrics)}))

(defn timeline-view
  "PRD view 2: change timeline.

   Snapshot history for the last `days` days plus derived analytics:
   per-day churn, operation/engine mix, and schema-id transitions.
   Raw rows are returned newest-first under :snapshots so the UI can
   render either the timeline or the summary panels."
  [eng table-ref days]
  (let [rows (engine/execute-sql eng (trino/snapshot-timeline-sql table-ref days))]
    {:table-ref table-ref
     :days      days
     :snapshots rows
     :summary   (timeline/analyze rows)}))

(defn storage-view
  "PRD view 3: storage size inventory.

   Returns current vs all-referenced bytes, the byte-size of historical
   snapshot commits, top-N partitions by bytes, file-format breakdown
   for the current snapshot, and a derived bloat multiplier. Bytes
   only; dollar-cost attribution and codec breakdown stay deferred to
   v2+.

   `:time-travel-bytes` is cumulative `added-files-size` across all
   snapshots minus the latest snapshot's contribution -- the
   `size of snapshot history` (issue #79 follow-up). Strict on-disk
   time-travel cost (bytes you'd reclaim by expiring snapshots) needs
   manifest-walk data the query-engine path does not have; the v2
   direct-metadata-read path will compute it precisely."
  [eng table-ref top-partitions]
  (let [current     (one-row eng (trino/current-storage-bytes-sql table-ref))
        referenced  (one-row eng (trino/all-referenced-bytes-sql table-ref))
        latest      (one-row eng (trino/latest-snapshot-added-bytes-sql table-ref))
        cur-bytes   (num0 (:current_bytes current))
        all-bytes   (num0 (:all_referenced_bytes referenced))
        last-added  (num0 (:latest_added latest))
        formats     (engine/execute-sql eng (trino/file-format-sql table-ref))]
    {:table-ref            table-ref
     :current-bytes        cur-bytes
     :all-referenced-bytes all-bytes
     :time-travel-bytes    (max 0 (- all-bytes last-added))
     :bloat-multiplier     (if (zero? cur-bytes) 1.0 (/ all-bytes (double cur-bytes)))
     :snapshot-count       (num0 (:snapshot_count referenced))
     :partitions           (mapv
                            (fn [r]
                              ;; Trino returns the `partition` column
                              ;; as a `io.trino.jdbc.Row` tuple that
                              ;; Jackson cannot serialize. Coerce to
                              ;; a string -- the UI renders it as a
                              ;; mono label regardless of the internal
                              ;; tuple shape.
                              (update r :partition str))
                            (engine/execute-sql
                             eng
                             (trino/partition-cost-sql table-ref top-partitions)))
     :file-formats         (mapv (fn [r]
                                   {:file-format (:file_format r)
                                    :files       (num0 (:files r))
                                    :bytes       (num0 (:bytes r))})
                                 formats)}))

(defn debt-view
  "PRD view 4: maintenance-debt prioritization.

   Score every table-ref in `table-refs`, sort by lowest health score
   first. Caller may further trim to a top-N for UI display."
  [eng table-refs]
  (->> table-refs
       (map (fn [tr] {:table-ref tr :metrics (collect-metrics eng tr)}))
       health/rank-debt))

(defn current-schema-view
  "Current-state field list for the Schema tab (issue #81).

   Loads the table through the catalog adapter -- which goes via the
   Iceberg Java SDK -- so the field list and types come from the
   Iceberg metadata itself, not a query engine's vocabulary. Output:

     {:table-ref ...
      :schema-id N
      :fields    [{:id N :name S :type S :required? bool :doc S} ...]}

   `:id` is Iceberg's stable column id (survives renames). `:type` is
   an Iceberg-native string -- `struct<...>`, `list<T>`, `map<K, V>`,
   or a primitive like `binary` / `string` / `int` / `long` /
   `timestamptz`. See `lakeview.catalog.iceberg-schema/schema->map`."
  [cat table-ref]
  (assoc (catalog/load-table-schema cat table-ref)
         :table-ref table-ref))

(defn- snapshot-row-for-wire
  "Stringify the 64-bit snapshot/parent ids so they survive JavaScript's
   number precision (IEEE 754 doubles top out at 2^53). Iceberg ids
   regularly exceed that; without this the UI shows a truncated id
   that doesn't link back to the actual on-disk snapshot."
  [s]
  (cond-> s
    (:snapshot-id s) (update :snapshot-id str)
    (:parent-id s)   (update :parent-id str)))

(defn snapshots-view
  "Snapshots tab data (issue #86).

   Reads the table's snapshot list through the catalog adapter
   (Iceberg Java SDK -- no engine in the path) and returns
   `{:table-ref ...
     :current-snapshot-id S|nil
     :snapshots [{:snapshot-id :parent-id :committed-at-ms :operation
                  :schema-id :summary :current?} ...]}`.

   `:snapshot-id` and `:parent-id` are stringified before they leave
   this function so the UI does not lose precision when JS parses them.
   `:summary` is the verbatim Iceberg Snapshot summary map so the
   click-to-detail stat-card can render the key/value pairs without
   another roundtrip."
  [cat table-ref]
  {:table-ref           table-ref
   :current-snapshot-id (when-let [s (:snapshot-id (catalog/current-snapshot cat table-ref))]
                          (str s))
   :snapshots           (mapv snapshot-row-for-wire
                              (catalog/list-snapshots cat table-ref))})

(defn namespaces-view
  "Catalog-tree data for the sidebar (issue #87).

   Returns `{:catalog id :namespaces [{:name S :tables [S ...]} ...]}`,
   reading through the catalog adapter (Iceberg Java SDK). Single-level
   namespaces only -- hierarchical namespaces are a separate feature.
   Order of namespaces and tables mirrors the adapter's iteration order
   so the catalog's own sort preference flows through to the UI."
  [cat]
  {:catalog    (catalog/catalog-id cat)
   :namespaces (mapv (fn [ns-segments]
                       {:name   (last ns-segments)
                        :tables (mapv :table (catalog/list-tables cat ns-segments))})
                     (catalog/list-namespaces cat))})

(defn schema-view
  "PRD view 5: schema evolution.

   Distinct schema IDs observed in snapshot history (oldest first) plus
   the current schema metadata pointer from the catalog. Full per-schema
   diff requires Iceberg Java `loadTable` and is deferred to v2."
  [cat eng table-ref]
  (let [rows         (engine/execute-sql eng (trino/distinct-schema-ids-sql table-ref))
        schema-ids   (mapv :schema_id rows)
        current      (catalog/current-snapshot cat table-ref)
        current-meta (catalog/load-table-metadata cat table-ref)]
    {:table-ref         table-ref
     :schema-ids        schema-ids
     :current-schema-id (:schema-id current)
     :metadata-pointer  current-meta}))
