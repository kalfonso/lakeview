(ns lakeview.health
  "Findings model for the table-health view (PRD view 1, post-#94).

   Issue #94 dropped the composite 0-100 health score: a single
   weighted number obscures which axis is driving the rating. A table
   with 6 small files out of 6 (a v1 sink that just started writing)
   scored 40/100 -- the operator's first reaction was \"my table is
   60% broken\", which isn't useful. The new shape is a list of
   per-axis findings, each tagged with a severity, a human-readable
   headline, and the raw metric that produced it.

   Severity:
     :ok    -- nothing to do
     :watch -- worth monitoring; ratio is non-trivial but not yet
               compaction-grade
     :act   -- compaction / expiry / maintenance is overdue

   The findings function is intentionally pure data -- no I/O, no
   time, trivially testable, trivially re-runnable on historical
   snapshot metrics.")

(defn- nonneg
  "Coerce a metric to a non-negative number. Negative inputs leak into
   ratios as negatives and read as wrong on the UI; treat them as zero."
  [x]
  (max 0 (or x 0)))

(defn- severity-from-thresholds
  "Severity from a `[watch-threshold act-threshold]` pair where higher
   metric == worse."
  [metric watch act]
  (cond
    (>= metric act) :act
    (>= metric watch) :watch
    :else :ok))

(defn- format-percent [r]
  (str (Math/round (* 100.0 (double r))) "%"))

;; Below-noise-floor cutoffs. A table with <100 files or <1 GiB does
;; not have a query-performance small-file problem regardless of ratio.
;; Above the floor, severity is driven by the per-partition fan-out
;; (which determines planning latency + per-file open cost on the
;; partitions queries actually hit) plus the legacy ratio rule for
;; large under-32MiB tables that are still uniformly small.
(def ^:private noise-floor-files 100)
(def ^:private noise-floor-bytes 1073741824) ; 1 GiB

(defn small-files-finding
  "Severity:
     total-files < 100 OR total-bytes < 1 GiB  -> :ok (below noise floor)
     files-per-partition p95 >= 500            -> :act
     files-per-partition p95 >= 100            -> :watch
     ratio >= 0.8 AND total-files >= 1000      -> :act
     ratio >= 0.5                              -> :watch
     else                                      -> :ok

   Headline reports the operative number: the noise-floor message for
   trivial tables, the worst-partition file count for real ones.
   `:metric` carries the raw inputs so the UI can render whichever
   number suits the operator.

   The PRD glossary pins the small-file threshold at 32 MiB; the
   compaction target here is 256 MiB (Spark's default, also Glue
   auto-optimize)."
  [{:keys [small-files total-files total-bytes files-per-partition
           plan-files-ms]
    :or   {small-files 0 total-files 0 total-bytes 0}}]
  (let [small (nonneg small-files)
        total (nonneg total-files)
        bytes (nonneg total-bytes)
        ratio (if (zero? total) 0.0 (/ small (double total)))
        p95   (or (:p95 files-per-partition) 0)
        maxv  (or (:max files-per-partition) 0)
        target-bytes 268435456 ; 256 MiB
        projected   (max 1 (long (Math/ceil (/ bytes (double target-bytes)))))
        below-floor? (or (< total noise-floor-files)
                         (< bytes noise-floor-bytes))
        severity (cond
                   below-floor?                           :ok
                   (>= p95 500)                           :act
                   (and (>= ratio 0.8) (>= total 1000))   :act
                   (>= p95 100)                           :watch
                   (>= ratio 0.5)                         :watch
                   :else                                  :ok)
        headline (cond
                   (zero? total)
                   "no data files yet"

                   below-floor?
                   (str total " files / " (Math/round (/ bytes 1048576.0))
                        " MiB total -- below scan-impact threshold")

                   (or (>= p95 100) (>= p95 500))
                   (str "worst partition holds " maxv " files (p95 "
                        p95 ")")

                   :else
                   (str small " of " total " files under 32 MiB ("
                        (format-percent ratio) ")"))]
    {:axis     :small-files
     :severity severity
     :headline headline
     :detail   (cond
                 below-floor?
                 "Iceberg planning + per-file open cost are below the
                  noise floor at this scale. Compaction wouldn't move
                  any query latency."

                 (= :act severity)
                 (str "Compaction (rewrite-data-files target 256 MiB)
                       would collapse ~" projected " files; planning
                       time should drop in proportion.")

                 :else
                 "Watch the files-per-partition tail; act when it
                  crosses 100.")
     :metric   {:ratio ratio
                :small-files small
                :total-files total
                :total-bytes bytes
                :files-per-partition-p95 p95
                :files-per-partition-max maxv
                :plan-files-ms plan-files-ms
                :projected-files-after-compaction projected
                :compaction-target-bytes target-bytes}}))

(defn delete-burden-finding
  "Severity:
     ratio < 0.05 -> :ok
     0.05 <= ratio < 0.2 -> :watch
     ratio >= 0.2 -> :act

   Iceberg v2 delete files (positional + equality) sit alongside data
   files; the read path must consult them on every scan. A high
   delete-to-data ratio means compaction is overdue."
  [{:keys [data-files delete-files]
    :or   {data-files 0 delete-files 0}}]
  (let [data  (nonneg data-files)
        delr  (nonneg delete-files)
        ratio (if (zero? data) 0.0 (/ delr (double data)))
        severity (severity-from-thresholds ratio 0.05 0.2)]
    {:axis      :delete-burden
     :severity  severity
     :headline  (str delr " delete files alongside " data " data files ("
                     (format-percent ratio) " burden)")
     :detail    (if (zero? delr)
                  "Append-only writers stay clean here. The header counts
                   reflect Iceberg v2 positional + equality delete files
                   from merge-on-read commits."
                  "Each delete file is consulted on every read of the
                   matching data file; rewriting the affected data files
                   (Iceberg `RewriteDataFiles` with `delete-file-threshold`)
                   reclaims the read-path cost.")
     :metric    {:ratio ratio :delete-files delr :data-files data}}))

(defn manifest-bloat-finding
  "Severity is INVERSE: more files per manifest = better.
     avg < 50    -> :act
     50  <= avg < 500 -> :watch
     avg >= 500  -> :ok

   Iceberg's planning cost is proportional to manifest count + the
   per-manifest read cost; consolidating manifests improves it."
  [{:keys [avg-files-per-manifest manifest-count]
    :or   {avg-files-per-manifest 0 manifest-count 0}}]
  (let [avg (nonneg avg-files-per-manifest)
        mc  (nonneg manifest-count)
        severity (cond
                   (zero? mc)   :ok
                   (>= avg 500) :ok
                   (>= avg 50)  :watch
                   :else        :act)]
    {:axis      :manifest-bloat
     :severity  severity
     :headline  (if (zero? mc)
                  "no manifests yet"
                  (str (Math/round (double avg)) " avg files per manifest ("
                       mc " manifest" (when (not= 1 mc) "s") ")"))
     :detail    (if (>= avg 500)
                  "Manifests are well consolidated; planning cost stays
                   linear in the active fileset."
                  "Each commit appends one manifest; over time the per-
                   manifest read cost dominates planning. Iceberg's
                   `RewriteManifests` re-bins entries so each manifest
                   carries roughly target-files-per-manifest entries.")
     :metric    {:avg-files-per-manifest avg :manifest-count mc}}))

(defn storage-bloat-finding
  "Severity:
     multiplier < 1.5 -> :ok
     1.5 <= multiplier < 3 -> :watch
     multiplier >= 3 -> :act

   `:all-referenced-bytes` is the cumulative `added-files-size` across
   snapshots; dividing by `:current-bytes` measures how much extra
   storage the table is paying for time-travel."
  [{:keys [current-bytes all-referenced-bytes]
    :or   {current-bytes 0 all-referenced-bytes 0}}]
  (let [cur (nonneg current-bytes)
        all (nonneg all-referenced-bytes)
        multiplier (cond
                     (and (zero? cur) (zero? all)) 1.0
                     (zero? cur)                   Double/POSITIVE_INFINITY
                     :else                         (/ all (double cur)))
        severity (cond
                   (zero? cur)         (if (zero? all) :ok :act)
                   (>= multiplier 3.0) :act
                   (>= multiplier 1.5) :watch
                   :else               :ok)]
    {:axis      :storage-bloat
     :severity  severity
     :headline  (if (Double/isInfinite multiplier)
                  "current snapshot is empty but history references bytes"
                  (str (format "%.1fx" multiplier) " bytes referenced vs current"))
     :detail    (cond
                  (Double/isInfinite multiplier)
                  "Every byte in the warehouse is reclaimable -- expire
                   snapshots to free it."

                  (>= multiplier 3.0)
                  "Expiring snapshots beyond the retention window will
                   free storage. Iceberg's `ExpireSnapshots` is the action."

                  (>= multiplier 1.5)
                  "History size is meaningful but not yet excessive; keep
                   the retention window aligned with the time-travel SLA."

                  :else
                  "Time-travel overhead is in the noise. No action.")
     :metric    {:multiplier multiplier
                 :current-bytes cur
                 :all-referenced-bytes all}}))

(def axes
  "Ordered list of (axis-keyword, finding-fn). Order is what the UI
   renders top-to-bottom in the findings list."
  [[:small-files    small-files-finding]
   [:delete-burden  delete-burden-finding]
   [:manifest-bloat manifest-bloat-finding]
   [:storage-bloat  storage-bloat-finding]])

;; ---- Statistics findings -------------------------------------------------

(defn- stats-coverage-finding
  "What fraction of data files have column statistics?
   Files missing lowerBounds cannot be pruned by any predicate."
  [total-files files-no-stats]
  (let [total  (nonneg total-files)
        no-st  (nonneg files-no-stats)
        with-st (max 0 (- total no-st))
        pct    (if (pos? total) (/ with-st (double total)) 1.0)
        sev    (cond
                 (zero? total)  :ok
                 (>= pct 0.95)  :ok
                 (>= pct 0.50)  :watch
                 :else          :act)]
    {:axis     :stats-coverage
     :severity sev
     :headline (if (zero? total)
                 "no data files yet"
                 (str (Math/round (* 100.0 pct)) "% of files have column statistics ("
                      no-st " without)"))
     :detail   (if (>= pct 0.95)
                 "Column statistics are present on nearly all files. Engines can
                  skip irrelevant files via min/max predicate pushdown."
                 (str "Files without column statistics cannot be skipped by predicate
                       pushdown -- the engine must read them regardless of filter values.
                       Rewriting these files (e.g. via compaction) with a statistics-
                       enabled writer will fill the gap."))
     :metric   {:total-files total :files-with-stats with-st :files-without-stats no-st
                :coverage-pct pct}}))

(defn- bounds-overlap-finding
  "Clustering quality: what fraction of consecutive file pairs (sorted
   by lower bound) have overlapping ranges for the best-clustered column?
   High overlap means the engine scans many files per point predicate."
  [column-stats]
  (let [candidates (->> column-stats
                        (filter #(and (some? (:overlap-score %))
                                      (>= (or (:coverage %) 0.0) 0.8)))
                        (sort-by :overlap-score))
        best       (first candidates)]
    (if (nil? best)
      {:axis     :bounds-overlap
       :severity :watch
       :headline "insufficient data to compute bounds overlap"
       :detail   "Overlap scoring requires >= 80% column statistics coverage and at
                  least 2 files. Run a full scan after ensuring column stats are written."
       :metric   {}}
      (let [score (double (:overlap-score best))
            sev   (cond
                    (< score 0.30) :ok
                    (< score 0.70) :watch
                    :else          :act)
            name  (or (:name best) (str "field-" (:field-id best)))]
        {:axis     :bounds-overlap
         :severity sev
         :headline (str name " (best column): "
                        (Math/round (* 100.0 score)) "% of file ranges overlap")
         :detail   (cond
                     (< score 0.30)
                     (str "Good clustering on " name ". Engines can skip ~"
                          (Math/round (* 100.0 (- 1.0 score)))
                          "% of files per point predicate on this column.")

                     (< score 0.70)
                     (str name " has moderate overlap. Sorting or z-ordering by "
                          name " before writing would improve file-skip effectiveness.")

                     :else
                     (str name " has " (Math/round (* 100.0 score))
                          "% file overlap -- nearly every file must be read for any "
                          "predicate on this column. Consider sorting writes by "
                          name " or using a z-order/space-filling curve layout."))
         :metric   {:best-column name :overlap-score score
                    :candidates (count candidates)}}))))

(defn- ndv-freshness-finding
  "Are Puffin statistics files present and current?
   Engines use NDV theta sketches for join cardinality estimation."
  [{:keys [files has-current?]}]
  (cond
    (empty? files)
    {:axis     :ndv-freshness
     :severity :act
     :headline "no Puffin statistics files found"
     :detail   "NDV (distinct value) estimates are unavailable. Query planners fall
                back to heuristic cardinality estimates, which can produce suboptimal
                join strategies. Run ANALYZE TABLE (Trino) or equivalent to generate
                Puffin statistics."
     :metric   {:puffin-files 0}}

    has-current?
    {:axis     :ndv-freshness
     :severity :ok
     :headline (str (count files) " Puffin file" (when (> (count files) 1) "s")
                    " present and current")
     :detail   "NDV estimates are up-to-date. Engines can use theta sketches for
                accurate join cardinality estimation."
     :metric   {:puffin-files (count files)}}

    :else
    {:axis     :ndv-freshness
     :severity :watch
     :headline (str (count files) " Puffin file" (when (> (count files) 1) "s")
                    " present but not for the current snapshot")
     :detail   "Puffin statistics exist but were written against an older snapshot.
                Planners may use stale NDV estimates. Re-run ANALYZE TABLE to refresh."
     :metric   {:puffin-files (count files)}}))

(defn- null-concentration-finding
  "Are there columns with an unexpectedly high null rate?"
  [column-stats]
  (let [with-data  (filter #(pos? (or (:value-sum %) 0)) column-stats)
        high-null  (filter #(>= (or (:null-pct %) 0.0) 0.8) with-data)
        mid-null   (filter #(>= (or (:null-pct %) 0.0) 0.5) with-data)
        worst      (first (sort-by (comp - (fnil identity 0) :null-pct) with-data))
        sev        (cond
                     (seq high-null) :act
                     (seq mid-null)  :watch
                     :else           :ok)]
    {:axis     :null-concentration
     :severity sev
     :headline (if (nil? worst)
                 "no column value statistics available"
                 (str (or (:name worst) (str "field-" (:field-id worst)))
                      ": "
                      (Math/round (* 100.0 (double (or (:null-pct worst) 0.0))))
                      "% null rate (highest)"))
     :detail   (cond
                 (seq high-null)
                 (str (count high-null) " column" (when (> (count high-null) 1) "s")
                      " have > 80% null values. Filter predicates on these columns
                       will not effectively prune files.")

                 (seq mid-null)
                 (str (count mid-null) " column" (when (> (count mid-null) 1) "s")
                      " have > 50% null values. Check whether these columns are
                       suitable filter candidates in your queries.")

                 :else
                 "Null rates are within normal range across all columns.")
     :metric   {:high-null-columns (count high-null)
                :mid-null-columns  (count mid-null)}}))

(defn assess-statistics
  "Compute per-axis findings for the Statistics view from the enriched
   column stats and Puffin data returned by `statistics-view`.

   Returns `{:findings [...]}` with four axes:
     :stats-coverage   -- fraction of files that have column statistics
     :bounds-overlap   -- clustering quality (best column overlap score)
     :ndv-freshness    -- Puffin statistics presence and snapshot freshness
     :null-concentration -- highest column null rate"
  [{:keys [column-stats puffin total-files files-no-stats]}]
  {:findings [(stats-coverage-finding  total-files files-no-stats)
              (bounds-overlap-finding  column-stats)
              (ndv-freshness-finding   (or puffin {:files [] :has-current? false}))
              (null-concentration-finding column-stats)]})

(defn assess-table
  "Compute the per-axis findings from a flat metrics map.

   Required keys (any may be missing or zero -- defaults to 0):
     :total-files :small-files :total-bytes
     :data-files :delete-files
     :avg-files-per-manifest :manifest-count
     :current-bytes :all-referenced-bytes

   Returns `{:findings [...]}` -- order matches `axes`."
  [metrics]
  {:findings (mapv (fn [[_ f]] (f metrics)) axes)})

(def ^:private severity-order
  "Higher number = worse. Used to rank the maintenance-debt list."
  {:ok 0 :watch 1 :act 2})

(defn- worst-severity-of
  "Highest severity-rank seen across `findings`. Ranking via
   `severity-order` so we can sort numerically."
  [findings]
  (->> findings
       (map (comp severity-order :severity))
       (reduce max 0)))

(defn- act-count [findings]
  (count (filter #(= :act (:severity %)) findings)))

(defn rank-debt
  "Rank a seq of {:table-ref ... :metrics ...} maps by worst-axis
   severity first (act > watch > ok), then by the count of :act
   axes -- the maintenance-debt prioritization view (PRD view 4)."
  [tables]
  (->> tables
       (map (fn [{:keys [table-ref metrics]}]
              (let [{:keys [findings]} (assess-table metrics)]
                {:table-ref      table-ref
                 :findings       findings
                 :worst-severity (worst-severity-of findings)
                 :act-count      (act-count findings)})))
       (sort-by (juxt (comp - :worst-severity)
                      (comp - :act-count)))))
