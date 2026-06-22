(ns lakeview.views
  "Composes a CatalogAdapter into the five PRD operational views.

   Each view function takes the adapter + a table-ref (or seq of them)
   and returns a plain Clojure map ready for the REST API layer to
   serialize. Side effects are limited to catalog protocol calls
   (Iceberg Java SDK underneath); everything else is pure data
   transformation.

   Trino + the parallel query-engine path are gone (issue #90). All
   metrics are derived from manifests/data files via the catalog
   adapter's `compute-table-stats` method, which feeds the existing
   health scorer, the storage panel, the debt ranking, and the
   timeline.

   View map: PRD §6.3
     1. table-health        -> health-view
     2. change-timeline     -> timeline-view
     3. storage-size        -> storage-view
     4. maintenance-debt    -> debt-view
     5. schema-evolution    -> schema-view / current-schema-view"
  (:require [clojure.string :as str]
            [lakeview.catalog :as catalog]
            [lakeview.health :as health]
            [lakeview.schema-evolution :as sch-evo]
            [lakeview.timeline :as timeline]))

(defn- num0
  "Normalize a possibly-nil numeric value to 0."
  [x]
  (or x 0))

(def ^:private metric-keys
  [:total-files :small-files :total-bytes :small-file-bytes
   :partition-count :avg-file-size :p50-file-size
   :data-files :delete-files
   :manifest-count :avg-files-per-manifest :total-manifest-bytes
   :current-bytes :all-referenced-bytes :snapshot-count])

(defn- normalize-metrics
  "Fill in default zeros for any metric the adapter didn't surface.
   Keeps the wire shape stable so the UI can rely on every key being
   numeric."
  [m]
  (reduce (fn [acc k]
            (if (contains? acc k) acc (assoc acc k 0)))
          (or m {})
          metric-keys))

(defn collect-metrics
  "Snapshot the metrics map for `table-ref` via the catalog adapter.
   Mirrors the shape the health scorer + debt ranker consume."
  [cat table-ref]
  (let [stats (catalog/compute-table-stats cat table-ref {})]
    (normalize-metrics (:metrics stats))))

(defn health-view
  "PRD view 1: table health.

   Returns {:table-ref :metrics :findings :file-size-buckets}.

   Issue #94 dropped the composite 0-100 score (it was misleading on
   small tables -- a fresh table with a handful of small files read
   as `40% healthy`). The new shape is a list of per-axis findings
   tagged with `:ok` / `:watch` / `:act` plus the file-size
   histogram so operators can see the distribution directly."
  [cat table-ref]
  (let [stats   (catalog/compute-table-stats cat table-ref {})
        metrics (normalize-metrics (:metrics stats))
        {:keys [findings]} (health/assess-table metrics)]
    {:table-ref         table-ref
     :metrics           metrics
     :findings          findings
     :file-size-buckets (or (:file-size-buckets stats) [])}))

