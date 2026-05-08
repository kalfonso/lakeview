(ns lakeview.timeline
  "Pure analytics over Iceberg snapshot history rows.

   Input shape matches what `lakeview.sql.trino/snapshot-timeline-sql`
   returns after engine execution, with snake_case keyword keys:
     {:snapshot_id :parent_id :committed_at :operation
      :files_added :files_deleted :total_bytes_after
      :engine :schema_id}

   `:committed_at` is whatever the engine hands back. Trino, Athena and
   Spark return a `java.time.Instant`-compatible value; the helpers here
   delegate parsing to `to-instant` which accepts strings, Instants or
   anything with `.toInstant`. Rows missing a usable timestamp are
   ignored by time-bucketing functions but still counted in totals.")

(defn- to-instant
  [x]
  (cond
    (nil? x) nil
    (instance? java.time.Instant x) x
    (instance? java.util.Date x) (.toInstant ^java.util.Date x)
    (string? x)
    (try
      (java.time.Instant/parse x)
      (catch Exception _
        (try
          (-> (java.time.LocalDate/parse x)
              (.atStartOfDay java.time.ZoneOffset/UTC)
              .toInstant)
          (catch Exception _ nil))))
    :else
    (try (.toInstant x) (catch Exception _ nil))))

(defn- num0
  "Coerce `x` to a number, defaulting to 0. Trino's `element_at(summary,
   'added-data-files')` returns a varchar even for numeric counts, so
   strings reach this function in production."
  [x]
  (cond
    (nil? x)    0
    (number? x) x
    (string? x) (try (Long/parseLong ^String x) (catch Exception _ 0))
    :else       0))

(defn- day-key
  [row]
  (when-let [inst (to-instant (:committed_at row))]
    (-> inst
        (.atZone java.time.ZoneOffset/UTC)
        .toLocalDate
        str)))

(defn churn-totals
  "Sum the file-level deltas across `rows`. All keys default to 0 when
   the engine returned nil for a particular summary entry."
  [rows]
  (reduce
   (fn [acc row]
     (-> acc
         (update :commits inc)
         (update :files-added + (num0 (:files_added row)))
         (update :files-deleted + (num0 (:files_deleted row)))))
   {:commits 0 :files-added 0 :files-deleted 0}
   rows))

(defn operation-mix
  "Frequency of each `operation` value (append, replace, delete, ...)
   across `rows`. Returns a map sorted by descending count."
  [rows]
  (->> rows
       (map #(or (:operation %) "unknown"))
       frequencies
       (sort-by (juxt (comp - val) key))
       (into (array-map))))

(defn engine-mix
  "Frequency of each `engine` value across `rows`. nil/blank engine
   reports as \"unknown\"."
  [rows]
  (->> rows
       (map (fn [r]
              (let [e (:engine r)]
                (if (or (nil? e) (and (string? e) (.isBlank ^String e)))
                  "unknown"
                  e))))
       frequencies
       (sort-by (juxt (comp - val) key))
       (into (array-map))))

(defn daily-buckets
  "Group `rows` by UTC commit day. Returns a vector sorted oldest-first
   of {:day :commits :files-added :files-deleted :operations}.

   Rows without a parseable :committed_at are dropped from the output;
   use `churn-totals` if you need an unconditional sum."
  [rows]
  (->> rows
       (keep (fn [r] (when-let [d (day-key r)] (assoc r ::day d))))
       (group-by ::day)
       (map (fn [[day day-rows]]
              {:day            day
               :commits        (count day-rows)
               :files-added    (reduce + 0 (map (comp num0 :files_added) day-rows))
               :files-deleted  (reduce + 0 (map (comp num0 :files_deleted) day-rows))
               :operations     (operation-mix day-rows)}))
       (sort-by :day)
       vec))

(defn schema-transitions
  "Detect snapshot points where `:schema_id` changed relative to the
   prior committed snapshot. `rows` may be in any order; we sort by
   `:committed_at` ascending before scanning so the result lists
   transitions oldest-first.

   Returns a vector of {:from :to :snapshot-id :committed-at}. Rows
   without a `:schema_id` or without a parseable `:committed_at` are
   dropped from the candidate set -- they cannot be ordered against
   timestamped rows and the previous Long/MAX_VALUE sentinel produced
   phantom transitions when paired with the last real row."
  [rows]
  (let [ordered (->> rows
                     (keep (fn [r]
                             (when-let [inst (and (:schema_id r)
                                                  (to-instant (:committed_at r)))]
                               (assoc r ::ts (.toEpochMilli ^java.time.Instant inst)))))
                     (sort-by ::ts))]
    (->> ordered
         (partition 2 1)
         (keep (fn [[a b]]
                 (when (not= (:schema_id a) (:schema_id b))
                   {:from         (:schema_id a)
                    :to           (:schema_id b)
                    :snapshot-id  (:snapshot_id b)
                    :committed-at (:committed_at b)})))
         vec)))

(defn analyze
  "Run every pure analytic over `rows` and return the composite map
   used by `lakeview.views/timeline-view`."
  [rows]
  {:totals       (churn-totals rows)
   :operations   (operation-mix rows)
   :engines      (engine-mix rows)
   :daily        (daily-buckets rows)
   :transitions  (schema-transitions rows)})
