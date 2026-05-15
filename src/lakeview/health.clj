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

(defn small-files-finding
  "Severity:
     ratio < 0.3 -> :ok
     0.3 <= ratio < 0.8 -> :watch
     ratio >= 0.8 -> :act

   Headline includes the small-file count + percentage of total files,
   plus a projected file count after compacting to a 256 MiB target.

   The PRD glossary pins the small-file threshold at 32 MiB; the
   compaction target here is the conventional Iceberg default (256 MiB)
   used by Spark's `RewriteDataFiles` and Glue auto-optimize."
  [{:keys [small-files total-files total-bytes]
    :or   {small-files 0 total-files 0 total-bytes 0}}]
  (let [small (nonneg small-files)
        total (nonneg total-files)
        bytes (nonneg total-bytes)
        ratio (if (zero? total) 0.0 (/ small (double total)))
        target-bytes 268435456 ; 256 MiB
        projected   (max 1 (long (Math/ceil (/ bytes (double target-bytes)))))
        severity    (severity-from-thresholds ratio 0.3 0.8)]
    {:axis      :small-files
     :severity  (if (zero? total) :ok severity)
     :headline  (if (zero? total)
                  "no data files yet"
                  (str small " of " total " files are under 32 MiB ("
                       (format-percent ratio) ")"))
     :detail    (if (or (zero? total) (zero? bytes))
                  "Iceberg's read planner opens one task per file; small
                   files inflate planning latency and per-file overhead.
                   A freshly-seeded table commonly starts here -- come
                   back after the next batch settles."
                  (str "Compacting to a 256 MiB target would reduce the
                        file count from " total " to roughly " projected
                       " (" (format-percent (/ projected (double total))) " of the current count)."))
     :metric    {:ratio ratio :small-files small :total-files total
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
