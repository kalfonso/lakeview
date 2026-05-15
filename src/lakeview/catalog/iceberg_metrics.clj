(ns lakeview.catalog.iceberg-metrics
  "Compute the operational metrics the five PRD views need straight off
   an Iceberg `Table` (DESIGN.md option 1, direct metadata read).

   This used to live across a query-engine protocol + per-engine SQL
   templates (`lakeview.engine` + `lakeview.sql.trino`); issue #90
   replaced that path with the Iceberg Java SDK so a single code path
   feeds every view and the customer no longer needs to run Trino
   for LakeView to work.

   The output map is shaped for the existing health scorer and the
   storage/debt/timeline views:

     {:metrics              {:total-files :small-files :total-bytes
                             :small-file-bytes :partition-count
                             :avg-file-size :p50-file-size
                             :data-files :delete-files
                             :manifest-count :avg-files-per-manifest
                             :total-manifest-bytes :current-bytes
                             :all-referenced-bytes :snapshot-count}
      :latest-added-bytes   long
      :partitions           [{:partition :files :bytes :records} ...]
      :file-formats         [{:file-format :files :bytes} ...]
      :snapshots            [{:snapshot-id :parent-id :committed-at-ms
                              :operation :schema-id :summary :current?}
                             ...]}"
  (:import (org.apache.iceberg DataFile FileContent ManifestContent
                               ManifestFile Snapshot Table)))

(set! *warn-on-reflection* true)

(def ^:private default-small-file-threshold-bytes 33554432) ; 32 MiB

(def ^:private size-buckets
  "Histogram buckets for file-size distribution. Each entry is
   `[label upper-bound-exclusive]`; the last bucket catches everything
   `:large+` and above.

   Boundary rationale:
     :tiny    < 1 MiB         the truly fragmented case
     :small   1 MiB .. 32 MiB the rest of the small-file band (PRD glossary)
     :medium  32 MiB .. 128   compaction not strictly needed
     :large   128 MiB .. 512  the v2/Spark target sweet spot
     :huge    >= 512 MiB      potentially over-sized but rarely a problem"
  [[:tiny   1048576]      ; 1 MiB
   [:small  33554432]     ; 32 MiB
   [:medium 134217728]    ; 128 MiB
   [:large  536870912]    ; 512 MiB
   [:huge   Long/MAX_VALUE]])

(defn- bucket-for [^long size]
  (some (fn [[label upper]] (when (< size upper) label)) size-buckets))

(defn- summary-long [^Snapshot s ^String k]
  (when-let [v (.get (.summary s) k)]
    (try (Long/parseLong v) (catch Exception _ 0))))

(defn- p50 [sizes]
  ;; Simple median over the in-memory file-size list; v1 tables in scope
  ;; cap at a few thousand files. Caller filters out zero-byte entries.
  (if (empty? sizes)
    0
    (let [sorted (vec (sort sizes))]
      (nth sorted (quot (count sorted) 2)))))

(defn- percentile [^doubles sorted-arr p]
  ;; Linear-interpolation-free percentile (nearest-rank) suitable for
  ;; the smallish partition counts v1 sees. Returns 0 when empty.
  (let [n (alength sorted-arr)]
    (if (zero? n)
      0
      (let [idx (-> (* p (dec n)) Math/round int)]
        (aget sorted-arr (max 0 (min (dec n) idx)))))))

(defn- files-per-partition-stats
  "p50/p95/max files-per-partition. Computed from the per-partition
   rollup; empty -> all zeros."
  [partitions]
  (if (empty? partitions)
    {:p50 0 :p95 0 :max 0}
    (let [counts (->> partitions (map :files) (mapv long) sort double-array)
          maxv   (aget counts (dec (alength counts)))]
      {:p50 (long (percentile counts 0.5))
       :p95 (long (percentile counts 0.95))
       :max (long maxv)})))

