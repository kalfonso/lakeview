(ns lakeview.schema-diff
  "Pure schema-diff functions for Iceberg's stable-ID column model.

   Iceberg assigns every column a stable integer `id` that is preserved
   across renames and reorderings. That makes a structural diff cheap:
   match by id, then look at name and type. This namespace operates on
   schema maps shaped like:

     {:schema-id 3
      :columns [{:id 1 :name \"event_id\" :type \"long\"     :required? true}
                {:id 2 :name \"ts\"       :type \"timestamp\" :required? true}
                {:id 3 :name \"props\"    :type \"map<string,string>\" :required? false}]}

   Producing those maps from real Iceberg metadata is a v2 concern; this
   namespace stands alone so it can be exercised today against fixtures
   and against the future Iceberg-Java-derived data without changes."
  (:require [clojure.set :as set]))

(defn- by-id
  "Index `columns` by `:id`. Iceberg guarantees ids are unique within a
   schema; a duplicate is a sign of catalog corruption, not a quirk to
   smooth over. Throw with the duplicate ids so the scanner can surface
   a finding rather than silently last-write-wins through `into`."
  [columns]
  (let [ids (mapv :id columns)
        dup (->> ids
                 frequencies
                 (keep (fn [[id n]] (when (> n 1) id)))
                 sort
                 vec)]
    (when (seq dup)
      (throw (ex-info "duplicate column ids in schema"
                      {:duplicate-ids dup})))
    (into {} (map (juxt :id identity)) columns)))

(defn- ids-set [columns]
  (into #{} (map :id) columns))

(defn diff
  "Compute the structural difference from schema `a` to schema `b`.

   Both arguments accept either a full schema map (with :columns) or a
   bare seq of column maps. Returns:

     {:from        <a's :schema-id, when a map>
      :to          <b's :schema-id, when a map>
      :added       [col ...]    columns whose id is in b but not a
      :dropped     [col ...]    columns whose id is in a but not b
      :renamed     [{:id :from :to} ...]
      :type-changed [{:id :name :from :to} ...]
      :required-changed [{:id :name :from :to} ...]}

   `renamed`, `type-changed` and `required-changed` consider only ids
   present in both schemas. A renamed column whose type also changed
   appears in both `:renamed` and `:type-changed` so the UI can render
   each axis independently."
  [a b]
  (let [a-cols    (if (sequential? a) a (:columns a))
        b-cols    (if (sequential? b) b (:columns b))
        a-by      (by-id a-cols)
        b-by      (by-id b-cols)
        a-ids     (ids-set a-cols)
        b-ids     (ids-set b-cols)
        added-ids (sort (set/difference b-ids a-ids))
        drop-ids  (sort (set/difference a-ids b-ids))
        common    (sort (set/intersection a-ids b-ids))
        renamed
        (->> common
             (keep (fn [id]
                     (let [an (:name (a-by id))
                           bn (:name (b-by id))]
                       (when (and an bn (not= an bn))
                         {:id id :from an :to bn}))))
             vec)
        type-changed
        (->> common
             (keep (fn [id]
                     (let [at (:type (a-by id))
                           bt (:type (b-by id))]
                       (when (not= at bt)
                         {:id   id
                          :name (:name (b-by id) (:name (a-by id)))
                          :from at :to bt}))))
             vec)
        required-changed
        (->> common
             (keep (fn [id]
                     (let [ar (:required? (a-by id))
                           br (:required? (b-by id))]
                       (when (not= ar br)
                         {:id   id
                          :name (:name (b-by id) (:name (a-by id)))
                          :from ar :to br}))))
             vec)]
    (cond-> {:added             (mapv b-by added-ids)
             :dropped           (mapv a-by drop-ids)
             :renamed           renamed
             :type-changed      type-changed
             :required-changed  required-changed}
      (and (map? a) (contains? a :schema-id)) (assoc :from (:schema-id a))
      (and (map? b) (contains? b :schema-id)) (assoc :to   (:schema-id b)))))

(defn empty-diff?
  "True when `d` records no structural changes."
  [d]
  (every? empty? ((juxt :added :dropped :renamed :type-changed :required-changed) d)))

(defn evolution
  "Diff every adjacent pair of schemas in `schemas` (oldest-first) and
   return only the diffs that record at least one change.

   Useful for rendering the schema-evolution timeline (PRD view 5)."
  [schemas]
  (->> schemas
       (partition 2 1)
       (map (fn [[a b]] (diff a b)))
       (remove empty-diff?)
       vec))
