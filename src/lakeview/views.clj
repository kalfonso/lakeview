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
  (:require [clojure.string :as str]
            [lakeview.engine :as engine]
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

(def ^:private trino->iceberg-token
  "Whole-token rewrites applied after the row→struct walk so the Schema
   tab speaks Iceberg vocabulary. Extend cautiously: every entry has to
   be safe to apply by whole-word substitution, never as a substring."
  {"varbinary" "binary"})

(defn- rewrite-trino-tokens
  "Replace Trino type identifiers with Iceberg-native names using
   `trino->iceberg-token`. Matches on word boundaries so identifiers
   like `varbinary_metadata` keep their `varbinary` prefix."
  [^String s]
  (reduce (fn [acc [trino iceberg]]
            (str/replace acc
                         (re-pattern (str "\\b" (java.util.regex.Pattern/quote trino) "\\b"))
                         iceberg))
          s
          trino->iceberg-token))

(defn- rewrite-trino-type
  "Convert Trino's `row(field type, ...)` syntax to Iceberg's
   `struct<...>` so the Schema tab speaks the same vocabulary as the
   rest of the product. Walks parentheses with a stack so only the
   parens opened by `row(` flip to `<>`; constructs like
   `timestamp(6) with time zone` and `decimal(10,2)` are left alone.
   Whole-token Trino->Iceberg renames (e.g. varbinary -> binary) run
   after the structural rewrite."
  [^String s]
  (when s
    (let [sb    (StringBuilder. (.length s))
          stack (java.util.ArrayDeque.)
          n     (.length s)]
      (loop [i 0]
        (if (>= i n)
          (rewrite-trino-tokens (.toString sb))
          (let [ch (.charAt s i)]
            (cond
              (and (or (= ch \r) (= ch \R))
                   (<= (+ i 4) n)
                   (.equalsIgnoreCase (.substring s i (+ i 4)) "row("))
              (do (.append sb "struct<")
                  (.push stack :struct)
                  (recur (+ i 4)))

              (= ch \()
              (do (.append sb \()
                  (.push stack :paren)
                  (recur (inc i)))

              (= ch \))
              (do (if (= :struct (.poll stack))
                    (.append sb \>)
                    (.append sb \)))
                  (recur (inc i)))

              :else
              (do (.append sb ch)
                  (recur (inc i))))))))))

(defn current-schema-view
  "Current-state field list for the Schema tab (issue #81).

   Reads Trino's `information_schema.columns` and projects rows into
   `{:fields [{:ordinal :name :type :required? :doc} ...]}`. Lighter
   than `schema-view`, which is the (future) per-snapshot evolution
   timeline. The current schema is enough to populate the Schema tab
   today; v2 metadata-walk path will add stable column IDs and per-
   schema diffs.

   `:required?` derives from `is_nullable`: NO -> true, YES -> false.
   Trino's `row(...)` is rewritten to Iceberg's `struct<...>` before
   the row reaches the UI."
  [eng table-ref]
  (let [rows (engine/execute-sql eng (trino/current-schema-sql table-ref))]
    {:table-ref table-ref
     :fields    (mapv (fn [r]
                        {:ordinal   (:ordinal_position r)
                         :name      (:column_name r)
                         :type      (rewrite-trino-type (:data_type r))
                         :required? (= "NO" (:is_nullable r))
                         :doc       (or (:comment r) "")})
                      rows)}))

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
