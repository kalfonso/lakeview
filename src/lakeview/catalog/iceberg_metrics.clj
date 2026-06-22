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
  (:import (org.apache.iceberg BlobMetadata DataFile FileContent ManifestContent
                               ManifestFile Snapshot StatisticsFile Table)))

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
      (let [idx (-> (* p (dec n)) double Math/round int)]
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

(defn- decode-bound
  "Decode a ByteBuffer column bound using the Iceberg Conversions utility.
   Uses runtime class loading to avoid AOT-compile-time class resolution.
   Returns a Java Comparable, or nil on failure (null inputs, unsupported type)."
  [ftype ^java.nio.ByteBuffer buf]
  (when (and ftype buf)
    (try (clojure.lang.Reflector/invokeStaticMethod
           "org.apache.iceberg.util.Conversions" "fromByteBuffer"
           (object-array [ftype buf]))
         (catch Exception _ nil))))

(defn- collect-data-files
  "Walk `table.newScan().planFiles()` once and collapse per-file rows
   into the metrics map + partition/format breakdowns + raw column
   statistics. One scan, one pass; the file iterator is closed afterwards."
  [^Table table small-threshold]
  (let [scan   (.newScan table)
        schema (.schema table)
        t0     (System/nanoTime)]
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
            !sizes          (volatile! (transient []))
            !col-stats      (volatile! (transient {}))
            !files-no-stats (volatile! 0)]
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
                                    (update :bytes + size))))))
            ;; Column statistics: accumulate per-field bounds, null counts, and
            ;; on-disk sizes from the manifest entry. Files with no lowerBounds
            ;; map (writer did not compute column stats) are counted separately.
            (let [lower-m (.lowerBounds df)]
              (if (or (nil? lower-m) (.isEmpty ^java.util.Map lower-m))
                (vswap! !files-no-stats inc)
                (let [upper-m (.upperBounds df)
                      null-m  (.nullValueCounts df)
                      val-m   (.valueCounts df)
                      size-m  (.columnSizes df)]
                  (doseq [e (seq lower-m)]
                    (let [col-id (key e)
                          lb     ^java.nio.ByteBuffer (val e)
                          ub     (when upper-m (.get upper-m col-id))
                          nc     (when null-m  (.get null-m  col-id))
                          vc     (when val-m   (.get val-m   col-id))
                          cs     (when size-m  (.get size-m  col-id))
                          field  (.findField schema (int col-id))
                          ftype  (when field (.type field))
                          dec-lo (decode-bound ftype lb)
                          dec-hi (decode-bound ftype (when ub ^java.nio.ByteBuffer ub))]
                      (vswap! !col-stats
                              (fn [m]
                                (let [row (get m col-id {:field-id          col-id
                                                          :files-with-bounds 0
                                                          :null-sum          0
                                                          :value-sum         0
                                                          :size-sum          0
                                                          :bound-pairs       []})]
                                  (assoc! m col-id
                                          (-> row
                                              (update :files-with-bounds inc)
                                              (update :null-sum  + (long (or nc 0)))
                                              (update :value-sum + (long (or vc 0)))
                                              (update :size-sum  + (long (or cs 0)))
                                              (cond-> (and dec-lo dec-hi)
                                                (update :bound-pairs conj [dec-lo dec-hi]))))))))))))))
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
           :file-size-buckets (mapv (fn [[k _]] (get buckets k)) size-buckets)
           :col-stats-raw     (vals (persistent! @!col-stats))
           :files-no-stats    (long @!files-no-stats)})))))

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

(defn- finalize-col-stats
  "Post-process the raw per-column accumulators from the manifest walk:
   compute coverage, null-%, overlap score, and global bounds strings.
   Drops `:bound-pairs` from the output to keep the wire payload bounded."
  [raw total-files]
  (mapv (fn [{:keys [field-id files-with-bounds null-sum value-sum
                     size-sum bound-pairs]}]
          (let [coverage  (if (pos? total-files)
                            (/ (double files-with-bounds) total-files)
                            0.0)
                null-pct  (if (pos? value-sum)
                            (/ (double null-sum) value-sum)
                            0.0)
                n         (count bound-pairs)
                sorted    (when (pos? n)
                            (try (vec (sort-by first
                                               (fn [^Comparable a ^Comparable b]
                                                 (.compareTo a b))
                                               bound-pairs))
                                 (catch Exception _ nil)))
                global-min (when sorted (some-> (ffirst sorted) str))
                ;; Single sweep: count overlapping consecutive pairs AND
                ;; track running max upper bound for global-max.
                [ov-count ^Comparable gmax]
                (when (and sorted (>= n 2))
                  (try
                    (reduce (fn [[ov ^Comparable mu] [^Comparable lo ^Comparable hi]]
                              [(if (<= (.compareTo lo mu) 0) (inc ov) ov)
                               (if (pos? (.compareTo hi mu)) hi mu)])
                            [0 (second (first sorted))]
                            (rest sorted))
                    (catch Exception _ nil)))
                overlap-score (when (and ov-count (>= n 2))
                                (/ (double ov-count) (dec n)))
                global-max    (some-> gmax str)]
            {:field-id          field-id
             :files-with-bounds files-with-bounds
             :null-sum          null-sum
             :value-sum         value-sum
             :size-sum          size-sum
             :coverage          coverage
             :null-pct          null-pct
             :overlap-score     overlap-score
             :global-min        global-min
             :global-max        global-max}))
        raw))

(defn- collect-puffin-stats
  "Read Puffin statistics files registered on `table` and return
   `{:files [...] :has-current? bool}`. Returns an empty result when
   the table has no statistics files or the SDK call fails."
  [^Table table current-snapshot-id]
  (try
    (let [stat-files (seq (.statisticsFiles table))]
      (if (nil? stat-files)
        {:files [] :has-current? false}
        {:files        (mapv (fn [^StatisticsFile sf]
                               {:snapshot-id (.snapshotId sf)
                                :path        (.path sf)
                                :size-bytes  (.fileSizeInBytes sf)
                                :current?    (= (.snapshotId sf) current-snapshot-id)
                                :blobs       (mapv (fn [^BlobMetadata b]
                                                     {:type   (.type b)
                                                      :fields (vec (.fields b))})
                                                   (.blobMetadata sf))})
                             stat-files)
         :has-current? (boolean (some #(= (.snapshotId %) current-snapshot-id)
                                      stat-files))}))
    (catch Exception _ {:files [] :has-current? false})))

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
         current-bytes (long (:total-bytes file-info))
         col-stats (finalize-col-stats (:col-stats-raw file-info)
                                       (:total-files file-info))
         puffin    (if current
                     (collect-puffin-stats table (.snapshotId current))
                     {:files [] :has-current? false})]
     {:latest-added-bytes (:latest-added-bytes s-info)
      :partitions         (:partitions file-info)
      :file-formats       (:file-formats file-info)
      :file-size-buckets  (:file-size-buckets file-info)
      :snapshots          (:snapshots s-info)
      :column-stats       col-stats
      :puffin-stats       puffin
      :files-no-stats     (or (:files-no-stats file-info) 0)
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
