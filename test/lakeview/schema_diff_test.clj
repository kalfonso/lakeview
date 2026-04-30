(ns lakeview.schema-diff-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.schema-diff :as sd]))

(def ^:private s1
  {:schema-id 1
   :columns [{:id 1 :name "event_id" :type "long"      :required? true}
             {:id 2 :name "ts"       :type "timestamp" :required? true}
             {:id 3 :name "props"    :type "map<string,string>" :required? false}]})

;; rename props -> properties, add user_id, drop ts, change event_id type
(def ^:private s2
  {:schema-id 2
   :columns [{:id 1 :name "event_id"    :type "string"           :required? true}
             {:id 3 :name "properties"  :type "map<string,string>" :required? false}
             {:id 4 :name "user_id"     :type "long"             :required? false}]})

(deftest diff-detects-additions
  (let [d (sd/diff s1 s2)]
    (is (= [{:id 4 :name "user_id" :type "long" :required? false}]
           (:added d)))))

(deftest diff-detects-drops
  (let [d (sd/diff s1 s2)]
    (is (= [{:id 2 :name "ts" :type "timestamp" :required? true}]
           (:dropped d)))))

(deftest diff-detects-renames
  (let [d (sd/diff s1 s2)]
    (is (= [{:id 3 :from "props" :to "properties"}]
           (:renamed d)))))

(deftest diff-detects-type-changes
  (let [d (sd/diff s1 s2)]
    (is (= [{:id 1 :name "event_id" :from "long" :to "string"}]
           (:type-changed d)))))

(deftest diff-detects-required-flips
  (let [a {:columns [{:id 1 :name "x" :type "int" :required? true}]}
        b {:columns [{:id 1 :name "x" :type "int" :required? false}]}]
    (is (= [{:id 1 :name "x" :from true :to false}]
           (:required-changed (sd/diff a b))))))

(deftest diff-records-schema-ids-when-present
  (let [d (sd/diff s1 s2)]
    (is (= 1 (:from d)))
    (is (= 2 (:to d)))))

(deftest diff-accepts-bare-column-seqs
  (let [a [{:id 1 :name "x" :type "int" :required? true}]
        b [{:id 1 :name "x" :type "int" :required? true}
           {:id 2 :name "y" :type "long" :required? false}]
        d (sd/diff a b)]
    (is (= 1 (count (:added d))))
    (is (not (contains? d :from)))
    (is (not (contains? d :to)))))

(deftest empty-diff?-true-when-identical
  (is (sd/empty-diff? (sd/diff s1 s1))))

(deftest empty-diff?-false-when-anything-changed
  (is (not (sd/empty-diff? (sd/diff s1 s2)))))

(deftest evolution-skips-no-op-pairs
  ;; s1 -> s1 (no change) -> s2 should yield exactly one diff.
  (let [evo (sd/evolution [s1 s1 s2])]
    (is (= 1 (count evo)))
    (is (= 1 (:from (first evo))))
    (is (= 2 (:to (first evo))))))

(deftest evolution-on-stable-history-is-empty
  (is (= [] (sd/evolution [s1 s1 s1]))))

(deftest renamed-and-type-changed-are-independent
  ;; Single column, both renamed and retyped: appears in both lists.
  (let [a {:columns [{:id 9 :name "old"  :type "int"  :required? true}]}
        b {:columns [{:id 9 :name "new" :type "long" :required? true}]}
        d (sd/diff a b)]
    (is (= 1 (count (:renamed d))))
    (is (= 1 (count (:type-changed d))))))

(deftest duplicate-column-ids-throw
  ;; Iceberg disallows duplicate ids; a misbehaving catalog adapter
  ;; could violate it. Surface as a finding rather than collapse silently.
  (let [bad {:columns [{:id 1 :name "a" :type "int" :required? true}
                       {:id 1 :name "duplicate" :type "int" :required? true}]}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate"
          (sd/diff bad s2)))))

(deftest nil-type-is-treated-as-a-distinct-value
  ;; A type that goes from "long" to nil (or vice versa) used to be
  ;; silently treated as no change because of the (and at bt) guard.
  (let [a {:columns [{:id 1 :name "x" :type "long" :required? true}]}
        b {:columns [{:id 1 :name "x" :type nil    :required? true}]}
        d (sd/diff a b)]
    (is (= 1 (count (:type-changed d))))
    (is (= "long" (-> d :type-changed first :from)))
    (is (nil? (-> d :type-changed first :to)))))
