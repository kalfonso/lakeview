(ns lakeview.debt
  "Cross-table maintenance-debt analytics (PRD view 4).

   Inputs are seqs of scored entries as produced by
   `lakeview.health/rank-debt`:
     {:table-ref ... :score 0-100 :components {:small-files {...}
                                               :delete-burden {...}
                                               :manifest-bloat {...}
                                               :storage-bloat {...}}}

   The per-table health score answers \"how bad is this one table?\".
   This namespace answers \"across the fleet, where should the next
   maintenance hour go?\" by:

     - exposing each debt axis as an independent ranking,
     - aggregating fleet-wide debt totals,
     - turning the dominant component(s) per table into a recommended
       action (compact, expire snapshots, rewrite manifests, ...).

   All functions are pure data transforms - no I/O, no engine calls.")

(def axes
  "Ordered list of debt axes used by the ranker. Keys mirror the
   component keys in `lakeview.health/score-table`. The PRD lists four
   axes; statistics-staleness is approximated by manifest-bloat until
   the v2 direct-metadata-read path lands.

   Each entry carries:
     :key       - component keyword in the scored map
     :label     - short human description for UI
     :magnitude - fn of the component map -> non-negative number,
                  larger means more debt"
  [{:key       :small-files
    :label     "small-file accumulation"
    :magnitude (fn [{:keys [small-files]}] (or small-files 0))}
   {:key       :delete-burden
    :label     "delete-file ratio"
    :magnitude (fn [{:keys [delete-files]}] (or delete-files 0))}
   {:key       :storage-bloat
    :label     "snapshot/time-travel bloat"
    :magnitude (fn [{:keys [multiplier current-bytes all-referenced-bytes]}]
                 (let [cur (or current-bytes 0)
                       all (or all-referenced-bytes 0)]
                   (max 0 (- all cur))))}
   {:key       :manifest-bloat
    :label     "manifest fragmentation"
    :magnitude (fn [{:keys [manifest-count avg-files-per-manifest]
                     :or   {manifest-count 0 avg-files-per-manifest 0}}]
                 (if (or (zero? manifest-count)
                         (>= avg-files-per-manifest 1000))
                   0
                   (* manifest-count (- 1000 avg-files-per-manifest))))}])

(def ^:private axes-by-key
  (into {} (map (juxt :key identity)) axes))

(defn- component-of
  [scored axis-key]
  (get-in scored [:components axis-key]))

(defn- magnitude-of
  [scored {:keys [key magnitude]}]
  (magnitude (component-of scored key) ))

(defn rank-by-axis
  "For each entry of `axes`, return the top-`n` scored tables ordered
   by descending magnitude (worst first). Tables with zero magnitude
   on a given axis are dropped from that axis' list - they're not
   contributing to that kind of debt.

   Returns a map keyed by axis key:
     {:small-files [{:table-ref ... :magnitude N :component {...}} ...]
      :delete-burden [...]
      :storage-bloat [...]
      :manifest-bloat [...]}"
  ([scored-tables] (rank-by-axis scored-tables 10))
  ([scored-tables n]
   (reduce
    (fn [acc {:keys [key] :as ax}]
      (let [ranked (->> scored-tables
                        (map (fn [t]
                               {:table-ref (:table-ref t)
                                :magnitude (magnitude-of t ax)
                                :component (component-of t key)}))
                        (filter #(pos? (:magnitude %)))
                        (sort-by (comp - :magnitude))
                        (take n)
                        vec)]
        (assoc acc key ranked)))
    {}
    axes)))

(defn summarize
  "Fleet-wide debt totals - one number per axis plus the count of
   tables contributing to each axis. Useful as a header strip in the
   UI before the per-axis lists."
  [scored-tables]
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
     scored-tables)))

(defn- worst-axis
  "Pick the axis with the lowest component score for `scored`. Ties
   are broken by the canonical order in `axes` so the result is stable."
  [scored]
  (->> axes
       (map (fn [{:keys [key]}]
              {:key   key
               :score (or (:score (component-of scored key)) 100)}))
       (sort-by :score)
       first
       :key))

(def ^:private action-by-axis
  {:small-files    "Compact small data files (rewrite-data-files target-size 128MB)."
   :delete-burden  "Rewrite position/equality deletes (rewrite-position-delete-files)."
   :storage-bloat  "Expire old snapshots beyond retention window."
   :manifest-bloat "Rewrite manifests (rewrite-manifests)."})

(defn recommend
  "Per-table recommendation map. For each scored table, surface the
   single worst axis (lowest component score) and the canonical
   maintenance action that addresses it. Tables already at full health
   on every axis return an empty :actions vector."
  [scored-tables]
  (mapv
   (fn [t]
     (let [overall  (:score t)
           worst    (worst-axis t)
           comp-sc  (or (:score (component-of t worst)) 100)
           actions  (if (= 100 overall)
                      []
                      [{:axis     worst
                        :label    (:label (axes-by-key worst))
                        :action   (action-by-axis worst)
                        :score    comp-sc}])]
       {:table-ref (:table-ref t)
        :score     overall
        :actions   actions}))
   scored-tables))

(defn analyze
  "Compose the per-axis ranking, fleet summary and per-table actions
   into the map shape used by `lakeview.views/debt-view`.

   Optional opts:
     :top-n   max tables per axis ranking (default 10)"
  ([scored-tables] (analyze scored-tables {}))
  ([scored-tables {:keys [top-n] :or {top-n 10}}]
   {:summary         (summarize scored-tables)
    :by-axis         (rank-by-axis scored-tables top-n)
    :recommendations (recommend scored-tables)}))
