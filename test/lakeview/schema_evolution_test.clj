(ns lakeview.schema-evolution-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.schema-evolution :as evo]))

(def ^:private s0
  {:schema-id 0
   :fields    [{:id 1 :name "kafka_metadata"    :type "struct<topic string>" :required? false :doc ""}
               {:id 2 :name "archival_metadata" :type "struct<received_at timestamptz>" :required? false :doc ""}
               {:id 3 :name "value_bytes"       :type "binary"               :required? false :doc ""}]})

(def ^:private s1-add
  {:schema-id 1
   :fields    (conj (:fields s0)
                    {:id 4 :name "value" :type "struct<message_id string>"
                     :required? false :doc ""})})

(def ^:private s2-type
  {:schema-id 2
   :fields    (mapv (fn [f]
                      (if (= 1 (:id f))
                        (assoc f :type "struct<topic string, partition int>")
                        f))
                    (:fields s1-add))})

(def ^:private s3-rename
  {:schema-id 3
   :fields    (mapv (fn [f]
                      (if (= 3 (:id f))
                        (assoc f :name "raw_payload")
                        f))
                    (:fields s2-type))})

(def ^:private s4-drop
  {:schema-id 4
   :fields    (filterv (fn [f] (not= 4 (:id f))) (:fields s3-rename))})

(def ^:private snapshots
  [{:snapshot-id 100 :committed-at-ms 1000 :schema-id 0}
   {:snapshot-id 101 :committed-at-ms 2000 :schema-id 1}
   {:snapshot-id 102 :committed-at-ms 3000 :schema-id 2}
   {:snapshot-id 103 :committed-at-ms 4000 :schema-id 3}
   {:snapshot-id 104 :committed-at-ms 5000 :schema-id 4}])

(deftest ^:unit initial-schema-emits-add-row-per-field
  (let [rows (evo/compute-evolution [s0] snapshots)
        kinds (mapv :kind rows)]
    (is (= 3 (count rows)))
    (is (every? #(= :add %) kinds))
    (testing "committed-at-ms binds to the earliest snapshot using the schema"
      (is (every? #(= 1000 (:committed-at-ms %)) rows)))))

(deftest ^:unit detects-added-field
  (let [rows (evo/compute-evolution [s0 s1-add] snapshots)
        adds (filter #(= :add (:kind %)) rows)
        new  (first (filter #(= 1 (:schema-id %)) adds))]
    (is (some? new))
    (is (= "value" (:field new)))
    (is (= 4 (:column-id new)))
    (is (= "struct<message_id string> (nullable)" (:detail new)))
    (is (= 2000 (:committed-at-ms new)))))

(deftest ^:unit detects-type-change
  (let [rows  (evo/compute-evolution [s0 s1-add s2-type] snapshots)
        types (filter #(= :type (:kind %)) rows)
        chg   (first types)]
    (is (= 1 (count types)))
    (is (= "kafka_metadata" (:field chg)))
    (is (= "struct<topic string>" (:from-type chg)))
    (is (= "struct<topic string, partition int>" (:to-type chg)))
    (is (= 1 (:column-id chg)) "stable column id is preserved")))

(deftest ^:unit detects-rename
  (let [rows (evo/compute-evolution [s0 s1-add s2-type s3-rename] snapshots)
        rens (filter #(= :rename (:kind %)) rows)
        ren  (first rens)]
    (is (= 1 (count rens)))
    (is (= "value_bytes -> raw_payload" (:field ren)))
    (is (= 3 (:column-id ren)))
    (is (= "column id 3 preserved" (:detail ren)))))

(deftest ^:unit detects-drop
  (let [rows  (evo/compute-evolution [s0 s1-add s2-type s3-rename s4-drop] snapshots)
        drops (filter #(= :drop (:kind %)) rows)
        d     (first drops)]
    (is (= 1 (count drops)))
    (is (= "value" (:field d)))
    (is (= 4 (:column-id d)))
    (is (= "struct<message_id string> - removed" (:detail d)))))

(deftest ^:unit ordering-newest-schema-first
  (let [rows (evo/compute-evolution [s0 s1-add s2-type s3-rename s4-drop] snapshots)
        ids  (mapv :schema-id rows)]
    (is (= ids (sort > ids))
        (str "rows must be ordered newest-schema-first, got " ids))))

(deftest ^:unit rename-and-type-on-same-field-emit-two-rows
  ;; A schema bump that both renames the field AND changes its type
  ;; should surface BOTH rows. Otherwise operators auditing a column's
  ;; lifecycle would see "rename" but miss "type widened".
  (let [s5 {:schema-id 5
            :fields    [{:id 3 :name "raw_payload_v2"
                         :type "string"
                         :required? false :doc ""}]}
        s4-min {:schema-id 4
                :fields    [{:id 3 :name "raw_payload"
                             :type "binary"
                             :required? false :doc ""}]}
        rows (evo/compute-evolution [s4-min s5] [{:schema-id 5 :committed-at-ms 9000}])
        kinds (set (map :kind rows))]
    (is (contains? kinds :rename))
    (is (contains? kinds :type))))

(deftest ^:unit nil-committed-at-when-no-snapshot
  (let [s {:schema-id 7 :fields [{:id 1 :name "x" :type "int" :required? false :doc ""}]}
        rows (evo/compute-evolution [s] [])]
    (is (= 1 (count rows)))
    (is (nil? (:committed-at-ms (first rows))))))

(deftest ^:unit wire-payload-shape
  (let [payload (evo/evolution-view-payload
                 [s0 s1-add s2-type s3-rename s4-drop]
                 snapshots)]
    (is (= #{:schemas :changes :totals} (set (keys payload))))
    (testing "schemas listed newest-first with iso committed-at"
      (let [ids (mapv :schema-id (:schemas payload))]
        (is (= [4 3 2 1 0] ids))
        (is (every? :committed-at (:schemas payload)))))
    (testing "changes :kind serialized as a string for JSON"
      (is (every? string? (map :kind (:changes payload)))))
    (testing "totals"
      (is (= {:schema-count 5 :change-count (count (:changes payload))}
             (:totals payload))))))
