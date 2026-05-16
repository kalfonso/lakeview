(ns lakeview.schema-evolution
  "Diff the table's schema timeline by stable Iceberg column id.

   The Iceberg spec assigns a stable, monotonically-increasing id to
   every field on creation. Renames change the *name* but keep the id;
   type changes change the *type* but keep the id; adds introduce a
   never-before-seen id; drops remove an id that existed in a prior
   schema. Iceberg also auto-increments its own `schema-id` on every
   evolution -- earlier schemas are kept on the table indefinitely so
   we can walk the full chain.

   This namespace consumes `[{:schema-id N :fields [...]}]` (the
   per-schema shape that `lakeview.catalog.iceberg-schema/schema->map`
   produces) plus `[{:schema-id N :committed-at-ms M}]` from the
   snapshot list, and emits a flat sequence of diff rows the
   Schema-evolution UI tab (#97) renders directly.

   Output shape (newest schema first; entries within the same schema
   ordered add -> rename -> type -> drop):
     [{:schema-id    N          ; the new schema id for this transition
       :committed-at-ms M|nil   ; earliest snapshot that uses :schema-id
       :kind          :add | :drop | :rename | :type
       :field         \"name\" | \"old -> new\"
       :detail        \"...\"     ; human-readable change body
       :from-type     S|nil
       :to-type       S|nil
       :column-id     N} ...]"
  (:require [clojure.string :as str]))

(defn- index-by-id [fields]
  (into {} (map (fn [f] [(:id f) f])) fields))

(defn- field-detail
  "One-line description used in the `:detail` column of the UI row."
  [{:keys [type required?]}]
  (str type (when-not required? " (nullable)")))

(defn- diff-pair
  "Compute the change rows between two adjacent schemas, `prev` and
   `curr`. `prev` may be nil for the initial schema (in which case
   every field is an `:add`)."
  [prev curr]
  (let [prev-fields (when prev (:fields prev))
        curr-fields (:fields curr)
        prev-by-id  (index-by-id (or prev-fields []))
        curr-by-id  (index-by-id curr-fields)
        prev-ids    (set (keys prev-by-id))
        curr-ids    (set (keys curr-by-id))
        added-ids   (sort (remove prev-ids curr-ids))
        dropped-ids (sort (remove curr-ids prev-ids))
        kept-ids    (sort (filter prev-ids curr-ids))
        adds (for [id added-ids
                   :let [f (get curr-by-id id)]]
               {:kind      :add
                :column-id id
                :field     (:name f)
                :from-type nil
                :to-type   (:type f)
                :detail    (field-detail f)})
        renames (for [id kept-ids
                      :let [pf (get prev-by-id id)
                            cf (get curr-by-id id)]
                      :when (not= (:name pf) (:name cf))]
                  {:kind      :rename
                   :column-id id
                   :field     (str (:name pf) " -> " (:name cf))
                   :from-type (:type pf)
                   :to-type   (:type cf)
                   :detail    (str "column id " id " preserved")})
        types (for [id kept-ids
                    :let [pf (get prev-by-id id)
                          cf (get curr-by-id id)]
                    :when (not= (:type pf) (:type cf))]
                {:kind      :type
                 :column-id id
                 :field     (:name cf)
                 :from-type (:type pf)
                 :to-type   (:type cf)
                 :detail    (str (:type pf) " -> " (:type cf))})
        drops (for [id dropped-ids
                    :let [f (get prev-by-id id)]]
                {:kind      :drop
                 :column-id id
                 :field     (:name f)
                 :from-type (:type f)
                 :to-type   nil
                 :detail    (str (:type f) " - removed")})]
    (concat adds renames types drops)))

(defn- earliest-committed-by-schema-id
  "Map of `schema-id` -> earliest `committed-at-ms` from the snapshot
   list. Snapshots with a nil schema-id are skipped."
  [snapshots]
  (reduce (fn [m {:keys [schema-id committed-at-ms]}]
            (cond
              (or (nil? schema-id) (nil? committed-at-ms)) m
              (contains? m schema-id)
              (update m schema-id min committed-at-ms)
              :else (assoc m schema-id committed-at-ms)))
          {}
          snapshots))

(defn compute-evolution
  "Diff adjacent schemas (sorted by `:schema-id` ascending) and emit
   the flat row list documented in the namespace docstring. Rows are
   ordered newest-schema-first."
  [schemas snapshots]
  (let [sorted    (vec (sort-by :schema-id (or schemas [])))
        committed (earliest-committed-by-schema-id (or snapshots []))
        transitions (cond->>
                     (map vector
                          (cons nil (butlast sorted))
                          sorted)
                      true (vec))
        rows (mapcat
              (fn [[prev curr]]
                (let [ts  (get committed (:schema-id curr))]
                  (map #(assoc % :schema-id      (:schema-id curr)
                                 :committed-at-ms ts)
                       (diff-pair prev curr))))
              transitions)]
    (vec (reverse rows))))

(defn- ms->iso [ms]
  (when ms (str (java.time.Instant/ofEpochMilli (long ms)))))

(defn evolution-view-payload
  "Wire shape for the `/schema/history` endpoint and the
   Schema-evolution UI tab.

   {:schemas    [{:schema-id N :committed-at-ms M|nil
                  :committed-at S|nil :field-count N} ...] (newest first)
    :changes    [{:schema-id N :committed-at-ms M|nil
                  :committed-at S|nil
                  :kind \"add\"|\"drop\"|\"rename\"|\"type\"
                  :field S :detail S
                  :from-type S|nil :to-type S|nil :column-id N} ...]
    :totals     {:schema-count N :change-count N}}"
  [schemas snapshots]
  (let [committed (earliest-committed-by-schema-id (or snapshots []))
        ordered   (sort-by :schema-id (or schemas []))
        schema-rows (mapv (fn [{:keys [schema-id fields]}]
                            (let [ts (get committed schema-id)]
                              {:schema-id       schema-id
                               :committed-at-ms ts
                               :committed-at    (ms->iso ts)
                               :field-count     (count fields)}))
                          ordered)
        changes (compute-evolution schemas snapshots)
        wire    (mapv (fn [c]
                        (-> c
                            (update :kind name)
                            (assoc :committed-at (ms->iso (:committed-at-ms c)))))
                      changes)]
    {:schemas (vec (reverse schema-rows))
     :changes wire
     :totals  {:schema-count (count ordered)
               :change-count (count changes)}}))

(defn label-for-schema
  "Render a short label for a schema-id (`v0`, `v1`, ...). Iceberg
   numbers schemas from 0; the UI shows the raw id so operators can
   cross-reference snapshot metadata. Kept here for callers that need
   a one-token label outside the wire shape."
  [schema-id]
  (str "v" schema-id))

(defn- kind-rank [k]
  (case k :add 0 :rename 1 :type 2 :drop 3 99))

(defn sort-key
  "Ordering helper for tests / clients that want to re-sort the flat
   change list. Newest schema first, then add/rename/type/drop, then
   alphabetical by field name."
  [{:keys [schema-id kind field]}]
  [(- (or schema-id 0)) (kind-rank kind) (str/lower-case (or field ""))])
