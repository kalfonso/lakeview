(ns lakeview.debt-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.debt :as debt]
            [lakeview.health :as h]))

(def ^:private tiny-files-table
  "Small-file debt dominates."
  {:table-ref :events
   :metrics {:total-files 1000 :small-files 800
             :data-files 1000 :delete-files 0
             :avg-files-per-manifest 1000 :manifest-count 1
             :current-bytes 1000000 :all-referenced-bytes 1000000}})

(def ^:private delete-heavy-table
  "Delete-burden debt dominates."
  {:table-ref :orders
   :metrics {:total-files 1000 :small-files 0
             :data-files 1000 :delete-files 700
             :avg-files-per-manifest 1000 :manifest-count 1
             :current-bytes 1000000 :all-referenced-bytes 1000000}})

(def ^:private bloated-history-table
  "Time-travel/storage bloat dominates."
  {:table-ref :ledger
   :metrics {:total-files 1000 :small-files 0
             :data-files 1000 :delete-files 0
             :avg-files-per-manifest 1000 :manifest-count 1
             :current-bytes 1000000 :all-referenced-bytes 8000000}})

(def ^:private fragmented-manifests-table
  "Manifest fragmentation dominates."
  {:table-ref :sessions
   :metrics {:total-files 1000 :small-files 0
             :data-files 1000 :delete-files 0
             :avg-files-per-manifest 50 :manifest-count 200
             :current-bytes 1000000 :all-referenced-bytes 1000000}})

(def ^:private healthy-table
  {:table-ref :catalog
   :metrics {:total-files 1000 :small-files 0
             :data-files 1000 :delete-files 0
             :avg-files-per-manifest 1000 :manifest-count 1
             :current-bytes 1000000 :all-referenced-bytes 1000000}})

(defn- score-all [tables]
  (h/rank-debt tables))

(deftest rank-by-axis-puts-worst-offender-first
  (let [scored (score-all [tiny-files-table delete-heavy-table
                           bloated-history-table healthy-table])
        ranked (debt/rank-by-axis scored)]
    (is (= :events  (-> ranked :small-files   first :table-ref)))
    (is (= 800      (-> ranked :small-files   first :magnitude)))
    (is (= :orders  (-> ranked :delete-burden first :table-ref)))
    (is (= 700      (-> ranked :delete-burden first :magnitude)))
    (is (= :ledger  (-> ranked :storage-bloat first :table-ref)))
    (is (= 7000000  (-> ranked :storage-bloat first :magnitude)))))

(deftest rank-by-axis-drops-zero-magnitude-entries
  (let [scored (score-all [healthy-table])
        ranked (debt/rank-by-axis scored)]
    (testing "a fully healthy table contributes to no axis"
      (is (empty? (:small-files ranked)))
      (is (empty? (:delete-burden ranked)))
      (is (empty? (:storage-bloat ranked)))
      (is (empty? (:manifest-bloat ranked))))))

(deftest rank-by-axis-respects-top-n
  (let [tables (mapv (fn [i]
                       (-> tiny-files-table
                           (assoc :table-ref (keyword (str "t" i)))
                           (assoc-in [:metrics :small-files] (+ 100 i))))
                     (range 15))
        scored (score-all tables)
        ranked (debt/rank-by-axis scored 5)]
    (is (= 5 (count (:small-files ranked))))
    (is (= :t14 (-> ranked :small-files first :table-ref))
        "highest small-files count is t14 (114) - it leads")))

(deftest summarize-totals-only-contributors
  (let [scored (score-all [tiny-files-table delete-heavy-table healthy-table])
        s      (debt/summarize scored)]
    (is (= 800 (get-in s [:small-files :total])))
    (is (= 1   (get-in s [:small-files :tables])))
    (is (= 700 (get-in s [:delete-burden :total])))
    (is (= 1   (get-in s [:delete-burden :tables])))
    (is (= 0   (get-in s [:storage-bloat :total])))
    (is (= 0   (get-in s [:storage-bloat :tables]))
        "no table contributes -> zero count, not nil")))

(deftest recommend-targets-the-worst-component
  (let [scored        (score-all [tiny-files-table delete-heavy-table
                                  bloated-history-table fragmented-manifests-table
                                  healthy-table])
        recs          (debt/recommend scored)
        by-table      (into {} (map (juxt :table-ref identity)) recs)]
    (is (= :small-files
           (-> by-table :events :actions first :axis)))
    (is (= :delete-burden
           (-> by-table :orders :actions first :axis)))
    (is (= :storage-bloat
           (-> by-table :ledger :actions first :axis)))
    (is (= :manifest-bloat
           (-> by-table :sessions :actions first :axis)))
    (testing "fully healthy tables get no actions"
      (is (empty? (-> by-table :catalog :actions))))))

(deftest recommend-includes-actionable-text
  (let [recs (debt/recommend (score-all [tiny-files-table]))
        a    (-> recs first :actions first)]
    (is (string? (:action a)))
    (is (re-find #"compact" (clojure.string/lower-case (:action a)))
        "small-files axis maps to a compaction action")))

(deftest analyze-bundles-summary-axes-and-recommendations
  (let [scored (score-all [tiny-files-table delete-heavy-table healthy-table])
        out    (debt/analyze scored)]
    (is (= #{:summary :by-axis :recommendations} (set (keys out))))
    (is (= 3 (count (:recommendations out))))
    (is (= 800 (-> out :by-axis :small-files first :magnitude)))
    (is (= 700 (-> out :summary :delete-burden :total)))))

(deftest analyze-respects-top-n-option
  (let [tables (mapv (fn [i]
                       (-> tiny-files-table
                           (assoc :table-ref (keyword (str "t" i)))
                           (assoc-in [:metrics :small-files] (+ 100 i))))
                     (range 12))
        scored (score-all tables)
        out    (debt/analyze scored {:top-n 3})]
    (is (= 3 (count (-> out :by-axis :small-files))))
    (is (= 12 (count (:recommendations out)))
        "recommendations are not capped by top-n")))

(deftest analyze-empty-input-returns-empty-shape
  (let [out (debt/analyze [])]
    (is (= [] (:recommendations out)))
    (is (every? #{0} (map :total (vals (:summary out)))))
    (is (every? empty? (vals (:by-axis out))))))
