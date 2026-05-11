(ns lakeview.views-test
  (:require [clojure.test :refer [deftest is testing]]
            [lakeview.views :as views]
            [lakeview.test-doubles :as td]))

(def ^:private tref
  {:catalog "iceberg" :schema "analytics" :table "events"})

(def ^:private tref2
  {:catalog "iceberg" :schema "analytics" :table "orders"})

(defn- healthy-engine [_tref-ish]
  ;; Needles are tried in order; more-specific ones first.
  (td/scripted-engine
   :trino
   ;; The all-referenced-bytes-sql uses `summary['added-files-size']`
   ;; against `$snapshots`; list it before the broader `$snapshots`
   ;; needle so the scripted matcher returns the correct shape.
   [["added-files-size"
     [{:all_referenced_bytes 120000000000 :snapshot_count 5}]]
    ["events$snapshots"
     [{:snapshot_id 1 :parent_id nil :committed_at "2026-04-30"
       :operation "append" :files_added 10 :files_deleted 0
       :total_bytes_after 100000000000 :engine "spark"}]]
    ["events$manifests"
     [{:manifest_count 4 :total_manifest_bytes 800000
       :avg_files_per_manifest 250.0}]]
    ["AS data_files"
     [{:data_files 1000 :delete_files 5}]]
    ["AS current_bytes"
     [{:current_bytes 100000000000}]]
    ["events$files\""
     [{:total_files 1000 :total_bytes 100000000000 :avg_file_size 100000000
       :p50_file_size 100000000 :small_files 50 :small_file_bytes 1000000
       :partition_count 30}]]]))

(deftest health-view-merges-metrics-and-scores
  (let [eng    (healthy-engine tref)
        result (views/health-view eng tref)]
    (is (= tref (:table-ref result)))
    (is (= 1000 (-> result :metrics :total-files)))
    (is (= 50   (-> result :metrics :small-files)))
    (is (= 1000 (-> result :metrics :data-files)))
    (is (= 5    (-> result :metrics :delete-files)))
    (is (= 250.0 (-> result :metrics :avg-files-per-manifest)))
    (is (integer? (-> result :health :score)))
    (is (>= (-> result :health :score) 80)
        "this fixture should score in the healthy range")
    (is (contains? (:components (:health result)) :small-files))
    (is (contains? (:components (:health result)) :delete-burden))))

(deftest health-view-defaults-on-empty-rows
  (let [eng    (td/scripted-engine [])
        result (views/health-view eng tref)]
    (is (= 0 (-> result :metrics :total-files)))
    (is (= 0 (-> result :metrics :data-files)))
    (is (integer? (-> result :health :score)))))

(deftest timeline-view-passes-day-window-through
  (let [eng    (td/scripted-engine
                [["events$snapshots"
                  [{:snapshot_id 9 :operation "append"}]]])
        result (views/timeline-view eng tref 14)]
    (is (= 14 (:days result)))
    (is (= [{:snapshot_id 9 :operation "append"}] (:snapshots result)))
    (is (contains? result :summary))
    (is (= 1 (-> result :summary :totals :commits)))))

(deftest timeline-view-summary-aggregates-snapshot-rows
  (let [eng (td/scripted-engine
             [["events$snapshots"
               [{:snapshot_id 1 :committed_at "2026-04-29T00:00:00Z"
                 :operation "append" :files_added 3 :files_deleted 0
                 :engine "spark" :schema_id 1}
                {:snapshot_id 2 :committed_at "2026-04-30T00:00:00Z"
                 :operation "overwrite" :files_added 1 :files_deleted 1
                 :engine "trino" :schema_id 2}]]])
        result (views/timeline-view eng tref 7)
        summary (:summary result)]
    (is (= 2 (-> summary :totals :commits)))
    (is (= 4 (-> summary :totals :files-added)))
    (is (= 1 (-> summary :totals :files-deleted)))
    (is (= 2 (count (:daily summary))))
    (is (= 1 (count (:transitions summary))))
    (is (= {:from 1 :to 2 :snapshot-id 2
            :committed-at "2026-04-30T00:00:00Z"}
           (first (:transitions summary))))))

