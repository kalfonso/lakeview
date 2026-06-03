(ns lakeview.views-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.views :as views]
            [lakeview.test-doubles :as td]))

(def ^:private tref
  {:catalog "iceberg" :schema "analytics" :table "events"})

(def ^:private tref2
  {:catalog "iceberg" :schema "analytics" :table "orders"})

(def ^:private healthy-stats
  ;; Metrics shape returned by `catalog/compute-table-stats`. Source of
  ;; truth post-#90: every view consumes this single bundle instead of
  ;; running per-view SQL.
  {:metrics {:total-files            1000
             :small-files            50
             :total-bytes            100000000000
             :small-file-bytes       1000000
             :partition-count        30
             :avg-file-size          100000000
             :p50-file-size          100000000
             :data-files             1000
             :delete-files           5
             :manifest-count         4
             :avg-files-per-manifest 250.0
             :total-manifest-bytes   800000
             :current-bytes          100000000000
             :all-referenced-bytes   120000000000
             :snapshot-count         5}
   :latest-added-bytes 10000000000
   :partitions         [{:partition "day=2026-04-30" :files 30
                         :bytes 100000000000 :records 1000}]
   :file-formats       [{:file-format "PARQUET" :files 1000
                         :bytes 100000000000}]
   :snapshots          []})

