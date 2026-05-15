(ns lakeview.ui.panels.trend
  "30-day sparkline panel (issue #74). One Chart.js line per metric on
   a linear x-axis scaled to a fixed 30-day window so sparse data
   renders honestly: a brand-new deployment with one point at `now`
   shows a single dot on the right edge instead of stretching the
   line across the full width.

   Layout: four stacked rows (one chart each), all sharing the same
   `window-start..now-ms` x domain. The bottom row's Chart.js x-axis
   is visible and paints the date ticks; the upper rows declare the
   same x-axis but hide every visible element (ticks, labels, grid,
   border) so their plot-area width matches the bottom row's pixel-
   for-pixel. The dates are therefore rendered by Chart.js itself
   under a column that lines up with the sparkline column above.

   Tooltip: title and label are fully custom (value-only). We render
   our own tooltip element via the `external` callback so there is no
   path through which Chart.js can paint the date header -- the
   built-in tooltip is disabled entirely."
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

(defonce ^:private chart-instances (atom {}))

(def ^:private row-height-px       30)
(def ^:private axis-row-height-px  50)
(def ^:private line-color          "#10b981")
(def ^:private tooltip-el-id       "spark-tooltip")

(defn- destroy-all! []
  (doseq [^js c (vals @chart-instances)]
    (try (.destroy c) (catch :default _)))
  (reset! chart-instances {}))

(defn- ms-from-iso [s]
  (when s (.getTime ^js (js/Date. s))))

(defn- point->xy [p]
  #js {:x (ms-from-iso (:t p))
       :y (js/Number (:v p))})

(defn- pad2 [n]
  (let [s (str n)] (if (= (count s) 1) (str "0" s) s)))

(defn- yyyy-mm-dd [ms]
  (let [^js d (js/Date. ms)]
    (str (.getFullYear d) "-"
         (pad2 (inc (.getMonth d))) "-"
         (pad2 (.getDate d)))))

;; ---- Custom tooltip ----
;;
;; Chart.js's built-in tooltip is disabled. We mount one floating
;; `<div id="spark-tooltip">` once and reposition/show/hide it from
;; the `external` callback. This guarantees the tooltip body contains
;; ONLY the formatted value -- there is no code path that could paint
;; a date header.

(defn- ensure-tooltip-el! []
  (or (dom/$ tooltip-el-id)
      (let [el (.createElement js/document "div")]
        (set! (.-id el) tooltip-el-id)
        (set! (.-className el) "spark-tooltip")
        (.appendChild (.-body js/document) el)
        el)))

(defn- hide-tooltip! [^js el]
  (set! (.. el -style -opacity) "0"))

(defn- show-tooltip!
  [^js el text page-x page-y]
  (set! (.-textContent el) text)
  (set! (.. el -style -opacity) "1")
  (set! (.. el -style -left) (str (+ page-x 10) "px"))
  (set! (.. el -style -top)  (str (- page-y 28) "px")))

(defn- tooltip-external
  "Chart.js `external` tooltip handler. `ctx` is `{tooltip, chart}`.
   Reads the first non-anchor datapoint from `tooltip.dataPoints` and
   paints just the formatted value at the cursor."
  [series-name ^js ctx]
  (let [^js tt    (.-tooltip ctx)
        ^js chart (.-chart ctx)
        ^js el    (ensure-tooltip-el!)]
    (if (or (nil? tt) (zero? (.-opacity tt)))
      (hide-tooltip! el)
      (let [pts  (.-dataPoints tt)
            real (some (fn [^js p] (when-not (.-anchor? (.-raw p)) p))
                       (array-seq pts))]
        (if (nil? real)
          (hide-tooltip! el)
          (let [y     (.-y (.-parsed ^js real))
                text  (fmt/format-trend-current series-name y)
                ^js cv (.-canvas chart)
                rect  (.getBoundingClientRect cv)
                page-x (+ (.-left rect) (.-x (.-element ^js real)))
                page-y (+ (.-top rect)  (.-y (.-element ^js real)))]
            (show-tooltip! el text page-x page-y)))))))

;; ---- Chart config ----

