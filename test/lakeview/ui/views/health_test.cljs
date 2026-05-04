(ns lakeview.ui.views.health-test
  "Unit tests for the Health panel renderer.

   The panel is exercised as a pure hiccup transformer of a stubbed
   API response (no live HTTP, no DOM). docs/API.md §4.1 is the
   ground-truth shape; the fixture below mirrors it byte-for-byte."
  (:require [cljs.test :refer [deftest is testing]]
            [lakeview.ui.views.health :as h]))

(def ^:private response-fixture
  "Verbatim docs/API.md §4.1 response shape."
  {:table-ref {:catalog-id "iceberg-rest" :schema "demo" :table "orders"}
   :metrics   {:total-files 12450 :small-files 8120
               :data-files  12000 :delete-files 450
               :manifest-count 311 :avg-files-per-manifest 40.0
               :current-bytes 410000000000
               :all-referenced-bytes 612000000000}
   :health    {:score 62
               :weights {:small-files 0.4 :manifest-bloat 0.2
                         :delete-burden 0.2 :storage-bloat 0.2}
               :components {:small-files    {:score 35 :ratio 0.65
                                             :small-files 8120 :total-files 12450}
                            :manifest-bloat {:score 80 :manifest-count 311
                                             :avg-files-per-manifest 40.0}
                            :delete-burden  {:score 70 :ratio 0.0375
                                             :delete-files 450 :data-files 12000}
                            :storage-bloat  {:score 50 :multiplier 1.49
                                             :current-bytes 410000000000
                                             :all-referenced-bytes 612000000000}}}})

(defn- tree-seq*
  "Walk a nested hiccup vector returning every form so tests can assert
   on the presence of specific tags/classes without mounting React."
  [hiccup]
  (tree-seq sequential? seq hiccup))

(defn- has-class?
  "True when any element in `hiccup` is a vector whose second element
   is a map with `:class` equal to or containing `class-substr`."
  [hiccup class-substr]
  (some (fn [node]
          (and (vector? node)
               (let [m (when (>= (count node) 2) (second node))]
                 (and (map? m)
                      (some-> (:class m) (.indexOf class-substr) (>= 0))))))
        (tree-seq* hiccup)))

(defn- text-of
  "Concatenate every string and number leaf in the hiccup tree --
   simple way to assert that a value rendered without inspecting
   React internals. Spaces are interposed so numeric leaves don't
   accidentally fuse into a longer integer (e.g. score 62 next to
   width 100 reading as `62100`)."
  [hiccup]
  (->> (tree-seq* hiccup)
       (filter (some-fn string? number?))
       (map str)
       (interpose " ")
       (apply str)))

(deftest grade-bands
  (is (= :good (h/grade 75)))
  (is (= :good (h/grade 100)))
  (is (= :warn (h/grade 60)))
  (is (= :warn (h/grade 55)))
  (is (= :bad  (h/grade 54)))
  (is (= :bad  (h/grade nil))))

(deftest panel-renders-loading-banner
  (let [out (h/panel {:loading? true})]
    (is (has-class? out "banner-info"))
    (is (re-find #"Loading" (text-of out)))))

(deftest panel-renders-error-banner-without-clobbering-the-page
  (let [out (h/panel {:error {:status 502 :detail "engine timed out"}})]
    (is (has-class? out "banner-error"))
    (is (re-find #"engine timed out" (text-of out)))))

(deftest panel-renders-composite-score-and-component-breakdown
  (let [out  (h/panel {:response response-fixture})
        text (text-of out)]
    (testing "composite score from API.md fixture"
      (is (re-find #"\b62\b" text)))
    (testing "every component label appears"
      (doseq [label ["Small files" "Manifest bloat"
                     "Delete files" "Storage bloat"]]
        (is (re-find (re-pattern label) text)
            (str "missing component label: " label))))
    (testing "small-files axis renders raw counts"
      (is (re-find #"8120 / 12450" text)))
    (testing "storage bloat multiplier formats with 'x' suffix"
      (is (re-find #"1\.49x" text)))))

(deftest panel-with-no-response-renders-nothing-blocking
  (let [out (h/panel {})]
    (is (vector? out))
    (is (not (has-class? out "score-card")))
    (is (not (has-class? out "banner-error")))))

(deftest storage-bloat-saturated-renders-inf
  (testing ":saturated? true (current=0, history>0) renders '+inf x' even with nil multiplier"
    (let [saturated (assoc-in response-fixture
                              [:health :components :storage-bloat]
                              {:score 0 :multiplier nil :saturated? true
                               :current-bytes 0 :all-referenced-bytes 1000000000000})
          text (text-of (h/panel {:response saturated}))]
      (is (re-find #"\+inf x" text))))
  (testing "legacy ##Inf string (from pre-fix persisted rows) still renders '+inf x'"
    (let [legacy (assoc-in response-fixture
                           [:health :components :storage-bloat]
                           {:score 0 :multiplier "Infinity"
                            :current-bytes 0 :all-referenced-bytes 1000000000000})
          text (text-of (h/panel {:response legacy}))]
      (is (re-find #"\+inf x" text)))))
