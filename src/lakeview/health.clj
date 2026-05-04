(ns lakeview.health
  "Pure-function table-health scoring.

   Inputs are flat maps populated from Iceberg metadata-view queries
   (see lakeview.sql.trino). Outputs a single 0-100 score with a
   per-component breakdown so the UI can explain *why* a table is unhealthy.

   The scoring function is intentionally a pure data transform:
   no I/O, no engine calls, no time. Trivially testable, trivially
   re-runnable on historical snapshots.")

(def ^:private weights
  "Component weights summing to 1.0. Documented in DESIGN.md §6.3 / PRD view 1."
  {:small-files     0.4
   :manifest-bloat  0.2
   :delete-burden   0.2
   :storage-bloat   0.2})

(defn- clamp01
  "Clamp `x` to the closed interval [0, 1]."
  [x]
  (max 0.0 (min 1.0 (double x))))

(defn- pct
  "Convert a [0,1] ratio to an integer 0-100 score (rounded)."
  [r]
  (Math/round (* 100.0 (clamp01 r))))

(defn- nonneg
  "Coerce a metric to a non-negative number. Negative inputs leak into
   ratios as negatives and read as wrong on the UI; treat them as zero."
  [x]
  (max 0 (or x 0)))

(defn small-files-component
  "Score the small-file ratio.

   ratio = small_files / total_files. ratio 0 -> 100, ratio 1 -> 0."
  [{:keys [small-files total-files]}]
  (let [total (nonneg total-files)
        small (nonneg small-files)
        ratio (if (zero? total) 0.0 (clamp01 (/ small (double total))))]
    {:score (pct (- 1.0 ratio))
     :ratio ratio
     :small-files small
     :total-files total}))

(defn delete-burden-component
  "Score the delete-file burden.

   ratio = delete_files / max(data_files, 1). Score = 100 * (1 - min(1, ratio)).
   Output ratio is capped at 1.0 so the displayed value matches what the score
   actually reflects."
  [{:keys [delete-files data-files]}]
  (let [data    (nonneg data-files)
        deletes (nonneg delete-files)
        ratio   (if (zero? data) 0.0 (min 1.0 (/ deletes (double data))))]
    {:score (pct (- 1.0 ratio))
     :ratio ratio
     :delete-files deletes
     :data-files data}))

(defn manifest-bloat-component
  "Score manifest bloat.

   The Iceberg rule of thumb is ~1000 data files per manifest. Below that the
   metadata is over-fragmented. Linear ramp: 0 -> 0, target -> 100.

   manifest-count = 0 means the metadata view returned no rows -- either an
   empty table or broken metadata. Either way, scoring 100 (perfect) was wrong;
   we treat absent manifests as worst-case so the debt ranker surfaces the row
   instead of hiding it behind a green tile."
  [{:keys [avg-files-per-manifest manifest-count]
    :or   {avg-files-per-manifest 0 manifest-count 0}}]
  (let [target  1000.0
        avg     (nonneg avg-files-per-manifest)
        mc      (nonneg manifest-count)
        ratio   (if (zero? mc) 0.0 (/ avg target))]
    {:score (pct ratio)
     :avg-files-per-manifest avg
     :manifest-count mc}))

(defn storage-bloat-component
  "Score time-travel storage bloat.

   multiplier = all_referenced_bytes / max(current_bytes, 1).
   1.0x -> 100, 10x or more -> 0. Linear interpolation in between.

   When current-bytes is zero but all-referenced-bytes is non-zero the table
   carries history with no live data -- effectively infinite bloat. Treat
   that as worst-case (score 0). Truly-empty (both zero) stays at 100.

   The saturated case is signalled by `:saturated? true` with `:multiplier
   nil` rather than `##Inf`, because `##Inf` round-trips through Jackson as
   the non-standard JSON token `Infinity` which Postgres JSONB rejects."
  [{:keys [current-bytes all-referenced-bytes]}]
  (let [cur (nonneg current-bytes)
        all (nonneg (or all-referenced-bytes cur))]
    (if (zero? cur)
      (if (zero? all)
        {:score 100 :multiplier 1.0 :current-bytes 0 :all-referenced-bytes 0
         :saturated? false}
        {:score 0 :multiplier nil :current-bytes 0 :all-referenced-bytes all
         :saturated? true})
      (let [mult    (/ all (double cur))
            score-r (- 1.0 (/ (- (max 1.0 mult) 1.0) 9.0))]
        {:score (pct score-r)
         :multiplier mult
         :current-bytes cur
         :all-referenced-bytes all
         :saturated? false}))))

(defn score-table
  "Compute an overall table-health score from a flat metrics map.

   Required keys (any may be missing or zero — defaults to 0):
     :total-files :small-files :data-files :delete-files
     :avg-files-per-manifest :manifest-count
     :current-bytes :all-referenced-bytes

   Returns a map with :score (0-100) and :components describing each
   contributor."
  [metrics]
  (let [components {:small-files    (small-files-component metrics)
                    :delete-burden  (delete-burden-component metrics)
                    :manifest-bloat (manifest-bloat-component metrics)
                    :storage-bloat  (storage-bloat-component metrics)}
        weighted   (reduce-kv
                    (fn [acc k {:keys [score]}]
                      (+ acc (* (get weights k) score)))
                    0.0
                    components)]
    {:score      (Math/round weighted)
     :weights    weights
     :components components}))

(defn rank-debt
  "Rank a seq of {:table-ref ... :metrics ...} maps by lowest health score
   first — the maintenance-debt prioritization view (PRD view 4)."
  [tables]
  (->> tables
       (map (fn [{:keys [table-ref metrics]}]
              (let [{:keys [score components]} (score-table metrics)]
                {:table-ref  table-ref
                 :score      score
                 :components components})))
       (sort-by :score)))
