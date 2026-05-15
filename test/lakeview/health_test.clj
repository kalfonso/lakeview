(ns lakeview.health-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.health :as h]))

(def ^:private healthy
  {:total-files            1000
   :small-files            0
   :total-bytes            268435456000  ; 1000 x 256 MiB
   :files-per-partition    {:p50 10 :p95 20 :max 25}
   :data-files             1000
   :delete-files           0
   :avg-files-per-manifest 1000
   :manifest-count         1
   :current-bytes          1000000000
   :all-referenced-bytes   1000000000})

(def ^:private degraded
  {:total-files            1000
   :small-files            900
   :total-bytes            900000000000      ; 900 GiB, well above the noise floor
   :files-per-partition    {:p50 500 :p95 800 :max 1000}
   :data-files             1000
   :delete-files           500
   :avg-files-per-manifest 25
   :manifest-count         200
   :current-bytes          1000000000
   :all-referenced-bytes   10000000000})

(defn- by-axis [findings axis]
  (some #(when (= axis (:axis %)) %) findings))

(deftest healthy-table-reports-all-ok
  (let [{:keys [findings]} (h/assess-table healthy)]
    (is (= 4 (count findings)))
    (is (every? #(= :ok (:severity %)) findings)
        (str "expected every axis :ok, got " (mapv :severity findings)))))

(deftest degraded-table-trips-multiple-axes
  (let [{:keys [findings]} (h/assess-table degraded)]
    (is (= :act (:severity (by-axis findings :small-files)))
        "90% small files -> :act")
    (is (= :act (:severity (by-axis findings :delete-burden)))
        "0.5 delete-to-data ratio -> :act")
    (is (= :act (:severity (by-axis findings :manifest-bloat)))
        "25 avg files/manifest -> :act")
    (is (= :act (:severity (by-axis findings :storage-bloat)))
        "10x bloat -> :act")))

(deftest empty-table-does-not-blow-up
  (let [m {:total-files 0 :small-files 0 :total-bytes 0
           :data-files 0 :delete-files 0
           :avg-files-per-manifest 0 :manifest-count 0
           :current-bytes 0 :all-referenced-bytes 0}
        {:keys [findings]} (h/assess-table m)]
    (is (= 4 (count findings)))
    (is (every? #(= :ok (:severity %)) findings)
        "an empty table has nothing to be wrong about")))

(deftest small-files-below-noise-floor-stays-ok
  ;; Issue #94 follow-up: a table with 6 tiny files totalling 1.5 MiB
  ;; does NOT have a query-performance problem. The old rule flagged
  ;; this as :act on ratio alone; the new rule gates on absolute
  ;; scale first.
  (let [m {:total-files 6 :small-files 6 :total-bytes 1500000
           :files-per-partition {:p50 1 :p95 1 :max 1}}
        f (-> m h/assess-table :findings (by-axis :small-files))]
    (is (= :ok (:severity f)))
    (is (.contains ^String (:headline f) "below scan-impact threshold"))))

(deftest small-files-act-on-bad-per-partition-fanout
  ;; Above the noise floor, severity comes from files-per-partition p95.
  ;; A 200 GiB table with 5,000 files in the worst partition is :act
  ;; -- planning will stall on a partition-pruned query.
  (let [m {:total-files 50000 :small-files 0 :total-bytes 214748364800
           :files-per-partition {:p50 100 :p95 600 :max 5000}}
        f (-> m h/assess-table :findings (by-axis :small-files))]
    (is (= :act (:severity f)))
    (is (.contains ^String (:headline f) "worst partition"))))

(deftest small-files-act-on-ratio-when-large-table
  ;; A 5 GiB table where 90% of 1,500 files are <32 MiB still scans
  ;; slowly per query; legacy ratio rule fires.
  (let [m {:total-files 1500 :small-files 1350 :total-bytes 5368709120
           :files-per-partition {:p50 30 :p95 50 :max 60}}
        f (-> m h/assess-table :findings (by-axis :small-files))]
    (is (= :act (:severity f)))))

(deftest small-files-watch-on-bad-p95
  (let [m {:total-files 5000 :small-files 0 :total-bytes 214748364800
           :files-per-partition {:p50 50 :p95 150 :max 200}}
        f (-> m h/assess-table :findings (by-axis :small-files))]
    (is (= :watch (:severity f)))))

(deftest delete-burden-watch-band
  (let [m {:data-files 100 :delete-files 10}
        f (-> m h/assess-table :findings (by-axis :delete-burden))]
    (is (= :watch (:severity f))
        "10% delete ratio -> :watch")))

(deftest delete-burden-ok-on-append-only
  (let [m {:data-files 100 :delete-files 0}
        f (-> m h/assess-table :findings (by-axis :delete-burden))]
    (is (= :ok (:severity f)))
    (is (.contains ^String (:detail f) "Append-only"))))

(deftest manifest-bloat-bands
  (testing ":act under 50 files/manifest"
    (is (= :act
           (-> {:avg-files-per-manifest 25 :manifest-count 4}
               h/assess-table :findings (by-axis :manifest-bloat) :severity))))
  (testing ":watch between 50 and 500"
    (is (= :watch
           (-> {:avg-files-per-manifest 100 :manifest-count 4}
               h/assess-table :findings (by-axis :manifest-bloat) :severity))))
  (testing ":ok at 500+"
    (is (= :ok
           (-> {:avg-files-per-manifest 800 :manifest-count 4}
               h/assess-table :findings (by-axis :manifest-bloat) :severity)))))

(deftest storage-bloat-multiplier-derives-severity
  (testing "1.0x -> :ok"
    (is (= :ok
           (-> {:current-bytes 1000 :all-referenced-bytes 1000}
               h/assess-table :findings (by-axis :storage-bloat) :severity))))
  (testing "2x -> :watch"
    (is (= :watch
           (-> {:current-bytes 1000 :all-referenced-bytes 2000}
               h/assess-table :findings (by-axis :storage-bloat) :severity))))
  (testing "5x -> :act"
    (is (= :act
           (-> {:current-bytes 1000 :all-referenced-bytes 5000}
               h/assess-table :findings (by-axis :storage-bloat) :severity))))
  (testing "current=0 with history -> :act"
    (let [f (-> {:current-bytes 0 :all-referenced-bytes 1000}
                h/assess-table :findings (by-axis :storage-bloat))]
      (is (= :act (:severity f)))
      (is (.contains ^String (:headline f) "history references bytes")))))

(deftest rank-debt-sorts-by-worst-severity
  (let [t1 {:table-ref {:catalog "c" :schema "s" :table "good"}
            :metrics   healthy}
        t2 {:table-ref {:catalog "c" :schema "s" :table "bad"}
            :metrics   degraded}
        ranked (h/rank-debt [t1 t2])]
    (is (= 2 (count ranked)))
    (is (= "bad" (-> ranked first :table-ref :table))
        "degraded table ranks first")
    (is (= "good" (-> ranked second :table-ref :table)))))

(deftest axes-list-pins-rendering-order
  ;; UI renders the findings top-to-bottom in this order. A future
  ;; refactor that reorders silently would change every operator's
  ;; mental map of where to look.
  (is (= [:small-files :delete-burden :manifest-bloat :storage-bloat]
         (mapv first h/axes))))