(deftest health-view-projects-findings-and-buckets
  ;; Issue #94: the composite score is gone; the wire shape now
  ;; carries `:findings` (per-axis severity-tagged signals) and
  ;; `:file-size-buckets` (histogram for the UI distribution chart).
  (let [stats  (assoc healthy-stats
                      :file-size-buckets
                      [{:bucket :tiny   :files 0 :bytes 0}
                       {:bucket :small  :files 50  :bytes 1000000}
                       {:bucket :medium :files 100 :bytes 999999999}
                       {:bucket :large  :files 850 :bytes 99000000000}
                       {:bucket :huge   :files 0   :bytes 0}])
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/health-view cat tref)]
    (is (= tref (:table-ref result)))
    (is (= 1000 (-> result :metrics :total-files)))
    (is (= 50   (-> result :metrics :small-files)))
    (is (= 1000 (-> result :metrics :data-files)))
    (is (= 5    (-> result :metrics :delete-files)))
    (is (= 250.0 (-> result :metrics :avg-files-per-manifest)))
    (testing "findings list has one entry per axis, in the canonical order"
      (is (= [:small-files :delete-burden :manifest-bloat :storage-bloat]
             (mapv :axis (:findings result)))))
    (testing "every finding carries a severity / headline / metric"
      (doseq [f (:findings result)]
        (is (contains? #{:ok :watch :act} (:severity f)))
        (is (string? (:headline f)))
        (is (map? (:metric f)))))
    (testing "no composite :health.score in the response"
      (is (not (contains? result :health))))
    (testing "file-size-buckets travel through verbatim"
      (is (= 5 (count (:file-size-buckets result))))
      (is (= [:tiny :small :medium :large :huge]
             (mapv :bucket (:file-size-buckets result)))))))

(deftest health-view-defaults-on-empty-stats
  (let [cat    (td/static-catalog {:stats-by-ref {tref {:metrics {}}}})
        result (views/health-view cat tref)]
    (is (= 0 (-> result :metrics :total-files)))
    (is (= 0 (-> result :metrics :data-files)))
    (testing "empty table reports every axis :ok"
      (is (every? #(= :ok (:severity %)) (:findings result))))
    (testing "no buckets stored -> empty vector, not nil"
      (is (= [] (:file-size-buckets result))))))

(deftest timeline-view-projects-snapshots-into-row-shape
  ;; Issue #90 rewrote the timeline path off Trino's $snapshots view onto
  ;; the catalog adapter's snapshot list. The output row shape (used by
  ;; both `timeline/analyze` and the UI) is preserved.
  (let [now-ms (System/currentTimeMillis)
        snaps  [{:snapshot-id 9 :parent-id 8
                 :committed-at-ms now-ms :operation "append"
                 :schema-id 1
                 :summary {"added-data-files" "3"
                           "engine-name"      "spark"}}]
        cat    (td/static-catalog {:snapshots-by-ref {tref snaps}})
        result (views/timeline-view cat tref 7)]
    (is (= 7 (:days result)))
    (let [row (first (:snapshots result))]
      (is (= 9       (:snapshot_id row)))
      (is (= "append" (:operation row)))
      (is (= 3       (:files_added row)))
      (is (= "spark" (:engine row))))
    (is (contains? result :summary))
    (is (= 1 (-> result :summary :totals :commits)))))

(deftest timeline-view-filters-by-day-window
  (let [now-ms       (System/currentTimeMillis)
        recent-ms    (- now-ms (* 2 86400000))    ; 2 days ago, kept
        old-ms       (- now-ms (* 100 86400000))  ; 100 days ago, dropped
        snaps        [{:snapshot-id 2 :committed-at-ms recent-ms
                       :operation "append" :summary {} :schema-id 1}
                      {:snapshot-id 1 :committed-at-ms old-ms
                       :operation "append" :summary {} :schema-id 0}]
        cat          (td/static-catalog {:snapshots-by-ref {tref snaps}})]
    (is (= [2] (mapv :snapshot_id (:snapshots (views/timeline-view cat tref 7)))))
    (is (= [2 1] (mapv :snapshot_id (:snapshots (views/timeline-view cat tref 365)))))))

(deftest storage-view-derives-bloat-multiplier
  (let [stats {:metrics {:current-bytes        100
                         :all-referenced-bytes 300
                         :snapshot-count       4}
               :latest-added-bytes 80
               :partitions   [{:partition "day=2026-04-30" :files 3
                               :bytes 60 :records 10}]
               :file-formats [{:file-format "PARQUET" :files 12 :bytes 80}
                              {:file-format "ORC"     :files 3  :bytes 20}]
               :snapshots    []}
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/storage-view cat tref 50)]
    (is (= 100 (:current-bytes result)))
    (is (= 300 (:all-referenced-bytes result)))
    (testing "time-travel = all-referenced - latest-added (issue #79 contract)"
      (is (= 220 (:time-travel-bytes result))))
    (is (= 3.0 (:bloat-multiplier result)))
    (is (= 1 (count (:partitions result))))
    (is (= [{:file-format "PARQUET" :files 12 :bytes 80}
            {:file-format "ORC"     :files 3  :bytes 20}]
           (:file-formats result)))))

(deftest storage-view-handles-empty-table
  (let [cat    (td/static-catalog {:stats-by-ref {tref {:metrics {}}}})
        result (views/storage-view cat tref 50)]
    (is (= 0 (:current-bytes result)))
    (is (= 0 (:all-referenced-bytes result)))
    (is (= 1.0 (:bloat-multiplier result)))
    (is (= 0 (:time-travel-bytes result)))))

(deftest storage-view-top-partitions-trims
  (let [stats {:metrics {:current-bytes 30 :all-referenced-bytes 30}
               :latest-added-bytes 0
               :partitions [{:partition "a" :files 1 :bytes 30 :records 10}
                            {:partition "b" :files 1 :bytes 20 :records 5}
                            {:partition "c" :files 1 :bytes 10 :records 2}]
               :file-formats []
               :snapshots []}
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/storage-view cat tref 2)]
    (is (= 2 (count (:partitions result)))
        "top-partitions caps the list")))

(deftest partitions-view-sorts-key-desc-and-defaults-to-10
  ;; Issue #104: the Partitions tab lists the "last N" partitions,
  ;; defined as the partition keys that sort last in lex order so a
  ;; date-style partition like `event_date=2026-05-21` lands above
  ;; `event_date=2026-05-20`. Default limit is 10 per the issue.
  (let [parts (vec
               (for [i (range 1 16)]
                 {:partition (str "event_date=2026-05-" (format "%02d" i))
                  :files i :bytes (* i 1000) :records (* i 100)}))
        stats  {:metrics {} :partitions parts}
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/partitions-view cat tref {})]
    (is (= tref (:table-ref result)))
    (is (= 15 (:partition-count result)))
    (is (= 15 (:filtered-count result)))
    (is (= 10 (:limit result)))
    (is (= "" (:search result)))
    (testing "sorted by partition key desc -- newest dates first"
      (let [keys-out (mapv :partition (:partitions result))]
        (is (= "event_date=2026-05-15" (first keys-out)))
        (is (= "event_date=2026-05-06" (last keys-out)))
        (is (= 10 (count keys-out)))))))

(deftest partitions-view-honours-limit
  (let [parts  [{:partition "p=c" :files 1 :bytes 100 :records 1}
                {:partition "p=b" :files 1 :bytes 100 :records 1}
                {:partition "p=a" :files 1 :bytes 100 :records 1}]
        stats  {:metrics {} :partitions parts}
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/partitions-view cat tref {:limit 2})]
    (is (= 2 (count (:partitions result))))
    (is (= ["p=c" "p=b"] (mapv :partition (:partitions result))))
    (is (= 2 (:limit result)))))

