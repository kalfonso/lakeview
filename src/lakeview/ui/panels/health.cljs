(ns lakeview.ui.panels.health
  "Health tab: top header / stats row / score card / components card /
   banner / refreshed indicator. Mirrors the inline JS that previously
   lived in resources/public/index.html (renderHeader, renderStats,
   renderScoreCard, renderComponents, showBanner, ...)."
  (:require [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]))

;; Mockup row order; matches docs/API.md weight grouping.
(def ^:private axis-order
  ["small-files" "manifest-bloat" "delete-burden" "storage-bloat"])

;; "Delete burden" matches the PRD glossary entry ("Delete file
;; burden") and disambiguates the score-vs-count read -- "Delete
;; files" alone next to a 100 score read as "100 delete files".
(def ^:private axis-label
  {"small-files"    "Small files"
   "manifest-bloat" "Manifest bloat"
   "delete-burden"  "Delete burden"
   "storage-bloat"  "Storage bloat"})

(defonce ^:private state
  (atom {:last-fetched-ms nil}))

(defn axis-detail
  "Compute the per-axis raw-value subtitle shown next to the axis label."
  [axis c]
  (cond
    (nil? c) ""

    (= axis "small-files")
    (str (or (:small-files c) 0) " / " (or (:total-files c) 0))

    (= axis "manifest-bloat")
    (str "avg " (js/Math.round (or (:avg-files-per-manifest c) 0))
         " files / " (or (:manifest-count c) 0) " manifests")

    (= axis "delete-burden")
    (let [d-f (or (:delete-files c) 0)
          a-f (or (:data-files c) 0)
          pct (if (pos? a-f) (js/Math.round (* 100 (/ d-f a-f))) 0)]
      (str d-f " / " a-f " (" pct "%)"))

    (= axis "storage-bloat")
    (let [m (:multiplier c)]
      (cond
        (nil? m) "n/a"
        (or (= m "Infinity") (not (js/isFinite m))) "+inf x"
        :else (str (.toFixed (js/Number m) 2) "x")))

    :else ""))

(defn show-banner
  "Render the page-level banner. `msg` blank/nil hides the element."
  [msg kind]
  (let [b (dom/$ "banner")]
    (when b
      (dom/set-text! b (or msg ""))
      (dom/set-class! b (str "banner "
                             (if (= kind "error") "banner-error" "banner-info")))
      (dom/set-display! b (if (and msg (seq msg)) "block" "none")))))

(defn render-refreshed-indicator
  "1 s ticker that updates the `refreshed Ns ago` label on the score
   card and the sidebar sync status."
  []
  (let [el (dom/$ "committed-at")
        sb (dom/$ "sidebar-sync")
        last-ms (:last-fetched-ms @state)]
    (if (nil? last-ms)
      (do (dom/set-text! el "")
          (dom/set-text! sb "connecting..."))
      (let [ago (fmt/relative-time (- (.now js/Date) last-ms))]
        (dom/set-text! el (str "refreshed " ago))
        (dom/set-text! sb (str "synced " ago))))))

(defn mark-refreshed!
  "Update the last-fetched timestamp; called by the orchestrator on
   every successful `/health` response."
  []
  (swap! state assoc :last-fetched-ms (.now js/Date))
  (render-refreshed-indicator))

(defn render-header [view]
  (let [tref (:table-ref view)
        score (get-in view [:health :score])
        grade (fmt/score-grade score)
        badge (dom/$ "header-score-badge")]
    (dom/set-text! (dom/$ "page-title") (:table tref))
    (dom/set-text! (dom/$ "page-subtitle")
                   (str (:catalog tref) "." (:schema tref) "." (:table tref)))
    (dom/set-text! (dom/$ "bc-catalog") (:catalog tref))
    (dom/set-text! (dom/$ "bc-schema")  (:schema tref))
    (dom/set-text! (dom/$ "bc-table")   (:table tref))
    (when badge
      (dom/set-class! badge (fmt/badge-class-for grade))
      (dom/set-text!  badge (str "health " score "/100"))
      (dom/set-display! badge ""))))

(defn render-stats [view]
  (let [m (:metrics view)]
    (dom/set-text! (dom/$ "stat-snapshots")        (fmt/fmt-num (or (:snapshot-count m) 0)))
    (dom/set-text! (dom/$ "stat-data-files")       (fmt/fmt-num (or (:data-files m) 0)))
    (dom/set-text! (dom/$ "stat-data-files-sub")
                   (str (fmt/fmt-num (or (:small-files m) 0)) " small"))
    (dom/set-text! (dom/$ "stat-partitions")       (fmt/fmt-num (or (:partition-count m) 0)))
    (dom/set-text! (dom/$ "stat-delete-files")     (fmt/fmt-num (or (:delete-files m) 0)))))

(defn render-score-card [view]
  (let [score (get-in view [:health :score])
        grade (fmt/score-grade score)
        num   (dom/$ "score-num")]
    (dom/set-text!  num (str score))
    (dom/set-class! num (str "score-num" (if (= grade "good") "" (str " " grade))))
    (dom/set-text!  (dom/$ "score-grade") "/ 100")
    (dom/set-text!  (dom/$ "score-trend") "composite weighted")
    (render-refreshed-indicator)))

(defn render-components [view]
  (let [host    (dom/$ "component-rows")
        h       (or (:health view) {})
        comps   (or (:components h) {})
        weights (or (:weights h) {})
        ;; The /health response keywordizes nested keys, but the panel
        ;; code keeps "axis" as a string so the axis order list and
        ;; the per-axis branch above can stay in lockstep with the
        ;; original JS layout. Pre-build a keyword<->string lookup.
        axis-rows
        (apply str
               (for [axis axis-order
                     :let [c (get comps (keyword axis))]
                     :when c]
                 (let [score (:score c)
                       grade (fmt/score-grade score)]
                   (str "<div class=\"component-row\">"
                          "<div class=\"component-name\">" (get axis-label axis)
                            "<span class=\"component-value\" style=\"margin-left:8px;color:#6e7681\">"
                              (axis-detail axis c) "</span></div>"
                          "<div class=\"component-bar-wrap\"><div class=\"component-bar bar-" grade
                            "\" style=\"width:" score "%\"></div></div>"
                          "<div class=\"component-value\">" score "</div>"
                          "<div class=\"component-weight\">"
                            "&times;" (.toFixed (js/Number (or (get weights (keyword axis)) 0)) 2)
                          "</div>"
                        "</div>"))))
        composite-grade (fmt/score-grade (:score h))
        composite-row
        (str "<div class=\"component-row\""
             " style=\"font-weight:500;border-top:1px solid #21262d;padding-top:10px;margin-top:4px\">"
                "<div class=\"component-name\" style=\"color:#e6edf3\">Composite (weighted)</div>"
                "<div class=\"component-bar-wrap\"><div class=\"component-bar bar-" composite-grade
                  "\" style=\"width:" (or (:score h) 0) "%\"></div></div>"
                "<div class=\"component-value\">" (or (:score h) 0) "</div>"
                "<div class=\"component-weight\">&times;1.00</div>"
              "</div>")]
    (dom/set-html! host (str axis-rows composite-row))))