(deftest storage-view-derives-bloat-multiplier
  ;; Needle order matters: the partition-cost SQL also references
  ;; `events$files`; "added-files-size" (the all-referenced fallback
  ;; via $snapshots.summary), "GROUP BY partition",
  ;; "GROUP BY file_format" and "LIMIT 1" (the latest-added probe)
  ;; are the unique substrings per query. LIMIT 1 needs to win over
  ;; "added-files-size" so list it first.
  (let [eng    (td/scripted-engine
                [["LIMIT 1"
                  [{:latest_added 80}]]
                 ["added-files-size"
                  [{:all_referenced_bytes 300 :snapshot_count 4}]]
                 ["AS current_bytes"
                  [{:current_bytes 100}]]
                 ["GROUP BY partition"
                  [{:partition "d=2026-04-30" :partition_bytes 60
                    :partition_records 10 :partition_files 3}]]
                 ["GROUP BY file_format"
                  [{:file_format "PARQUET" :files 12 :bytes 80}
                   {:file_format "ORC"     :files  3 :bytes 20}]]])
        result (views/storage-view eng tref 50)]
    (is (= 100 (:current-bytes result)))
    (is (= 300 (:all-referenced-bytes result)))
    (testing "time-travel = total cumulative added MINUS latest snapshot's added (issue #79 fix)"
      ;; Old definition `all_referenced - current_bytes` returned 200
      ;; for this fixture. New definition returns `300 - 80 = 220`:
      ;; the byte-size of every non-latest snapshot's commits.
      (is (= 220 (:time-travel-bytes result))))
    (is (= 3.0 (:bloat-multiplier result)))
    (is (= 1 (count (:partitions result))))
    (testing "file-format breakdown is preserved newest-bytes-first (issue #79)"
      (is (= [{:file-format "PARQUET" :files 12 :bytes 80}
              {:file-format "ORC"     :files  3 :bytes 20}]
             (:file-formats result))
          "engine row order is preserved; SQL already ORDERs BY bytes DESC"))))

(deftest storage-view-handles-empty-table
  (let [eng    (td/scripted-engine [])
        result (views/storage-view eng tref 50)]
    (is (= 0 (:current-bytes result)))
    (is (= 0 (:all-referenced-bytes result)))
    (is (= 1.0 (:bloat-multiplier result)))
    (is (= 0 (:time-travel-bytes result)))))

(deftest debt-view-orders-by-lowest-score
  (let [eng (td/scripted-engine
             :trino
             ;; All-tables shared needles first (more specific), then per-table.
             [["events$manifests"
               [{:manifest_count 1 :total_manifest_bytes 1
                 :avg_files_per_manifest 100.0}]]
              ["orders$manifests"
               [{:manifest_count 1 :total_manifest_bytes 1
                 :avg_files_per_manifest 1000.0}]]
              ;; New all-referenced fallback queries `$snapshots` with
              ;; `summary['added-files-size']` instead of $all_data_files
              ;; (Trino does not expose $all_files). debt-view runs the
              ;; same SQL across multiple tables so we share one needle:
              ;; the per-table $files needles below produce different
              ;; total_bytes, which is what drives the bloat-multiplier.
              ["added-files-size"
               [{:all_referenced_bytes 1 :snapshot_count 1}]]
              ["AS data_files"
               [{:data_files 100 :delete_files 0}]]
              ["AS current_bytes"
               [{:current_bytes 1}]]
              ;; events: small file rate 90% -> low score
              ["events$files\""
               [{:total_files 100 :small_files 90 :total_bytes 1
                 :small_file_bytes 1 :partition_count 1
                 :avg_file_size 1 :p50_file_size 1}]]
              ;; orders: small file rate 0% -> high score
              ["orders$files\""
               [{:total_files 100 :small_files 0 :total_bytes 1
                 :small_file_bytes 0 :partition_count 1
                 :avg_file_size 1 :p50_file_size 1}]]])
        ranked (views/debt-view eng [tref tref2])]
    (is (= 2 (count ranked)))
    (is (= tref (:table-ref (first ranked)))
        "events should rank first (worst health)")
    (is (<= (:score (first ranked)) (:score (second ranked))))))

(deftest schema-view-merges-engine-and-catalog-info
  (let [eng (td/scripted-engine
             [["events$snapshots"
               [{:schema_id 1} {:schema_id 2} {:schema_id 3}]]])
        cat (td/static-catalog
             {:snapshot-by-ref {tref {:snapshot-id 99 :schema-id 3}}
              :metadata-by-ref {tref {:metadata-location "s3://b/v9.json"
                                       :format-version    2
                                       :schema-id         3}}})
        result (views/schema-view cat eng tref)]
    (is (= [1 2 3] (:schema-ids result)))
    (is (= 3 (:current-schema-id result)))
    (is (= "s3://b/v9.json" (-> result :metadata-pointer :metadata-location)))))