(deftest partitions-view-substring-search-case-insensitive
  (let [parts  [{:partition "country=US" :files 5 :bytes 500 :records 10}
                {:partition "country=UK" :files 3 :bytes 300 :records 8}
                {:partition "country=DE" :files 2 :bytes 200 :records 4}]
        stats  {:metrics {} :partitions parts}
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/partitions-view cat tref {:search "uk"})]
    (testing "filter is case-insensitive substring on the partition key"
      (is (= ["country=UK"] (mapv :partition (:partitions result))))
      (is (= 1 (:filtered-count result)))
      (is (= 3 (:partition-count result)))
      (is (= "uk" (:search result))))))

(deftest partitions-view-search-then-limit
  (let [parts  (vec
                (for [i (range 1 20)]
                  {:partition (str "day=2026-05-" (format "%02d" i))
                   :files 1 :bytes 100 :records 10}))
        stats  {:metrics {} :partitions parts}
        cat    (td/static-catalog {:stats-by-ref {tref stats}})
        result (views/partitions-view cat tref {:search "2026-05-1"
                                                :limit 3})]
    (testing "search narrows to 10 (2026-05-10..19); limit caps at 3"
      (is (= 10 (:filtered-count result)))
      (is (= 3 (count (:partitions result))))
      (is (= ["day=2026-05-19" "day=2026-05-18" "day=2026-05-17"]
             (mapv :partition (:partitions result)))))))

(deftest partitions-view-empty-table
  (let [cat    (td/static-catalog {:stats-by-ref {tref {:metrics {}}}})
        result (views/partitions-view cat tref {})]
    (is (= 0 (:partition-count result)))
    (is (= 0 (:filtered-count result)))
    (is (= [] (:partitions result)))))

(deftest debt-view-orders-by-lowest-score
  (let [bad  {:metrics {:total-files 100 :small-files 90 :total-bytes 1
                        :small-file-bytes 1 :partition-count 1
                        :avg-file-size 1 :p50-file-size 1
                        :data-files 100 :delete-files 0
                        :manifest-count 1 :total-manifest-bytes 1
                        :avg-files-per-manifest 100.0
                        :current-bytes 1 :all-referenced-bytes 1
                        :snapshot-count 1}}
        good {:metrics {:total-files 100 :small-files 0 :total-bytes 1
                        :small-file-bytes 0 :partition-count 1
                        :avg-file-size 1 :p50-file-size 1
                        :data-files 100 :delete-files 0
                        :manifest-count 1 :total-manifest-bytes 1
                        :avg-files-per-manifest 1000.0
                        :current-bytes 1 :all-referenced-bytes 1
                        :snapshot-count 1}}
        cat  (td/static-catalog
              {:stats-by-ref {tref  bad
                              tref2 good}})
        ranked (views/debt-view cat [tref tref2])]
    (is (= 2 (count ranked)))
    (is (= tref (:table-ref (first ranked)))
        "events should rank first (worst health)")
    (is (>= (:worst-severity (first ranked))
            (:worst-severity (second ranked)))
        "ranked-first must carry the worse severity")))

(deftest schema-view-derives-ids-from-snapshot-stream
  (let [snaps [{:snapshot-id 9 :committed-at-ms 3000 :operation "append"
                :schema-id 3 :summary {}}
               {:snapshot-id 5 :committed-at-ms 2000 :operation "append"
                :schema-id 2 :summary {}}
               {:snapshot-id 1 :committed-at-ms 1000 :operation "append"
                :schema-id 1 :summary {}}]
        cat   (td/static-catalog
               {:snapshots-by-ref {tref snaps}
                :snapshot-by-ref  {tref {:snapshot-id 99 :schema-id 3}}
                :metadata-by-ref  {tref {:metadata-location "s3://b/v9.json"
                                          :format-version    2
                                          :schema-id         3}}})
        result (views/schema-view cat tref)]
    (testing "distinct schema-ids ordered by first-seen (oldest first)"
      (is (= [1 2 3] (:schema-ids result))))
    (is (= 3 (:current-schema-id result)))
    (is (= "s3://b/v9.json" (-> result :metadata-pointer :metadata-location)))))