(defn- x-axis-config [show-labels?]
  ;; Both rows declare the same x scale so their plot-area widths
  ;; agree. On non-last rows the ticks/border/grid are suppressed but
  ;; the axis still consumes its layout slot -- crucial for alignment.
  (let [now-ms (.now js/Date)
        thirty-days-ms (* 30 24 60 60 1000)
        window-start (- now-ms thirty-days-ms)]
    (if show-labels?
      #js {:type    "linear"
           :min     window-start
           :max     now-ms
           :display true
           :grid    #js {:display false :drawBorder false}
           :border  #js {:display false}
           :ticks   #js {:color    "#8b949e"
                         :font     #js {:size 11
                                        :family "SFMono-Regular,Consolas,monospace"}
                         :maxRotation 0
                         :autoSkip false
                         :includeBounds true
                         :stepSize (/ thirty-days-ms 4)
                         :callback (fn [v _i _ts] (yyyy-mm-dd v))}}
      #js {:type    "linear"
           :min     window-start
           :max     now-ms
           :display true
           :grid    #js {:display false :drawBorder false}
           :border  #js {:display false}
           :ticks   #js {:display false}})))

(defn- chart-config [series-name points show-x-labels?]
  (let [now-ms (.now js/Date)
        thirty-days-ms (* 30 24 60 60 1000)
        window-start (- now-ms thirty-days-ms)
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
                     :layout              #js {:padding #js {:left 0 :right 0}}
                     :plugins
                     #js {:legend  #js {:display false}
                          ;; Built-in tooltip OFF. We paint our own via
                          ;; the external callback so the body cannot
                          ;; contain a date header.
                          :tooltip #js {:enabled  false
                                        :external (fn [ctx]
                                                    (tooltip-external series-name ctx))}}
                     :scales              #js {:x (x-axis-config show-x-labels?)
                                               :y #js {:type        "linear"
                                                       :min         0
                                                       :beginAtZero true
                                                       :display     false}}
                     :elements            #js {:line  #js {:borderJoinStyle "round"}
                                               :point #js {:hitRadius 6}}}]
    #js {:type "line" :data data :options options}))

;; ---- Rendering ----

(defn- render-spark-row [host {:keys [name label points]} last?]
  (let [last-v   (when (seq points) (:v (last points)))
        cur-text (fmt/format-trend-current name last-v)
        canvas-id (str "spark-canvas-" (str/replace name "." "-"))
        height-px (if last? axis-row-height-px row-height-px)
        empty-row (str "<div class=\"spark-row\">"
                         "<div class=\"spark-label\">" label "</div>"
                         "<div class=\"spark-svg\" style=\"color:#484f58;"
                              "font-size:11px;text-align:center\">awaiting more points</div>"
                         "<div class=\"spark-cur\">" cur-text "</div>"
                       "</div>")
        chart-row (str "<div class=\"spark-row\">"
                         "<div class=\"spark-label\">" label "</div>"
                         "<div class=\"spark-svg\" style=\"position:relative;"
                              "height:" height-px "px\">"
                           "<canvas id=\"" canvas-id "\"></canvas>"
                         "</div>"
                         "<div class=\"spark-cur\">" cur-text "</div>"
                       "</div>")]
    (.insertAdjacentHTML host "beforeend"
                         (if (empty? points) empty-row chart-row))
    (when (seq points)
      (let [canvas (dom/$ canvas-id)
            chart  (new-chart canvas (chart-config name points last?))]
        (swap! chart-instances assoc name chart)))))

(defn render-sparks [trend]
  (let [host   (dom/$ "spark-rows")
        empty  (dom/$ "spark-empty")
        series (or (:series trend) [])
        has-any-points? (some (fn [s] (pos? (count (or (:points s) [])))) series)
        n      (count series)]
    (destroy-all!)
    (dom/set-html! host "")
    ;; Tear down the floating tooltip on each re-render -- a fresh
    ;; node guarantees no stale style state from the previous tick.
    (when-let [^js prev (dom/$ tooltip-el-id)]
      (.remove prev))
    (if-not has-any-points?
      (dom/set-display! empty "")
      (do
        (dom/set-display! empty "none")
        (doseq [[i s] (map-indexed vector series)]
          (render-spark-row host s (= i (dec n))))))))

(defn load!
  []
  (-> (api/fetch-json (api/trend-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render-sparks body))))))