(defn- partition-key
  "Render the partition struct of `df` as `transform_field=value` per
   `PartitionSpec.partitionToPath`. v1 supports a single-level partition
   spec only; multi-field specs render as `a=v1/b=v2`."
  ^String [^Table table ^DataFile df]
  (-> table (.spec) (.partitionToPath (.partition df))))

(defn- collect-data-files
  "Walk `table.newScan().planFiles()` once and collapse per-file rows
   into the metrics map + partition/format breakdowns. One scan, one
   pass; the file iterator is closed afterwards."
  [^Table table small-threshold]
  (let [scan (.newScan table)
        t0   (System/nanoTime)]
    (with-open [tasks (.planFiles scan)]
      (let [it (.iterator tasks)
            !total-files (volatile! 0)
            !total-bytes (volatile! 0)
            !small-files (volatile! 0)
            !small-bytes (volatile! 0)
            !partitions  (volatile! (transient {}))
            !formats     (volatile! (transient {}))
            !buckets     (volatile! (transient
                                     (into {} (for [[k _] size-buckets]
                                                [k {:bucket k :files 0 :bytes 0}]))))
            !sizes       (volatile! (transient []))]
        (while (.hasNext it)
          (let [^org.apache.iceberg.FileScanTask task (.next it)
                ^DataFile df (.file task)
                size (.fileSizeInBytes df)
                records (.recordCount df)
                pkey  (partition-key table df)
                fmt   (str (.format df))]
            (vswap! !total-files inc)
            (vswap! !total-bytes + size)
            (when (< size small-threshold)
              (vswap! !small-files inc)
              (vswap! !small-bytes + size))
            (vswap! !sizes conj! size)
            (vswap! !partitions
                    (fn [m]
                      (let [row (get m pkey {:partition pkey :files 0 :bytes 0 :records 0})]
                        (assoc! m pkey
                                (-> row
                                    (update :files inc)
                                    (update :bytes + size)
                                    (update :records + records))))))
            (vswap! !formats
                    (fn [m]
                      (let [row (get m fmt {:file-format fmt :files 0 :bytes 0})]
                        (assoc! m fmt
                                (-> row
                                    (update :files inc)
                                    (update :bytes + size))))))
            (vswap! !buckets
                    (fn [m]
                      (let [b   (bucket-for size)
                            row (get m b)]
                        (assoc! m b
                                (-> row
                                    (update :files inc)
                                    (update :bytes + size))))))))
        (let [total-files (long @!total-files)
              total-bytes (long @!total-bytes)
              sizes       (persistent! @!sizes)
              parts       (persistent! @!partitions)
              fmts        (persistent! @!formats)
              buckets     (persistent! @!buckets)
              part-rows   (vec (sort-by (fn [p] (- ^long (:bytes p))) (vals parts)))
              plan-ms     (long (Math/round (/ (- (System/nanoTime) t0) 1000000.0)))]
          {:total-files       total-files
           :total-bytes       total-bytes
           :small-files       (long @!small-files)
           :small-file-bytes  (long @!small-bytes)
           :partition-count   (count parts)
           :avg-file-size     (if (pos? total-files)
                                (long (/ total-bytes total-files))
                                0)
           :p50-file-size     (p50 sizes)
           :partitions        part-rows
           :files-per-partition (files-per-partition-stats part-rows)
           :plan-files-ms     plan-ms
           :file-formats      (vec (sort-by (fn [f] (- ^long (:bytes f))) (vals fmts)))
           :file-size-buckets (mapv (fn [[k _]] (get buckets k)) size-buckets)})))))

