(ns lakeview.ui.panels.storage
  "Storage tab (PRD view 3 / issue #79): time-travel retention bar,
   file-format bar, per-partition table."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defn render-retention-bar [view]
  (let [cur  (or (js/Number (:current-bytes view)) 0)
        trav (or (js/Number (:time-travel-bytes view)) 0)
        tot  (+ cur trav)
        pct-c (if (zero? tot) 0 (js/Math.round (* (/ cur tot) 100)))
        pct-t (if (zero? tot) 0 (max 0 (- 100 pct-c)))
        bar (dom/$ "storage-retention-bar")]
    (dom/set-html!
     bar
     (str "<div class=\"storage-seg seg-current\" style=\"width:" pct-c "%\">"
            (if (>= pct-c 8) (fmt/fmt-bytes cur) "")
          "</div>"
          "<div class=\"storage-seg seg-retention\" style=\"width:" pct-t "%\">"
            (if (>= pct-t 8) (fmt/fmt-bytes trav) "")
          "</div>"))
    (dom/set-html!
     (dom/$ "storage-retention-legend")
     (str "<div class=\"storage-legend-row\">"
            "<span><span class=\"dot\" style=\"background:#3fb950\"></span>current snapshot</span>"
            "<span class=\"storage-cost\">" (fmt/fmt-bytes cur) "</span>"
          "</div>"
          "<div class=\"storage-legend-row\">"
            "<span><span class=\"dot\" style=\"background:#1f6feb\"></span>retained (time-travel)</span>"
            "<span class=\"storage-cost\">" (fmt/fmt-bytes trav) "</span>"
          "</div>"))))

(defn render-format-bar [view]
  (let [fmts  (or (:file-formats view) [])
        total (reduce (fn [acc f] (+ acc (or (js/Number (:bytes f)) 0))) 0 fmts)
        bar   (dom/$ "storage-format-bar")
        legend (dom/$ "storage-format-legend")]
    (cond
      (or (empty? fmts) (zero? total))
      (do (dom/set-html! bar "")
          (dom/set-html! legend
                         "<div class=\"storage-legend-row\" style=\"color:#484f58\">no data files in current snapshot</div>"))

      :else
      (do
        (dom/set-html!
         bar
         (apply str
                (for [f fmts
                      :let [pct (js/Math.round (* (/ (or (js/Number (:bytes f)) 0) total) 100))
                            fmt-name (:file-format f)]]
                  (str "<div class=\"storage-seg\" style=\"background:"
                       (fmt/color-for-format fmt-name)
                       ";width:" pct "%\">"
                       (if (>= pct 8)
                         (str (.toLowerCase fmt-name) " " pct "%")
                         "")
                       "</div>"))))
        (dom/set-html!
         legend
         (apply str
                (for [f fmts
                      :let [fmt-name (:file-format f)]]
                  (str "<div class=\"storage-legend-row\">"
                         "<span><span class=\"dot\" style=\"background:"
                              (fmt/color-for-format fmt-name) "\"></span>"
                           (.toLowerCase fmt-name) "</span>"
                         "<span class=\"storage-cost\">"
                           (fmt/fmt-num (or (js/Number (:files f)) 0)) " files - "
                           (fmt/fmt-bytes (:bytes f))
                         "</span>"
                       "</div>"))))))))

(defn render-partitions [view]
  (let [rows  (or (:partitions view) [])
        empty (dom/$ "storage-empty")
        max-bytes (or (reduce (fn [m r]
                                (max m (or (js/Number (:partition_bytes r)) 0)))
                              0 rows)
                      1)
        max-bytes (if (zero? max-bytes) 1 max-bytes)]
    (dom/set-display! empty (if (zero? (count rows)) "" "none"))
    (dom/set-html!
     (dom/$ "partition-rows")
     (apply str
            (for [r rows
                  :let [bytes (or (js/Number (:partition_bytes r)) 0)
                        pct (js/Math.round (* (/ bytes max-bytes) 100))]]
              ;; Per the issue's open question: retained bytes column
              ;; equals current bytes for v1; v2 will diverge once
              ;; per-partition retention is computed.
              (str "<tr>"
                     "<td class=\"mono\">" (or (:partition r) "-") "</td>"
                     "<td class=\"num\">" (fmt/fmt-num (or (js/Number (:partition_files r)) 0)) "</td>"
                     "<td class=\"num\">" (fmt/fmt-bytes bytes) "</td>"
                     "<td class=\"num\">" (fmt/fmt-bytes bytes) "</td>"
                     "<td><div class=\"partition-bar-wrap\">"
                       "<div class=\"partition-bar\" style=\"width:" pct "%\"></div>"
                     "</div></td>"
                   "</tr>"))))))

(defn render-storage [view]
  (render-retention-bar view)
  (render-format-bar view)
  (render-partitions view))

(defn load! []
  (-> (api/fetch-json (api/storage-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render-storage body))))))
