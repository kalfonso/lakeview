(ns lakeview.timeline-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.timeline :as tl]))

(def ^:private rows
  ;; Three days, four commits, two operations, two engines, one schema bump.
  [{:snapshot_id 1 :parent_id nil :committed_at "2026-04-28T10:00:00Z"
    :operation "append"   :files_added 5  :files_deleted 0
    :engine "spark" :schema_id 1}
   {:snapshot_id 2 :parent_id 1 :committed_at "2026-04-28T18:30:00Z"
    :operation "append"   :files_added 3  :files_deleted 0
    :engine "spark" :schema_id 1}
   {:snapshot_id 3 :parent_id 2 :committed_at "2026-04-29T07:15:00Z"
    :operation "overwrite" :files_added 10 :files_deleted 7
    :engine "trino" :schema_id 2}
   {:snapshot_id 4 :parent_id 3 :committed_at "2026-04-30T01:00:00Z"
    :operation "delete"   :files_added 0  :files_deleted 4
    :engine nil     :schema_id 2}])

(deftest churn-totals-sums-deltas
  (let [t (tl/churn-totals rows)]
    (is (= 4  (:commits t)))
    (is (= 18 (:files-added t)))
    (is (= 11 (:files-deleted t)))))

(deftest churn-totals-coerces-string-deltas-from-trino
  ;; Trino's `element_at(summary, 'added-data-files')` returns the
  ;; count as varchar; the analytics layer must coerce or the reduce
  ;; in churn-totals throws ClassCastException at runtime.
  (let [t (tl/churn-totals [{:operation "append"   :files_added "10" :files_deleted "0"}
                            {:operation "overwrite" :files_added "5"  :files_deleted "3"}])]
    (is (= 2  (:commits t)))
    (is (= 15 (:files-added t)))
    (is (= 3  (:files-deleted t)))))

(deftest churn-totals-handles-nil-deltas
  (let [t (tl/churn-totals [{:operation "append"}])]
    (is (= 1 (:commits t)))
    (is (= 0 (:files-added t)))
    (is (= 0 (:files-deleted t)))))

(deftest operation-mix-counts-by-type
  (let [m (tl/operation-mix rows)]
    (is (= {"append" 2 "overwrite" 1 "delete" 1} (into {} m)))
    (is (= "append" (ffirst m))
        "highest-count operation should be first")))

(deftest engine-mix-buckets-nil-as-unknown
  (is (= {"spark" 2 "trino" 1 "unknown" 1}
         (into {} (tl/engine-mix rows)))))

(deftest daily-buckets-groups-by-utc-day
  (let [days (tl/daily-buckets rows)]
    (is (= ["2026-04-28" "2026-04-29" "2026-04-30"]
           (mapv :day days)))
    (is (= [2 1 1] (mapv :commits days)))
    (is (= [8 10 0] (mapv :files-added days)))
    (is (= [0 7 4]  (mapv :files-deleted days)))))

(deftest daily-buckets-skips-rows-without-timestamps
  (let [days (tl/daily-buckets [{:operation "append" :files_added 1}])]
    (is (= [] days))))

(deftest schema-transitions-detects-id-changes
  (let [trans (tl/schema-transitions rows)]
    (is (= 1 (count trans)))
    (is (= {:from 1 :to 2 :snapshot-id 3
            :committed-at "2026-04-29T07:15:00Z"}
           (first trans)))))

(deftest schema-transitions-stable-under-shuffle
  ;; Re-ordering the input should not change the detected transition;
  ;; analyze sorts by committed_at internally.
  (let [shuffled (reverse rows)]
    (is (= (tl/schema-transitions rows)
           (tl/schema-transitions shuffled)))))

(deftest schema-transitions-empty-when-no-change
  (let [stable (mapv #(assoc % :schema_id 7) rows)]
    (is (= [] (tl/schema-transitions stable)))))

(deftest schema-transitions-skips-rows-without-committed-at
  ;; Run 14 finding: a row with :schema_id but no :committed_at used to
  ;; sort to the end via Long/MAX_VALUE, then partition with the previous
  ;; row produced a phantom backwards transition.
  (let [rs [{:snapshot_id 1 :schema_id 1}
            {:snapshot_id 2 :committed_at "2026-04-29T07:15:00Z" :schema_id 2}]]
    (is (= [] (tl/schema-transitions rs)))))

(deftest analyze-bundles-every-summary
  (let [a (tl/analyze rows)]
    (is (= #{:totals :operations :engines :daily :transitions}
           (set (keys a))))
    (is (= 4 (-> a :totals :commits)))
    (is (= 3 (count (:daily a))))
    (is (= 1 (count (:transitions a))))))

(deftest analyze-empty-rows
  (let [a (tl/analyze [])]
    (is (= 0 (-> a :totals :commits)))
    (is (= [] (:daily a)))
    (is (= [] (:transitions a)))))