(deftest current-schema-view-projects-catalog-schema
  ;; Issue #81: Schema tab loads the table through the catalog adapter
  ;; (Iceberg Java SDK) and surfaces fields in Iceberg-native vocabulary.
  (let [cat    (td/static-catalog
                {:schema-by-ref
                 {tref {:schema-id 4
                        :fields [{:id 1 :name "order_id"
                                  :type "long" :required? true :doc "Primary key"}
                                 {:id 2 :name "event_date"
                                  :type "date" :required? true :doc ""}
                                 {:id 3 :name "status"
                                  :type "string" :required? false :doc "Order status"}]}}})
        result (views/current-schema-view cat tref)]
    (is (= tref (:table-ref result)))
    (is (= 4 (:schema-id result)))
    (is (= 3 (count (:fields result))))
    (testing "field shape: stable id + name + type + required + doc"
      (let [f1 (first (:fields result))]
        (is (= 1          (:id f1)))
        (is (= "order_id" (:name f1)))
        (is (= "long"     (:type f1)))
        (is (true?  (:required? f1)))
        (is (= "Primary key" (:doc f1)))))
    (testing "optional column reports required? false"
      (is (false? (:required? (nth (:fields result) 2)))))))

(deftest current-schema-view-empty-table
  (let [cat (td/static-catalog
             {:schema-by-ref {tref {:schema-id 0 :fields []}}})
        result (views/current-schema-view cat tref)]
    (is (= [] (:fields result))
        "no fields -> empty vector, no NPE")
    (is (= 0 (:schema-id result)))))

(deftest snapshots-view-projects-list-from-catalog
  ;; Issue #86: the Snapshots tab loads the table's snapshot list via
  ;; the catalog adapter (Iceberg Java SDK) and surfaces them
  ;; newest-first, with the current snapshot marked.
  (let [snap1 {:snapshot-id 1 :parent-id nil
               :committed-at-ms 1000 :operation "append"
               :schema-id 0
               :summary {"engine-name"        "kafka-connect"
                         "added-data-files"   "12"
                         "added-records"      "1200"}
               :current? false}
        snap2 {:snapshot-id 9223372036854775000 :parent-id 1
               :committed-at-ms 2000 :operation "overwrite"
               :schema-id 1
               :summary {"engine-name" "trino"}
               :current? true}
        cat   (td/static-catalog
               {:snapshots-by-ref {tref [snap2 snap1]}
                :snapshot-by-ref  {tref {:snapshot-id 9223372036854775000}}})
        out   (views/snapshots-view cat tref)]
    (is (= tref (:table-ref out)))
    (testing "current-snapshot-id stringified for wire (JS loses precision past 2^53)"
      (is (= "9223372036854775000" (:current-snapshot-id out))))
    (testing "list order preserved newest-first"
      (is (= ["9223372036854775000" "1"]
             (mapv :snapshot-id (:snapshots out)))))
    (testing "parent ids also stringified, nil pass-through"
      (is (= ["1" nil] (mapv :parent-id (:snapshots out)))))
    (testing "summary map travels through verbatim"
      (is (= {"engine-name"      "kafka-connect"
              "added-data-files" "12"
              "added-records"    "1200"}
             (-> out :snapshots second :summary))))))

(deftest snapshots-view-handles-empty-table
  (let [cat (td/static-catalog {})]
    (is (= {:table-ref tref :current-snapshot-id nil :snapshots []}
           (views/snapshots-view cat tref)))))

(deftest namespaces-view-projects-flat-tree
  ;; Issue #87: the sidebar tree fetches a catalog's namespaces and the
  ;; tables under each, single-level only.
  (let [ns-demo  ["demo"]
        ns-prod  ["prod"]
        tref-c   {:catalog "iceberg-rest" :schema "demo" :table "customers"}
        tref-o   {:catalog "iceberg-rest" :schema "demo" :table "orders"}
        tref-pa  {:catalog "iceberg-rest" :schema "prod" :table "audits"}
        cat      (td/static-catalog
                  {:id           "iceberg-rest"
                   :namespaces   [ns-demo ns-prod]
                   :tables-by-ns {ns-demo [tref-c tref-o]
                                  ns-prod [tref-pa]}})]
    (is (= {:catalog "iceberg-rest"
            :namespaces [{:name "demo" :tables ["customers" "orders"]}
                         {:name "prod" :tables ["audits"]}]}
           (views/namespaces-view cat)))))

(deftest namespaces-view-empty-catalog
  (let [cat (td/static-catalog {:id "empty"})]
    (is (= {:catalog "empty" :namespaces []}
           (views/namespaces-view cat)))))
