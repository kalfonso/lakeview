(ns lakeview.ui.poll-test
  "Unit tests for the Health-tab polling state-machine helpers
   (issue #69). The decision logic is pure so it can be exercised
   under shadow-cljs's node-test target without a DOM."
  (:require [cljs.test :refer [deftest is testing]]
            [lakeview.ui.poll :as poll]))

(deftest should-tick?-returns-true-when-idle-and-visible
  (is (true? (poll/should-tick? {:in-flight? false :hidden? false}))))

(deftest should-tick?-skips-when-fetch-in-flight
  (is (false? (poll/should-tick? {:in-flight? true :hidden? false}))
      "an in-flight request must not be duplicated by the next tick"))

(deftest should-tick?-skips-when-tab-hidden
  (is (false? (poll/should-tick? {:in-flight? false :hidden? true}))
      "background tabs do not poll"))

(deftest should-tick?-skips-when-both
  (is (false? (poll/should-tick? {:in-flight? true :hidden? true}))))

(deftest sanitize-interval-clamps-too-fast
  (is (= 5000 (poll/sanitize-interval-ms 1000))
      "intervals below the 5s floor are clamped up")
  (is (= 5000 (poll/sanitize-interval-ms 0)))
  (is (= 5000 (poll/sanitize-interval-ms -1))))

(deftest sanitize-interval-passes-sane-values
  (is (= 30000 (poll/sanitize-interval-ms 30000)))
  (is (= 60000 (poll/sanitize-interval-ms 60000))))

(deftest sanitize-interval-defaults-on-non-number
  (is (= 30000 (poll/sanitize-interval-ms nil)))
  (is (= 30000 (poll/sanitize-interval-ms js/NaN))))

(deftest parse-refresh-param
  (testing "absent returns nil so the caller can default"
    (is (nil? (poll/parse-refresh-param nil))))
  (testing "well-formed seconds get expanded to ms"
    (is (= 10000 (poll/parse-refresh-param "10")))
    (is (= 60000 (poll/parse-refresh-param "60"))))
  (testing "malformed input returns nil (caller defaults)"
    (is (nil? (poll/parse-refresh-param "")))
    (is (nil? (poll/parse-refresh-param "abc")))))
