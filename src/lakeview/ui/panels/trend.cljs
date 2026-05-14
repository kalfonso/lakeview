(ns lakeview.ui.panels.trend
  "30-day sparkline panel (issue #74). One SVG path per metric, value
   normalised against [min(0, ...), max(...)] so a non-zero series
   never bottoms out the row."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defn spark-path
  "Build an SVG path d-attr from `points` (each `{:v number}`) scaled
   to a 320x30 viewBox. Mirrors mockups/lakeview_ui.html `spark`."
  [points]
  (if (or (nil? points) (zero? (count points)))
    ""
    (let [w     320
          h     30
          p     2
          vs    (mapv #(js/Number (:v %)) points)
          mn    (apply min 0 vs)
          mx    (apply max vs)
          rng   (let [d (- mx mn)] (if (zero? d) 1 d))
          step  (if (= (count points) 1) 0 (/ (- w (* p 2)) (dec (count points))))]
      (->> points
           (map-indexed
            (fn [i pt]
              (let [x (+ p (* i step))
                    y (- h p (* (/ (- (js/Number (:v pt)) mn) rng)
                                (- h (* p 2))))]
                (str (if (zero? i) "M" "L")
                     (.toFixed x 1) " " (.toFixed y 1)))))
           (clojure.string/join " ")))))

(defn render-sparks [trend]
  (let [host   (dom/$ "spark-rows")
        empty  (dom/$ "spark-empty")
        series (or (:series trend) [])
        has-data? (some (fn [s] (pos? (count (or (:points s) [])))) series)]
    (if-not has-data?
      (do (dom/set-html! host "")
          (dom/set-display! empty ""))
      (do
        (dom/set-display! empty "none")
        (dom/set-html!
         host
         (apply str
                (for [s series
                      :let [points (or (:points s) [])
                            last   (when (seq points) (:v (last points)))
                            d      (spark-path points)]]
                  (str "<div class=\"spark-row\">"
                         "<div class=\"spark-label\">" (:label s) "</div>"
                         (if (seq d)
                           (str "<svg class=\"spark-svg\" viewBox=\"0 0 320 30\""
                                " preserveAspectRatio=\"none\">"
                                ;; vector-effect=non-scaling-stroke keeps the line
                                ;; 1.5 device px regardless of stretch.
                                "<path d=\"" d "\" fill=\"none\""
                                " stroke=\"#10b981\" stroke-width=\"1.5\""
                                " vector-effect=\"non-scaling-stroke\"/>"
                                "</svg>")
                           "<div class=\"spark-svg\" style=\"color:#484f58;font-size:11px;text-align:center\">awaiting more points</div>")
                         "<div class=\"spark-cur\">"
                           (fmt/format-trend-current (:name s) last)
                         "</div>"
                       "</div>"))))))))

(defn load!
  "Fire-and-forget /trend fetch. Errors are swallowed -- the header
   banner already covers errors, and the next tick retries."
  []
  (-> (api/fetch-json (api/trend-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render-sparks body))))))