(defn timeline-view
  "PRD view 2: change timeline.

   Snapshot history for the last `days` days plus derived analytics:
   per-day churn, operation/engine mix, and schema-id transitions.
   Raw rows are returned newest-first under `:snapshots` so the UI
   can render either the timeline or the summary panels.

   Snapshot rows are projected from the Iceberg summary map into the
   shape the timeline analyzer expects (issue #90 used to depend on
   `lakeview.sql.trino/snapshot-timeline-sql` for this projection;
   the keys below mirror that contract)."
  [cat table-ref days]
  (let [cutoff-ms (- (System/currentTimeMillis) (* (long days) 86400000))
        snaps (filter (fn [s] (>= (long (:committed-at-ms s)) cutoff-ms))
                      (catalog/list-snapshots cat table-ref))
        ->row (fn [s]
                (let [sum (:summary s)
                      get-long (fn [k] (some-> (get sum k) Long/parseLong))]
                  {:snapshot_id       (:snapshot-id s)
                   :parent_id         (:parent-id s)
                   :committed_at      (.toString (java.time.Instant/ofEpochMilli
                                                  (long (:committed-at-ms s))))
                   :operation         (:operation s)
                   :files_added       (get-long "added-data-files")
                   :files_deleted     (get-long "deleted-data-files")
                   :total_bytes_after (get-long "total-files-size")
                   :engine            (get sum "engine-name")
                   :schema_id         (:schema-id s)}))
        rows (mapv ->row snaps)]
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
   `size of snapshot history` (issue #79 follow-up)."
  [cat table-ref top-partitions]
  (let [stats      (catalog/compute-table-stats cat table-ref {})
        metrics    (:metrics stats)
        cur-bytes  (num0 (:current-bytes metrics))
        all-bytes  (num0 (:all-referenced-bytes metrics))
        last-added (num0 (:latest-added-bytes stats))]
    {:table-ref            table-ref
     :current-bytes        cur-bytes
     :all-referenced-bytes all-bytes
     :time-travel-bytes    (max 0 (- all-bytes last-added))
     :bloat-multiplier     (if (zero? cur-bytes) 1.0 (/ all-bytes (double cur-bytes)))
     :snapshot-count       (num0 (:snapshot-count metrics))
     :partitions           (vec (take top-partitions (:partitions stats)))
     :file-formats         (vec (:file-formats stats))}))

(def ^:private default-partitions-limit 10)

(defn partitions-view
  "Partitions tab data (issue #104 / mockup line 570).

   Returns the partition list sorted by partition key descending
   (most recent first for date-style partitions like `event_date=...`)
   with an optional substring search filter and a configurable limit.

   Output:
     {:table-ref ...
      :partitions       [{:partition :files :bytes :records} ...]
      :partition-count  N   ; total partitions across the table
      :filtered-count   N   ; after search, before limit
      :limit            N   ; applied limit (default 10)
      :search           S}  ; echo of the applied filter, \"\" when none

   `opts` accepts:
     :limit   default 10
     :search  case-insensitive substring filter on the partition key"
  [cat table-ref {:keys [limit search]}]
  (let [stats     (catalog/compute-table-stats cat table-ref {})
        all       (or (:partitions stats) [])
        sorted    (vec (sort-by :partition (fn [a b] (compare b a)) all))
        needle    (some-> search str/lower-case)
        filtered  (if (seq needle)
                    (filterv (fn [p]
                               (-> (or (:partition p) "")
                                   str/lower-case
                                   (str/includes? needle)))
                             sorted)
                    sorted)
        lim       (or limit default-partitions-limit)]
    {:table-ref       table-ref
     :partitions      (vec (take lim filtered))
     :partition-count (count all)
     :filtered-count  (count filtered)
     :limit           lim
     :search          (or search "")}))

(defn debt-view
  "PRD view 4: maintenance-debt prioritization.

   Rank `table-refs` by worst-axis severity first (:act > :watch >
   :ok), then by the number of :act-severity findings each table
   carries. Caller may further trim to a top-N for UI display."
  [cat table-refs]
  (->> table-refs
       (map (fn [tr] {:table-ref tr :metrics (collect-metrics cat tr)}))
       health/rank-debt))

(defn current-schema-view
  "Current-state field list for the Schema tab (issue #81).

   Loads the table through the catalog adapter (Iceberg Java SDK) so
   the field list and types come from the Iceberg metadata itself.
   Output:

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
   (Iceberg Java SDK) and returns
   `{:table-ref ...
     :current-snapshot-id S|nil
     :snapshots [{:snapshot-id :parent-id :committed-at-ms :operation
                  :schema-id :summary :current?} ...]}`."
  [cat table-ref]
  {:table-ref           table-ref
   :current-snapshot-id (when-let [s (:snapshot-id (catalog/current-snapshot cat table-ref))]
                          (str s))
   :snapshots           (mapv snapshot-row-for-wire
                              (catalog/list-snapshots cat table-ref))})

(defn namespaces-view
  "Catalog-tree data for the sidebar (issue #87).

   Returns `{:catalog id :namespaces [{:name S :tables [S ...]} ...]}`.
   Single-level namespaces only -- hierarchical namespaces are a
   separate feature. Order of namespaces and tables mirrors the
   adapter's iteration order so the catalog's own sort preference
   flows through to the UI."
  [cat]
  {:catalog    (catalog/catalog-id cat)
   :namespaces (mapv (fn [ns-segments]
                       {:name   (last ns-segments)
                        :tables (mapv :table (catalog/list-tables cat ns-segments))})
                     (catalog/list-namespaces cat))})

(defn info-view
  "PRD addendum (#100): Table-info tab data.

   Pulls every iceberg-side field the Table-metadata pane needs from
   `load-table-metadata` (uuid, format-version, location, sort-order,
   current snapshot id) and the orphan-files rollup from
   `detect-orphan-files`. `:catalog-type` flows in from the caller --
   it lives on the catalog row, not the iceberg table.

   Output:
     {:table-ref ...
      :metadata {:uuid :format-version :location :sort-order
                 :current-snapshot-id :catalog-type
                 :partition-spec-id :sort-order-id
                 :metadata-location}
      :orphans  {:supported? bool :total-files N :total-bytes N
                 :older-than-days N :location S
                 :partitions [...] :files [...] :notes [...]}}"
  [cat catalog-type table-ref opts]
  (let [meta (catalog/load-table-metadata cat table-ref)
        orph (catalog/detect-orphan-files cat table-ref opts)]
    {:table-ref table-ref
     :metadata  (-> (select-keys meta
                                 [:uuid :format-version :location :sort-order
                                  :current-snapshot-id :partition-spec-id
                                  :sort-order-id :metadata-location])
                    (assoc :catalog-type catalog-type))
     :orphans   orph}))

(defn evolution-view
  "PRD view 5 (issue #97): schema evolution timeline.

   Loads every historical schema known to the table via the catalog
   adapter and diffs adjacent pairs by stable column id. Returns:

     {:table-ref ...
      :schemas   [{:schema-id N :committed-at-ms M|nil
                   :committed-at ISO|nil :field-count N} ...]
      :changes   [{:schema-id N :committed-at-ms M|nil :committed-at S|nil
                   :kind \"add\"|\"drop\"|\"rename\"|\"type\"
                   :field S :detail S
                   :from-type S|nil :to-type S|nil :column-id N} ...]
      :totals    {:schema-count N :change-count N}}

   `:committed-at-ms` for each schema/change is the earliest snapshot
   timestamp at which that schema-id appears -- i.e. when the schema
   evolution was visible to readers. Nil when no snapshot references
   the schema yet (rare: a CREATE without any commit)."
  [cat table-ref]
  (let [schemas   (catalog/list-schemas cat table-ref)
        snapshots (catalog/list-snapshots cat table-ref)]
    (assoc (sch-evo/evolution-view-payload schemas snapshots)
           :table-ref table-ref)))

(defn statistics-view
  "Statistics tab: column-level statistics, Puffin/NDV presence, and
   bounds-overlap analysis for query troubleshooting.

   Output:
     {:table-ref    ...
      :total-files  N
      :files-no-stats N
      :column-stats [{:field-id :name :type :files-with-bounds :coverage
                      :null-sum :value-sum :null-pct :size-sum
                      :overlap-score :global-min :global-max} ...]
      :puffin       {:files [...] :has-current? bool}
      :findings     [{:axis :severity :headline :detail :metric} ...]}"
  [cat table-ref]
  (let [stats      (catalog/compute-table-stats cat table-ref {})
        col-raw    (or (:column-stats stats) [])
        puffin     (or (:puffin-stats stats) {:files [] :has-current? false})
        total      (or (get-in stats [:metrics :total-files]) 0)
        no-stats   (or (:files-no-stats stats) 0)
        schema     (catalog/load-table-schema cat table-ref)
        field-map  (into {} (map (fn [f] [(:id f) f]) (:fields schema)))
        col-stats  (mapv (fn [raw]
                           (let [f (get field-map (:field-id raw) {})]
                             (assoc raw
                                    :name     (or (:name f) (str "id=" (:field-id raw)))
                                    :type     (or (:type f) "unknown")
                                    :required? (boolean (:required? f)))))
                         col-raw)
        {:keys [findings]} (health/assess-statistics
                            {:column-stats  col-stats
                             :puffin        puffin
                             :total-files   total
                             :files-no-stats no-stats})]
    {:table-ref      table-ref
     :total-files    total
     :files-no-stats no-stats
     :column-stats   col-stats
     :puffin         puffin
     :findings       findings}))

(defn schema-view
  "PRD view 5: schema evolution (legacy).

   Distinct schema IDs observed in snapshot history (oldest first) plus
   the current schema metadata pointer from the catalog. Full per-schema
   diff requires Iceberg Java `loadTable` and is deferred to v2.

   Pre-issue-#90 this called a Trino-side `distinct-schema-ids-sql`;
   it now derives the list from the same snapshot stream the Snapshots
   tab uses."
  [cat table-ref]
  (let [snaps        (catalog/list-snapshots cat table-ref)
        ;; Distinct schema-ids, ordered by earliest committed_at.
        seen         (sort-by val
                              (reduce (fn [m s]
                                        (let [sid (:schema-id s)]
                                          (cond
                                            (nil? sid)        m
                                            (contains? m sid) m
                                            :else
                                            (assoc m sid (:committed-at-ms s)))))
                                      {}
                                      (sort-by :committed-at-ms snaps)))
        schema-ids   (mapv first seen)
        current      (catalog/current-snapshot cat table-ref)
        current-meta (catalog/load-table-metadata cat table-ref)]
    {:table-ref         table-ref
     :schema-ids        schema-ids
     :current-schema-id (:schema-id current)
     :metadata-pointer  current-meta}))
