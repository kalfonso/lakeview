(ns lakeview.ui.panels.trend
  "30-day sparkline panel (issue #74). One Chart.js line per metric on
   a real time x-axis so sparse data renders honestly: a brand-new
   deployment with one point at `now` shows a single dot on the right
   edge instead of stretching the line across the full width.

   Issue #112 follow-up: the hand-rolled SVG path renderer let the
   x-axis become category-style (each point evenly spaced regardless
   of timestamp), which made fresh deployments look like they had
   30 days of history. Chart.js's linear-time scale fixes that, and
   `beginAtZero` keeps the y-axis pinned to 0 so counts never look
   inflated relative to a non-zero minimum."
  (:require [clojure.string :as str]
            [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]
            ["chart.js/auto" :as chartjs]))

(def ^:private Chart
  ;; Chart.js v4's `chart.js/auto` ships the registered Chart class as
  ;; the default export. Shadow-cljs hands us the module object; grab
  ;; the constructor explicitly so minification can't shadow it.
  (or (.-default chartjs) chartjs))

(defn- new-chart [canvas cfg]
  ;; `(Chart. canvas cfg)` minified through advanced-mode optimisation
  ;; loses the constructor binding on the second invocation; falling
  ;; back to `js/Reflect.construct` keeps the call-site explicit.
  (js/Reflect.construct Chart #js [canvas cfg]))

;; Hold the live Chart instances so we can destroy them on re-render.
;; Without `.destroy()` Chart.js leaks the previous canvas, both in
;; memory and visually (the old line ghosts over the new one).
(defonce ^:private chart-instances (atom {}))

(def ^:private chart-height-px 30)
(def ^:private line-color "#10b981")

(defn- destroy-all! []
  (doseq [^js c (vals @chart-instances)]
    (try (.destroy c) (catch :default _)))
  (reset! chart-instances {}))

(defn- ms-from-iso [s]
  (when s (.getTime ^js (js/Date. s))))

(defn- point->xy [p]
  ;; Chart.js linear-time scale wants {x: ms, y: value}. `:t` is the
  ;; ISO timestamp the trend endpoint produces; `:v` is the metric.
  #js {:x (ms-from-iso (:t p))
       :y (js/Number (:v p))})

(defn- format-ts [^js ms]
  (let [d (js/Date. ms)]
    (.toLocaleString d (js-obj)
                     #js {:year "numeric" :month "short" :day "numeric"
                          :hour "2-digit" :minute "2-digit"})))

(defn- tooltip-title [series-name items]
  (let [item (aget items 0)
        x    (.-x (.-parsed item))]
    (format-ts x)))

(defn- tooltip-label [series-name item]
  (let [v (.-y (.-parsed item))]
    (fmt/format-trend-current series-name v)))

(defn- chart-config [series-name points]
  (let [now-ms (.now js/Date)
        thirty-days-ms (* 30 24 60 60 1000)
        window-start (- now-ms thirty-days-ms)
        ;; Brand-new tables had nothing recorded before the first scan;
        ;; prepend a `(window-start, 0)` anchor so the line visibly
        ;; starts at the baseline and grows up to the first real
        ;; measurement instead of floating across the row at the
        ;; current value.
        anchored (into [#js {:x window-start :y 0 :anchor? true}]
                       (mapv point->xy points))
        data #js {:datasets
                  #js [#js {:data           (clj->js anchored)
                            :borderColor    line-color
                            :backgroundColor line-color
                            :borderWidth    1.5
                            :pointRadius    (if (<= (count points) 1) 2 0)
                            :pointHoverRadius 3
                            :tension        0.2
                            :spanGaps       false}]}
        options #js {:responsive          true
                     :maintainAspectRatio false
                     :animation           false
                     :interaction         #js {:mode "nearest" :intersect false}
                     :plugins
                     #js {:legend  #js {:display false}
                          :tooltip
                          #js {:enabled        true
                               :displayColors  false
                               :filter         (fn [^js item]
                                                 ;; Drop the synthetic baseline
                                                 ;; anchor from the tooltip.
                                                 (not (.-anchor?
                                                       (.-raw item))))
                               :callbacks
                               #js {:title (fn [items]
                                             (tooltip-title series-name items))
                                    :label (fn [item]
                                             (tooltip-label series-name item))}}}
                     :scales              #js {:x #js {:type    "linear"
                                                       :min     window-start
                                                       :max     now-ms
                                                       :display false}
                                               :y #js {:type        "linear"
                                                       :min         0
                                                       :beginAtZero true
                                                       :display     false}}
                     :elements            #js {:line  #js {:borderJoinStyle "round"}
                                               :point #js {:hitRadius 6}}}]
    #js {:type "line" :data data :options options}))

(defn- render-spark-row [host {:keys [name label points]}]
  (let [last-v   (when (seq points) (:v (last points)))
        cur-text (fmt/format-trend-current name last-v)
        canvas-id (str "spark-canvas-" (str/replace name "." "-"))
        empty-row (str "<div class=\"spark-row\">"
                         "<div class=\"spark-label\">" label "</div>"
                         "<div class=\"spark-svg\" style=\"color:#484f58;"
                              "font-size:11px;text-align:center\">awaiting more points</div>"
                         "<div class=\"spark-cur\">" cur-text "</div>"
                       "</div>")
        chart-row (str "<div class=\"spark-row\">"
                         "<div class=\"spark-label\">" label "</div>"
                         "<div class=\"spark-svg\" style=\"position:relative;"
                              "height:" chart-height-px "px\">"
                           "<canvas id=\"" canvas-id "\"></canvas>"
                         "</div>"
                         "<div class=\"spark-cur\">" cur-text "</div>"
                       "</div>")]
    (.insertAdjacentHTML host "beforeend"
                         (if (empty? points) empty-row chart-row))
    (when (seq points)
      (let [canvas (dom/$ canvas-id)
            chart  (new-chart canvas (chart-config name points))]
        (swap! chart-instances assoc name chart)))))

(defn render-sparks [trend]
  (let [host   (dom/$ "spark-rows")
        empty  (dom/$ "spark-empty")
        series (or (:series trend) [])
        has-any-points? (some (fn [s] (pos? (count (or (:points s) [])))) series)]
    (destroy-all!)
    (dom/set-html! host "")
    (if-not has-any-points?
      (dom/set-display! empty "")
      (do
        (dom/set-display! empty "none")
        (doseq [s series]
          (render-spark-row host s))))))

(defn load!
  "Fire-and-forget /trend fetch. Errors are swallowed -- the header
   banner already covers errors, and the next tick retries."
  []
  (-> (api/fetch-json (api/trend-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render-sparks body))))))