(defn- manifests-info
  "Walk the current snapshot's manifests once to produce manifest count,
   average files-per-manifest, total manifest bytes, plus the
   data-vs-delete file split that the delete-burden health component
   needs."
  [^Table table ^Snapshot current io]
  (if (nil? current)
    {:manifest-count 0 :total-manifest-bytes 0 :avg-files-per-manifest 0.0
     :data-files 0 :delete-files 0}
    (let [all (.allManifests current io)
          n   (count all)]
      (loop [i 0
             total-bytes 0
             files-sum 0
             data-files 0
             delete-files 0]
        (if (>= i n)
          {:manifest-count         n
           :total-manifest-bytes   (long total-bytes)
           :avg-files-per-manifest (if (pos? n) (double (/ files-sum n)) 0.0)
           :data-files             (long data-files)
           :delete-files           (long delete-files)}
          (let [^ManifestFile m (.get ^java.util.List all (int i))
                added            (or (.addedFilesCount m) 0)
                existing         (or (.existingFilesCount m) 0)
                files            (+ (int added) (int existing))
                is-delete?       (= ManifestContent/DELETES (.content m))]
            (recur (inc i)
                   (+ total-bytes (.length m))
                   (+ files-sum files)
                   (if is-delete? data-files (+ data-files files))
                   (if is-delete? (+ delete-files files) delete-files))))))))

(defn- snapshots-info
  "Project the table's full snapshot list (newest first) plus aggregate
   stats. `all-referenced-bytes` is the cumulative `added-files-size`
   across snapshots (a query-engine-equivalent of `$all_files` SUM);
   `latest-added-bytes` is what the current snapshot contributed."
  [^Table table ^Snapshot current]
  (let [current-id (when current (.snapshotId current))
        all (vec (.snapshots table))
        rows (mapv (fn [^Snapshot s]
                     (let [parent (.parentId s)]
                       {:snapshot-id     (.snapshotId s)
                        :parent-id       (when parent (long parent))
                        :committed-at-ms (.timestampMillis s)
                        :operation       (.operation s)
                        :schema-id       (when-let [sid (.schemaId s)] (int sid))
                        :summary         (into {} (.summary s))
                        :current?        (= (.snapshotId s) current-id)}))
                   all)
        all-referenced (reduce + 0
                              (keep #(summary-long % "added-files-size") all))]
    {:snapshots          (vec (sort-by :committed-at-ms (fn [a b] (compare b a)) rows))
     :snapshot-count     (count all)
     :all-referenced-bytes (long all-referenced)
     :latest-added-bytes (or (when current (summary-long current "added-files-size")) 0)}))

(defn table->stats
  "Compute the full stats bundle for an Iceberg `Table`. `opts` accepts
   `:small-file-threshold-bytes` (default 32 MiB per the glossary)."
  ([^Table table]
   (table->stats table {}))
  ([^Table table {:keys [small-file-threshold-bytes]
                  :or   {small-file-threshold-bytes default-small-file-threshold-bytes}}]
   (let [current (.currentSnapshot table)
         io      (.io table)
         file-info (collect-data-files table small-file-threshold-bytes)
         m-info  (manifests-info table current io)
         s-info  (snapshots-info table current)
         current-bytes (long (:total-bytes file-info))]
     {:latest-added-bytes (:latest-added-bytes s-info)
      :partitions         (:partitions file-info)
      :file-formats       (:file-formats file-info)
      :file-size-buckets  (:file-size-buckets file-info)
      :snapshots          (:snapshots s-info)
      :metrics
      {:total-files            (:total-files file-info)
       :small-files            (:small-files file-info)
       :total-bytes            (:total-bytes file-info)
       :small-file-bytes       (:small-file-bytes file-info)
       :partition-count        (:partition-count file-info)
       :files-per-partition    (:files-per-partition file-info)
       :plan-files-ms          (:plan-files-ms file-info)
       :avg-file-size          (:avg-file-size file-info)
       :p50-file-size          (:p50-file-size file-info)
       :data-files             (:data-files m-info)
       :delete-files           (:delete-files m-info)
       :manifest-count         (:manifest-count m-info)
       :avg-files-per-manifest (:avg-files-per-manifest m-info)
       :total-manifest-bytes   (:total-manifest-bytes m-info)
       :current-bytes          current-bytes
       :all-referenced-bytes   (:all-referenced-bytes s-info)
       :snapshot-count         (:snapshot-count s-info)}})))
