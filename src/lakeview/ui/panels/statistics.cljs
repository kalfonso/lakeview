(ns lakeview.ui.panels.statistics
  "Statistics tab: column-level stats, Puffin/NDV presence, and
   bounds-overlap analysis for diagnosing slow queries.

   The panel loads on-demand (tab activation only) because the
   /statistics endpoint performs a full manifest walk. It coalesces
   duplicate fetches against the same target so re-clicking the tab
   does not re-trigger the walk."
  (:require [clojure.string :as str]
            [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defonce ^:private last-target (atom nil))

;; ---- Severity helpers ----------------------------------------------------

(def ^:private severity-class
  {"ok"    "badge badge-green"
   "watch" "badge badge-amber"
   "act"   "badge badge-red"})

(def ^:private severity-label
  {"ok"    "ok"
   "watch" "watch"
   "act"   "act now"})

(defn- axis-label [axis]
  (case axis
    "stats-coverage"     "Stats coverage"
    "bounds-overlap"     "Bounds overlap"
    "ndv-freshness"      "NDV / Puffin"
    "null-concentration" "Null concentration"
    axis))

;; ---- Findings strip -------------------------------------------------------

(defn- finding-row [{:keys [axis severity headline detail]}]
  (let [s     (name severity)
        a     (name axis)
        title (dom/escape-html (str/replace (or detail "") #"\s+" " "))]
    (str "<div class=\"finding-row finding-" s "\" title=\"" title "\">"
           "<div class=\"finding-axis\">" (dom/escape-html (axis-label a)) "</div>"
           "<div class=\"finding-headline\">" (dom/escape-html headline) "</div>"
           "<div class=\"finding-badge-cell\"><span class=\""
             (get severity-class s) "\">"
             (get severity-label s s)
           "</span></div>"
         "</div>")))

(defn- render-findings [findings]
  (let [host (dom/$ "statistics-findings")]
    (when host
      (dom/set-html! host (apply str (map finding-row findings))))))

;; ---- Column statistics table ----------------------------------------------

(defn- coverage-color [pct]
  (cond (>= pct 0.95) "#6ee7b7"
        (>= pct 0.50) "#fcd34d"
        :else         "#fca5a5"))

(defn- overlap-color [score]
  (when (some? score)
    (cond (< score 0.30) "#6ee7b7"
          (< score 0.70) "#fcd34d"
          :else          "#fca5a5")))

(defn- pct-str [v]
  (if (some? v)
    (str (.toFixed (js/Number (* 100.0 v)) 1) "%")
    "-"))

(defn- col-row-html [{:keys [name type files-with-bounds coverage
                              null-pct size-sum overlap-score
                              global-min global-max]}]
  (let [cov-pct (or coverage 0.0)
        cov-col (coverage-color cov-pct)
        ov-col  (overlap-color overlap-score)]
    (str "<tr>"
           "<td class=\"mono\">" (dom/escape-html (or name "-")) "</td>"
           "<td style=\"color:#9ca3af;font-size:11px\">" (dom/escape-html (or type "-")) "</td>"
           "<td class=\"num\">" (fmt/fmt-num (or files-with-bounds 0)) "</td>"
           "<td class=\"num\" style=\"color:" cov-col "\">"
             (pct-str cov-pct)
           "</td>"
           "<td class=\"num\">" (pct-str null-pct) "</td>"
           "<td class=\"num\" style=\"color:" (or ov-col "#9ca3af") "\">"
             (if (some? overlap-score) (pct-str overlap-score) "-")
           "</td>"
           "<td class=\"num\">" (fmt/fmt-bytes (or size-sum 0)) "</td>"
           "<td class=\"mono\" style=\"font-size:10px;color:#9ca3af\">"
             (dom/escape-html (or global-min "-"))
           "</td>"
           "<td class=\"mono\" style=\"font-size:10px;color:#9ca3af\">"
             (dom/escape-html (or global-max "-"))
           "</td>"
         "</tr>")))

(defn- render-column-stats [col-stats total-files files-no-stats]
  (let [head      (dom/$ "statistics-col-head")
        tbody     (dom/$ "statistics-col-rows")
        empty-el  (dom/$ "statistics-col-empty")
        sorted    (sort-by (fn [c] (- (or (:coverage c) 0.0))) col-stats)
        with-st   (- (or total-files 0) (or files-no-stats 0))]
    (dom/set-text! head
                   (str (count col-stats) " column"
                        (when (not= 1 (count col-stats)) "s")
                        " - " with-st " of " total-files " files have statistics"))
    (if (empty? col-stats)
      (do (dom/set-display! empty-el "")
          (dom/set-html! tbody ""))
      (do (dom/set-display! empty-el "none")
          (dom/set-html! tbody (apply str (map col-row-html sorted)))))))

;; ---- Puffin / NDV panel ---------------------------------------------------

(defn- puffin-blob-html [{:keys [type fields]}]
  (str "<div style=\"font-size:11px;color:#9ca3af;margin-top:4px\">"
         "<span style=\"color:#818cf8\">" (dom/escape-html (or type "?")) "</span>"
         " - fields: " (dom/escape-html (str/join ", " (map str fields)))
       "</div>"))

(defn- puffin-file-html [{:keys [path snapshot-id current? size-bytes blobs]}]
  (let [border (if current? "#6ee7b7" "#fcd34d")]
    (str "<div style=\"border-left:3px solid " border
         ";padding:6px 10px;margin-bottom:6px;background:#374151;border-radius:4px;border:1px solid rgba(255,255,255,0.1);border-left-width:3px\">"
           "<div style=\"display:flex;justify-content:space-between;align-items:baseline\">"
             "<span class=\"mono\" style=\"font-size:10px;color:#d4d4d8\">"
               (dom/escape-html (or path "-"))
             "</span>"
             "<span style=\"font-size:10px;color:#9ca3af\">"
               (fmt/fmt-bytes (or size-bytes 0))
             "</span>"
           "</div>"
           "<div style=\"font-size:10px;color:#9ca3af;margin-top:2px\">"
             "snapshot: " (dom/escape-html (str snapshot-id))
             (when current? " <span style=\"color:#6ee7b7\">(current)</span>")
           "</div>"
           (apply str (map puffin-blob-html blobs))
         "</div>")))

(defn- render-puffin [{:keys [files has-current?]}]
  (let [host     (dom/$ "statistics-puffin-body")
        status   (dom/$ "statistics-puffin-status")]
    (when host
      (if (empty? files)
        (do (dom/set-html! status
                           "<span class=\"badge badge-red\">not found</span>")
            (dom/set-html! host
                           (str "<div style=\"font-size:11px;color:#9ca3af;padding:8px 0\">"
                                  "No Puffin statistics files found. Engines cannot use NDV "
                                  "estimates for join cardinality. Run ANALYZE TABLE (Trino) or "
                                  "the equivalent to generate Puffin statistics."
                                "</div>")))
        (do (dom/set-html! status
                           (if has-current?
                             "<span class=\"badge badge-green\">current</span>"
                             "<span class=\"badge badge-amber\">stale</span>"))
            (dom/set-html! host (apply str (map puffin-file-html files))))))))

;; ---- Overlap analysis section --------------------------------------------

(defn- overlap-row-html [{:keys [name overlap-score coverage files-with-bounds]}]
  (when (some? overlap-score)
    (let [pct  (* 100.0 (double overlap-score))
          skip (* 100.0 (- 1.0 (double overlap-score)))
          col  (overlap-color overlap-score)]
      (str "<tr>"
             "<td class=\"mono\">" (dom/escape-html (or name "-")) "</td>"
             "<td class=\"num\" style=\"color:" col "\">"
               (.toFixed (js/Number pct) 1) "%"
             "</td>"
             "<td style=\"font-size:11px;color:#9ca3af\">"
               (cond
                 (< overlap-score 0.30)
                 (str "Good - engine skips ~" (.toFixed (js/Number skip) 0) "% of files")
                 (< overlap-score 0.70)
                 "Moderate - consider sorting writes by this column"
                 :else
                 "Poor - nearly all files scanned per point predicate")
             "</td>"
             "<td class=\"num\" style=\"color:#9ca3af\">"
               (pct-str coverage)
             "</td>"
           "</tr>"))))

(defn- render-overlap [col-stats]
  (let [host  (dom/$ "statistics-overlap-rows")
        empty (dom/$ "statistics-overlap-empty")]
    (when host
      (let [scored (->> col-stats
                        (filter #(and (some? (:overlap-score %))
                                      (>= (or (:coverage %) 0.0) 0.8)))
                        (sort-by :overlap-score)
                        (take 15))
            rows   (keep overlap-row-html scored)]
        (if (empty? rows)
          (do (dom/set-display! empty "")
              (dom/set-html! host ""))
          (do (dom/set-display! empty "none")
              (dom/set-html! host (apply str rows))))))))

;; ---- Top-level render / load --------------------------------------------

(defn render [view]
  (render-findings   (or (:findings view) []))
  (render-column-stats (or (:column-stats view) [])
                       (or (:total-files view) 0)
                       (or (:files-no-stats view) 0))
  (render-puffin     (or (:puffin view) {:files [] :has-current? false}))
  (render-overlap    (or (:column-stats view) [])))

(defn- maybe-load-from-hash! []
  (let [h (.. js/window -location -hash)]
    (when (and h (= "#statistics" h))
      (let [t (target/snapshot)]
        (when (not= t @last-target)
          (reset! last-target t)
          (-> (api/fetch-json (api/statistics-url t))
              (.then (fn [{:keys [ok? body]}]
                       (when ok? (render body))))))))))

(defn load!
  "Fetch /statistics and render. Coalesces duplicate fetches against
   the same target so re-activating the tab is a no-op until the
   table changes."
  []
  (let [t (target/snapshot)]
    (when (not= t @last-target)
      (reset! last-target t)
      (-> (api/fetch-json (api/statistics-url t))
          (.then (fn [{:keys [ok? body]}]
                   (when ok? (render body))))))))

(defn invalidate!
  "Clear the cached target so the next load! re-fetches."
  []
  (reset! last-target nil))

(defn wire-activation!
  "Lazy load: fetch /statistics only when the tab becomes active.
   Subscribes to both tab click and hashchange for deep-link support."
  []
  (let [tab (.querySelector js/document ".tab[data-tab=\"statistics\"]")]
    (when tab
      (dom/on tab "click" (fn [_] (load!)))))
  (.addEventListener js/window "hashchange"
                     (fn [_] (maybe-load-from-hash!)))
  (maybe-load-from-hash!))
