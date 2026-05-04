(ns lakeview.ui.views.timeline-test
  "Unit tests for the Timeline panel renderer.

   Mirrors `lakeview.ui.views.health-test`: renders a hiccup tree from a
   stubbed API response that matches docs/API.md §4.2 byte-for-byte and
   asserts on tags/text without mounting React."
  (:require [cljs.test :refer [deftest is testing]]
            [lakeview.ui.views.timeline :as t]))

(def ^:private response-fixture
  "Verbatim docs/API.md §4.2 response shape."
  {:table-ref {:catalog-id "iceberg-rest" :schema "demo" :table "orders"}
   :days      30
   :snapshots [{:snapshot_id 12345
                :parent_id   12344
                :committed_at "2026-04-29T22:00:00Z"
                :operation   "append"
                :files_added 14
                :files_deleted 0
                :total_bytes_after 412334566677
                :engine      "spark"
                :schema_id   3}
               {:snapshot_id 12344
                :parent_id   12343
                :committed_at "2026-04-29T20:00:00Z"
                :operation   "overwrite"
                :files_added 2
                :files_deleted 4
                :engine      "flink"
                :schema_id   3}]
   ;; `js->clj :keywordize-keys true` converts JSON object keys to
   ;; keywords end-to-end, so map keys originally serialized as strings
   ;; ("append", "spark") arrive at the panel as `:append` / `:spark`.
   :summary   {:totals     {:commits 150 :files-added 2300 :files-deleted 80}
               :operations {:append 142 :overwrite 3 :delete 5}
               :engines    {:spark 130 :flink 20}
               :daily      [{:day "2026-04-29" :commits 23
                             :files-added 220 :files-deleted 5
                             :operations {:append 22 :overwrite 1}}
                            {:day "2026-04-28" :commits 18
                             :files-added 180 :files-deleted 0
                             :operations {:append 18}}]
               :transitions [{:from 2 :to 3 :snapshot-id 12345
                              :committed-at "2026-04-15T09:00:00Z"}]}})

(defn- tree-seq*
  [hiccup]
  (tree-seq sequential? seq hiccup))

(defn- has-class? [hiccup class-substr]
  (some (fn [node]
          (and (vector? node)
               (let [m (when (>= (count node) 2) (second node))]
                 (and (map? m)
                      (some-> (:class m) (.indexOf class-substr) (>= 0))))))
        (tree-seq* hiccup)))

(defn- text-of [hiccup]
  (->> (tree-seq* hiccup)
       (filter (some-fn string? number?))
       (map str)
       (interpose " ")
       (apply str)))

(deftest fmt-int-formatting
  (is (= "0" (t/fmt-int nil)))
  (is (= "0" (t/fmt-int 0)))
  (is (= "1,234" (t/fmt-int 1234)))
  (is (= "1,234,567" (t/fmt-int 1234567))))

(deftest panel-renders-loading-banner
  (let [out (t/panel {:loading? true})]
    (is (has-class? out "banner-info"))
    (is (re-find #"Loading timeline" (text-of out)))))

(deftest panel-renders-error-banner
  (let [out (t/panel {:error {:status 502 :detail "engine timed out"}})]
    (is (has-class? out "banner-error"))
    (is (re-find #"engine timed out" (text-of out)))
    (is (re-find #"502" (text-of out)))))

(deftest panel-renders-totals-and-engine-list
  (let [out  (t/panel {:response response-fixture})
        text (text-of out)]
    (testing "commits/files counts surface from totals"
      (is (re-find #"150" text))
      (is (re-find #"2,300" text))
      (is (re-find #"80" text)))
    (testing "engine count and labels appear in totals strip"
      (is (re-find #"spark" text))
      (is (re-find #"flink" text)))))

(deftest panel-renders-operation-and-engine-breakdowns
  (let [out  (t/panel {:response response-fixture})
        text (text-of out)]
    (is (re-find #"append" text))
    (is (re-find #"overwrite" text))
    (is (re-find #"delete" text))
    (testing "ops sorted by count: append (142) > delete (5) > overwrite (3)"
      (let [a (.indexOf text "append")
            d (.indexOf text "delete")
            o (.indexOf text "overwrite")]
        (is (< a d))
        (is (< d o))))))

(deftest panel-renders-daily-rows-newest-first
  (let [out  (t/panel {:response response-fixture})
        text (text-of out)
        a    (.indexOf text "2026-04-29")
        b    (.indexOf text "2026-04-28")]
    (is (pos? a))
    (is (pos? b))
    (is (< a b) "newer day must render before older day")))

(deftest panel-renders-schema-transitions
  (let [out  (t/panel {:response response-fixture})
        text (text-of out)]
    (is (re-find #"Schema transitions \(1\)" text))
    (is (re-find #"2026-04-15T09:00:00Z" text))))

(deftest panel-renders-empty-transitions-placeholder
  (let [resp (assoc-in response-fixture [:summary :transitions] [])
        out  (t/panel {:response resp})
        text (text-of out)]
    (is (re-find #"Schema transitions \(0\)" text))
    (is (re-find #"No schema changes" text))))

(deftest panel-renders-snapshot-rows
  (let [out  (t/panel {:response response-fixture})
        text (text-of out)]
    (is (re-find #"Snapshots \(2\)" text))
    (is (re-find #"12345" text))
    (is (re-find #"12344" text))
    (is (re-find #"spark" text))
    (is (re-find #"flink" text))))

(deftest panel-with-no-response-renders-nothing-blocking
  (let [out (t/panel {})]
    (is (vector? out))
    (is (not (has-class? out "stat-card")))
    (is (not (has-class? out "banner-error")))))
