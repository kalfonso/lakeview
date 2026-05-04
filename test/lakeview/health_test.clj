(ns lakeview.health-test
  (:require [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [lakeview.health :as h]))

(def ^:private healthy
  {:total-files            1000
   :small-files            0
   :data-files             1000
   :delete-files           0
   :avg-files-per-manifest 1000
   :manifest-count         1
   :current-bytes          1000000000
   :all-referenced-bytes   1000000000})

(def ^:private degraded
  {:total-files            1000
   :small-files            900
   :data-files             1000
   :delete-files           500
   :avg-files-per-manifest 50
   :manifest-count         200
   :current-bytes          1000000000
   :all-referenced-bytes   10000000000})

(deftest healthy-table-scores-100
  (let [{:keys [score components]} (h/score-table healthy)]
    (is (= 100 score))
    (is (= 100 (get-in components [:small-files :score])))
    (is (= 100 (get-in components [:storage-bloat :score])))))

(deftest degraded-table-scores-low
  (let [{:keys [score components]} (h/score-table degraded)]
    (is (< score 30) (str "expected low score, got " score))
    (is (< (get-in components [:small-files :score]) 20))
    (is (zero? (get-in components [:storage-bloat :score]))
        "10x storage multiplier saturates the storage-bloat penalty")))

(deftest empty-table-does-not-divide-by-zero
  (let [m {:total-files 0 :small-files 0 :data-files 0 :delete-files 0
           :avg-files-per-manifest 0 :manifest-count 0
           :current-bytes 0 :all-referenced-bytes 0}
        {:keys [score]} (h/score-table m)]
    (is (number? score))
    (is (<= 0 score 100))))

(deftest weights-sum-to-one
  (let [{:keys [weights]} (h/score-table healthy)]
    (is (= 1.0 (reduce + (vals weights))))))

(deftest small-files-component-linear
  (testing "half small files -> ~50"
    (is (= 50 (:score (h/small-files-component
                        {:total-files 1000 :small-files 500})))))
  (testing "no files -> perfect (nothing to be small)"
    (is (= 100 (:score (h/small-files-component
                         {:total-files 0 :small-files 0}))))))

(deftest delete-burden-saturates
  (testing "more deletes than data still bottoms out at 0"
    (is (zero? (:score (h/delete-burden-component
                         {:data-files 100 :delete-files 200}))))))

(deftest storage-bloat-bands
  (testing "1x storage -> 100"
    (is (= 100 (:score (h/storage-bloat-component
                         {:current-bytes 1000 :all-referenced-bytes 1000})))))
  (testing "10x storage -> 0"
    (is (zero? (:score (h/storage-bloat-component
                         {:current-bytes 1000 :all-referenced-bytes 10000})))))
  (testing "5.5x storage -> ~50"
    (let [s (:score (h/storage-bloat-component
                      {:current-bytes 1000 :all-referenced-bytes 5500}))]
      (is (<= 45 s 55) (str "got " s)))))

(deftest rank-debt-orders-worst-first
  (let [tables [{:table-ref :a :metrics healthy}
                {:table-ref :b :metrics degraded}
                {:table-ref :c :metrics (assoc healthy :small-files 100)}]
        ranked (h/rank-debt tables)]
    (is (= [:b :c :a] (map :table-ref ranked))
        "lowest score appears first")))

(deftest degenerate-zero-does-not-mask-broken-metadata
  (testing "manifest-count = 0 with non-zero avg is contradictory data, score 0 (was 100)"
    (let [c (h/manifest-bloat-component {:manifest-count 0 :avg-files-per-manifest 999})]
      (is (zero? (:score c)))))
  (testing "current-bytes = 0 with non-zero history is infinite bloat, score 0 (was 100)"
    (let [c (h/storage-bloat-component {:current-bytes 0 :all-referenced-bytes 1000000000000})]
      (is (zero? (:score c)))))
  (testing "truly empty table (both zero) is still 100"
    (let [c (h/storage-bloat-component {:current-bytes 0 :all-referenced-bytes 0})]
      (is (= 100 (:score c))))))

(deftest output-ratio-is-bounded
  (testing "delete-burden displayed ratio caps at 1.0 even when deletes >> data"
    (let [c (h/delete-burden-component {:data-files 10 :delete-files 1000})]
      (is (= 1.0 (:ratio c)) "displayed ratio matches the bound used for scoring")
      (is (zero? (:score c))))))

(deftest negative-inputs-are-clamped
  (testing "a stray negative count does not produce a negative ratio in the output"
    (let [c (h/small-files-component {:total-files 100 :small-files -5})]
      (is (= 0 (:small-files c)))
      (is (>= (:ratio c) 0.0)))))

(deftest saturated-storage-bloat-is-jsonb-safe
  (testing "saturated case (current=0, history>0) carries :saturated? flag, no ##Inf"
    (let [c (h/storage-bloat-component
             {:current-bytes 0 :all-referenced-bytes 1000000000000})]
      (is (true? (:saturated? c)))
      (is (nil? (:multiplier c))
          "multiplier must not be ##Inf -- jsonista emits the bare 'Infinity' literal which Postgres JSONB rejects")
      (is (zero? (:score c)))))
  (testing "non-saturated cases set :saturated? false"
    (is (false? (:saturated? (h/storage-bloat-component
                              {:current-bytes 1000 :all-referenced-bytes 5500}))))
    (is (false? (:saturated? (h/storage-bloat-component
                              {:current-bytes 0 :all-referenced-bytes 0})))))
  (testing "score-table output serializes to valid JSON without Infinity/NaN tokens"
    (let [degenerate {:total-files 0 :small-files 0 :data-files 0 :delete-files 0
                      :avg-files-per-manifest 0 :manifest-count 0
                      :current-bytes 0 :all-referenced-bytes 1000000000000}
          serialized (json/write-value-as-string (h/score-table degenerate))]
      (is (not (clojure.string/includes? serialized "Infinity"))
          (str "serialized health score must be valid JSON, got: " serialized))
      (is (not (clojure.string/includes? serialized "NaN"))
          (str "serialized health score must be valid JSON, got: " serialized)))))
