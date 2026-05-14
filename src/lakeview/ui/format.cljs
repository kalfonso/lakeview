(ns lakeview.ui.format
  "Display formatters used across the LakeView panels. Mirrors the
   inline JS that previously lived in resources/public/index.html."
  (:require [clojure.string :as str]))

(def ^:private number-formatter
  (js/Intl.NumberFormat. "en-US"))

(defn fmt-num
  "Locale-formatted integer (en-US grouping)."
  [n]
  (.format number-formatter (or n 0)))

(defn fmt-bytes
  "Binary-prefix byte size (B/KB/MB/...). 0 short-circuits to `0 B`."
  [n]
  (let [n0 (let [x (js/Number n)] (if (js/isNaN x) 0 x))]
    (if (zero? n0)
      "0 B"
      (let [units ["B" "KB" "MB" "GB" "TB" "PB"]]
        (loop [n n0 i 0]
          (if (and (>= n 1024) (< i (dec (count units))))
            (recur (/ n 1024) (inc i))
            (str (.toFixed n (if (>= n 100) 0 1)) " " (nth units i))))))))

(defn score-grade
  "Map a 0-100 health score to one of `good` / `warn` / `bad`."
  [score]
  (cond
    (nil? score)  "bad"
    (>= score 75) "good"
    (>= score 55) "warn"
    :else         "bad"))

(defn badge-class-for [grade]
  (case grade
    "good" "badge badge-green"
    "warn" "badge badge-amber"
    "badge badge-red"))

(defn relative-time
  "Render a millisecond delta as a short human string."
  [delta-ms]
  (cond
    (or (nil? delta-ms) (neg? delta-ms))    "-"
    (< delta-ms 5000)                       "just now"
    (< delta-ms 60000)                      (str (js/Math.floor (/ delta-ms 1000)) "s ago")
    (< delta-ms 3600000)                    (str (js/Math.floor (/ delta-ms 60000)) "m ago")
    :else                                   (str (js/Math.floor (/ delta-ms 3600000)) "h ago")))

(defn format-trend-current
  "Compact-number formatter for the right-hand `current` column in
   the trend sparklines. Bytes get a binary suffix; everything else
   falls through to the locale number formatter."
  [metric-name v]
  (let [n (when (some? v) (js/Number v))]
    (cond
      (or (nil? n) (js/isNaN n)) "-"
      (= metric-name "health.metrics.total-bytes")
      (let [units ["B" "KB" "MB" "GB" "TB" "PB"]]
        (loop [m n i 0]
          (if (and (>= m 1024) (< i (dec (count units))))
            (recur (/ m 1024) (inc i))
            (str (.toFixed m (if (>= m 100) 0 1)) " " (nth units i)))))
      :else (fmt-num (js/Math.round n)))))

(defn fmt-ts
  "Format a millisecond epoch as `YYYY-MM-DD hh:mm:ss`."
  [ms]
  (if (nil? ms)
    ""
    (let [d   (js/Date. ms)
          pad #(let [s (str %)] (if (= (count s) 1) (str "0" s) s))]
      (str (.getFullYear d) "-"
           (pad (inc (.getMonth d))) "-"
           (pad (.getDate d)) " "
           (pad (.getHours d)) ":"
           (pad (.getMinutes d)) ":"
           (pad (.getSeconds d))))))

(def format-color
  "Mockup-style swatch palette for the file-format storage bar."
  {"PARQUET" "#3fb950"
   "ORC"     "#1f6feb"
   "AVRO"    "#d29922"})

(defn color-for-format
  "Swatch colour for an Iceberg file-format string. Anything outside
   the documented top three falls back to neutral grey."
  [fmt]
  (get format-color fmt "#6e7681"))

(defn op-class
  "Snapshot-row CSS class for an Iceberg operation."
  [op]
  (case (some-> op str str/lower-case)
    "append"    "op-append"
    "overwrite" "op-overwrite"
    "delete"    "op-delete"
    "replace"   "op-replace"
    "op-dot"))