(deftest current-schema-view-projects-information-schema-rows
  ;; Issue #81: Schema tab reads from Trino's `information_schema.columns`
  ;; and projects rows into the field shape the UI renders.
  (let [eng    (td/scripted-engine
                [["information_schema.columns"
                  [{:ordinal_position 1 :column_name "order_id"
                    :data_type "bigint" :is_nullable "NO" :comment "Primary key"}
                   {:ordinal_position 2 :column_name "event_date"
                    :data_type "date"   :is_nullable "NO" :comment ""}
                   {:ordinal_position 3 :column_name "status"
                    :data_type "varchar" :is_nullable "YES" :comment "Order status"}]]])
        result (views/current-schema-view eng tref)]
    (is (= tref (:table-ref result)))
    (is (= 3 (count (:fields result))))
    (testing "row shape preserves ordinal + name + type + required + doc"
      (let [f1 (first (:fields result))]
        (is (= 1         (:ordinal f1)))
        (is (= "order_id" (:name f1)))
        (is (= "bigint"   (:type f1)))
        (is (true?  (:required? f1)) "is_nullable=NO -> required? true")
        (is (= "Primary key" (:doc f1)))))
    (testing "is_nullable=YES -> required? false"
      (is (false? (:required? (nth (:fields result) 2)))))
    (testing "missing comment normalises to empty string"
      (is (= "" (:doc (nth (:fields result) 1)))))))

(deftest current-schema-view-empty-table
  (let [eng (td/scripted-engine [])
        result (views/current-schema-view eng tref)]
    (is (= [] (:fields result))
        "no rows -> empty fields vector, no NPE")))

(deftest current-schema-view-rewrites-row-to-struct
  ;; Trino's information_schema.columns reports complex types in its own
  ;; `row(field type, ...)` syntax. The Schema tab is an Iceberg
  ;; observability surface, so the UI should see Iceberg-native
  ;; `struct<...>` instead. Other parenthesised constructs
  ;; (timestamp(6) with time zone, decimal(10,2)) must not be touched.
  (let [eng    (td/scripted-engine
                [["information_schema.columns"
                  [{:ordinal_position 1 :column_name "kafka_metadata"
                    :data_type "row(topic varchar, partition integer, offset bigint, timestamp timestamp(6) with time zone)"
                    :is_nullable "YES" :comment ""}
                   {:ordinal_position 2 :column_name "value"
                    :data_type "row(customer_id bigint, address row(street varchar, zip_code varchar), created_at timestamp(6) with time zone)"
                    :is_nullable "YES" :comment ""}
                   {:ordinal_position 3 :column_name "amount"
                    :data_type "decimal(10,2)"
                    :is_nullable "YES" :comment ""}
                   {:ordinal_position 4 :column_name "value_bytes"
                    :data_type "varbinary"
                    :is_nullable "YES" :comment ""}]]])
        fields (-> (views/current-schema-view eng tref) :fields)]
    (testing "top-level row(...) -> struct<...> with timestamp(6) preserved"
      (is (= "struct<topic varchar, partition integer, offset bigint, timestamp timestamp(6) with time zone>"
             (:type (nth fields 0)))))
    (testing "nested row inside another row both convert"
      (is (= "struct<customer_id bigint, address struct<street varchar, zip_code varchar>, created_at timestamp(6) with time zone>"
             (:type (nth fields 1)))))
    (testing "decimal(p,s) keeps its parentheses"
      (is (= "decimal(10,2)" (:type (nth fields 2)))))
    (testing "Trino's varbinary maps to Iceberg's binary"
      (is (= "binary" (:type (nth fields 3)))
          "Trino spells Iceberg's `binary` as `varbinary`; the Schema tab
           should display the Iceberg-native name."))))

(deftest current-schema-view-varbinary-token-only
  ;; Guard rail for the `varbinary -> binary` rewrite: it must match
  ;; whole tokens only, never a substring inside a longer identifier
  ;; (e.g. a hypothetical struct field called `varbinary_metadata`).
  (let [eng (td/scripted-engine
             [["information_schema.columns"
               [{:ordinal_position 1 :column_name "x"
                 :data_type "row(varbinary_metadata varchar, payload varbinary)"
                 :is_nullable "YES" :comment ""}]]])
        f1  (first (:fields (views/current-schema-view eng tref)))]
    (is (= "struct<varbinary_metadata varchar, payload binary>" (:type f1)))))
