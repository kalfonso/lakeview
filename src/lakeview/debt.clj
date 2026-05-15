(ns lakeview.debt
  "Cross-table maintenance-debt analytics (PRD view 4).

   Inputs are seqs of entries as produced by
   `lakeview.health/rank-debt`:

     {:table-ref ...
      :findings [{:axis :small-files :severity :ok|:watch|:act
                  :headline S :detail S
                  :metric {... per-axis numeric breakdown ...}} ...]
      :worst-severity N :act-count N}

   The per-table findings answer \"what does this one table need?\".
   This namespace answers \"across the fleet, where should the next
   maintenance hour go?\" by:

     - exposing each debt axis as an independent ranking,
     - aggregating fleet-wide debt totals,
     - turning the worst-severity axis per table into a recommended
       action (compact, expire snapshots, rewrite manifests, ...).

   All functions are pure data transforms - no I/O.")

(def axes
  "Ordered list of debt axes. `:magnitude` reads the per-axis metric
   map produced by `lakeview.health/assess-table`; bigger == more debt."
  [{:key       :small-files
    :label     "small-file accumulation"
    :magnitude (fn [{:keys [small-files]}] (or small-files 0))}
   {:key       :delete-burden
    :label     "delete-file ratio"
    :magnitude (fn [{:keys [delete-files]}] (or delete-files 0))}
   {:key       :storage-bloat
    :label     "snapshot/time-travel bloat"
    :magnitude (fn [{:keys [current-bytes all-referenced-bytes]}]
                 (let [cur (or current-bytes 0)
                       all (or all-referenced-bytes 0)]
                   (max 0 (- all cur))))}
   {:key       :manifest-bloat
    :label     "manifest fragmentation"
    :magnitude (fn [{:keys [manifest-count avg-files-per-manifest]
                     :or   {manifest-count 0 avg-files-per-manifest 0}}]
                 (if (or (zero? manifest-count)
                         (>= avg-files-per-manifest 500))
                   0
                   (* manifest-count (- 500 avg-files-per-manifest))))}])

(def ^:private axes-by-key
  (into {} (map (juxt :key identity)) axes))

(defn- finding-of
  [ranked axis-key]
  (some #(when (= axis-key (:axis %)) %) (:findings ranked)))

(defn- magnitude-of
  [ranked {:keys [key magnitude]}]
  (let [m (:metric (finding-of ranked key))]
    (magnitude (or m {}))))

(defn rank-by-axis
  "For each entry of `axes`, return the top-`n` tables ordered by
   descending magnitude. Tables with zero magnitude on a given axis
   are dropped from that axis' list.

   Returns a map keyed by axis key:
     {:small-files [{:table-ref ... :magnitude N :severity K :metric {...}} ...]
      :delete-burden [...]
      :storage-bloat [...]
      :manifest-bloat [...]}"
  ([ranked-tables] (rank-by-axis ranked-tables 10))
  ([ranked-tables n]
   (reduce
    (fn [acc {:keys [key] :as ax}]
      (let [rows (->> ranked-tables
                      (map (fn [t]
                             (let [f (finding-of t key)]
                               {:table-ref (:table-ref t)
                                :magnitude (magnitude-of t ax)
                                :severity  (:severity f)
                                :metric    (:metric f)})))
                      (filter #(pos? (:magnitude %)))
                      (sort-by (comp - :magnitude))
                      (take n)
                      vec)]
        (assoc acc key rows)))
    {}
    axes)))

(defn summarize
  "Fleet-wide debt totals - one number per axis plus the count of
   tables contributing to each axis. Useful as a header strip in the
   UI before the per-axis lists."
  [ranked-tables]
  (let [empty-acc (into {} (map (fn [{:keys [key label]}]
                                  [key {:label label
                                        :total 0
                                        :tables 0}]))
                         axes)]
    (reduce
     (fn [acc t]
       (reduce
        (fn [acc' {:keys [key] :as ax}]
          (let [m (magnitude-of t ax)]
            (cond-> acc'
              (pos? m) (-> (update-in [key :total] + m)
                           (update-in [key :tables] inc)))))
        acc
        axes))
     empty-acc
     ranked-tables)))

(defn- worst-axis
  "Pick the highest-severity axis for `ranked`. Ties are broken by the
   canonical order in `axes`, so the result is stable.

   Returns nil when every axis is :ok."
  [ranked]
  (let [order {:ok 0 :watch 1 :act 2}]
    (->> axes
         (map (fn [{:keys [key]}]
                {:key key
                 :sev (or (:severity (finding-of ranked key)) :ok)}))
         (filter #(not= :ok (:sev %)))
         (sort-by (juxt (comp - order :sev)))
         first
         :key)))

(def ^:private action-by-axis
  {:small-files    "Compact small data files (rewrite-data-files target-size 256MB)."
   :delete-burden  "Rewrite position/equality deletes (rewrite-position-delete-files)."
   :storage-bloat  "Expire old snapshots beyond retention window."
   :manifest-bloat "Rewrite manifests (rewrite-manifests)."})

(defn recommend
  "Per-table recommendation map. For each ranked entry, surface the
   single worst axis (highest severity) and the canonical maintenance
   action that addresses it. Tables that are fully `:ok` on every
   axis return an empty `:actions` vector."
  [ranked-tables]
  (mapv
   (fn [t]
     (let [worst (worst-axis t)
           f     (when worst (finding-of t worst))
           actions (if worst
                     [{:axis     worst
                       :label    (:label (axes-by-key worst))
                       :action   (action-by-axis worst)
                       :severity (:severity f)
                       :headline (:headline f)}]
                     [])]
       {:table-ref      (:table-ref t)
        :worst-severity (:worst-severity t)
        :actions        actions}))
   ranked-tables))

(defn analyze
  "Compose the per-axis ranking, fleet summary and per-table actions
   into the map shape used by `lakeview.views/debt-view`.

   Optional opts:
     :top-n   max tables per axis ranking (default 10)"
  ([ranked-tables] (analyze ranked-tables {}))
  ([ranked-tables {:keys [top-n] :or {top-n 10}}]
   {:summary         (summarize ranked-tables)
    :by-axis         (rank-by-axis ranked-tables top-n)
    :recommendations (recommend ranked-tables)}))
