(ns lakeview.ui.panels.health
  "Health tab: top header, stats row, findings list, file-size
   distribution bar, banner, refreshed indicator.

   Issue #94 dropped the composite 0-100 health score. The score card
   is gone; the findings list (one row per axis with a severity badge
   + headline + detail) replaces it. A small `.health-buckets-bar` row
   above the findings shows the file-size distribution so operators
   can see the small-file problem directly."
  (:require [clojure.string :as str]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]))

(def ^:private bucket-order
  ["tiny" "small" "medium" "large" "huge"])

(def ^:private bucket-label
  {"tiny"   "< 1 MiB"
   "small"  "1-32 MiB"
   "medium" "32-128 MiB"
   "large"  "128-512 MiB"
   "huge"   ">= 512 MiB"})

(def ^:private severity-class
  ;; Matches the mockup CSS palette: greens / ambers / reds.
  {"ok"    "badge badge-green"
   "watch" "badge badge-amber"
   "act"   "badge badge-red"})

(def ^:private severity-label
  {"ok"    "ok"
   "watch" "watch"
   "act"   "act now"})

(def ^:private bucket-color
  ;; CSS color tokens; align with the existing format-bar palette.
  {"tiny"   "#f85149"   ; red (the problem)
   "small"  "#d29922"   ; amber (still small)
   "medium" "#58a6ff"   ; blue (acceptable)
   "large"  "#3fb950"   ; green (target sweet spot)
   "huge"   "#a371f7"}) ; violet (over-sized but ok)

(defonce ^:private state
  (atom {:last-fetched-ms nil}))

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
  "1 s ticker that updates the `refreshed Ns ago` label on the
   findings card and the sidebar sync status."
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
  (let [tref  (:table-ref view)
        findings (:findings view)
        worst (reduce (fn [a {:keys [severity]}]
                        (let [s (name severity)]
                          (cond
                            (= s "act") "act"
                            (and (= s "watch") (not= a "act")) "watch"
                            :else a)))
                      "ok" findings)
        badge (dom/$ "header-score-badge")]
    (dom/set-text! (dom/$ "page-title") (:table tref))
    (dom/set-text! (dom/$ "page-subtitle")
                   (str (:catalog tref) "." (:schema tref) "." (:table tref)))
    (dom/set-text! (dom/$ "bc-catalog") (:catalog tref))
    (dom/set-text! (dom/$ "bc-schema")  (:schema tref))
    (dom/set-text! (dom/$ "bc-table")   (:table tref))
    (when badge
      (dom/set-class! badge (get severity-class worst))
      (dom/set-text!  badge (str "status: " (get severity-label worst)))
      (dom/set-display! badge ""))))

(defn render-stats [view]
  (let [m (:metrics view)]
    (dom/set-text! (dom/$ "stat-snapshots")    (fmt/fmt-num (or (:snapshot-count m) 0)))
    (dom/set-text! (dom/$ "stat-data-files")   (fmt/fmt-num (or (:data-files m) 0)))
    (dom/set-text! (dom/$ "stat-data-files-sub")
                   (str (fmt/fmt-num (or (:small-files m) 0)) " small"))
    (dom/set-text! (dom/$ "stat-partitions")   (fmt/fmt-num (or (:partition-count m) 0)))
    (dom/set-text! (dom/$ "stat-delete-files") (fmt/fmt-num (or (:delete-files m) 0)))))

(defn- bucket-row [total-files {:keys [bucket files bytes]}]
  (let [k    (name bucket)
        pct  (if (pos? total-files)
               (* 100.0 (/ files (max 1 total-files)))
               0.0)
        seg  (when (pos? pct)
               (str "<div class=\"storage-seg\" style=\"width:"
                    (.toFixed (js/Number pct) 2) "%;background:"
                    (get bucket-color k "#30363d") "\">"
                    (when (>= pct 8) (str (.toFixed (js/Number pct) 0) "%"))
                    "</div>"))
        legend (str "<div class=\"storage-legend-row\">"
                      "<span><span class=\"dot\" style=\"background:"
                        (get bucket-color k "#30363d") "\"></span>"
                        (dom/escape-html (get bucket-label k k)) "</span>"
                      "<span>" (fmt/fmt-num files) " files - "
                        (fmt/fmt-bytes bytes) "</span>"
                    "</div>")]
    {:seg (or seg "") :legend legend}))

(defn render-file-size-buckets [view]
  (let [host (dom/$ "health-buckets")
        buckets (or (:file-size-buckets view) [])
        ;; The wire form uses keyword keys (JSON read-string keywordizes).
        ;; Index by string name so the local order/label maps work.
        bymap (into {} (map (fn [b] [(name (:bucket b)) b])) buckets)
        rows   (mapv (fn [k] (or (get bymap k)
                                 {:bucket (keyword k) :files 0 :bytes 0}))
                     bucket-order)
        total  (reduce + 0 (map :files rows))
        rendered (mapv (partial bucket-row total) rows)
        stack    (str "<div class=\"storage-stack\">"
                      (apply str (map :seg rendered)) "</div>")
        legend   (apply str (map :legend rendered))]
    (when host
      (dom/set-html! host
                     (str "<div class=\"storage-bar-title\">File size distribution</div>"
                          stack
                          legend))
      (dom/set-display! host (if (pos? total) "" "none")))))

(defn- finding-row [{:keys [axis severity headline detail]}]
  (let [s (name severity)
        a (name axis)
        ;; Detail goes into the row's title attribute so hover reveals
        ;; it without growing the row height. The row itself shows the
        ;; axis + headline + severity badge -- enough for a scan.
        title (dom/escape-html (str/replace (or detail "") #"\s+" " "))]
    (str "<div class=\"finding-row finding-" s "\" title=\"" title "\">"
           "<div class=\"finding-axis\">" (dom/escape-html (case a
                                                              "small-files"   "Small files"
                                                              "delete-burden" "Delete burden"
                                                              "manifest-bloat" "Manifest bloat"
                                                              "storage-bloat"  "Storage bloat"
                                                              a)) "</div>"
           "<div class=\"finding-headline\">" (dom/escape-html headline) "</div>"
           "<div class=\"finding-badge-cell\"><span class=\"" (get severity-class s)
             "\">" (get severity-label s s) "</span></div>"
         "</div>")))

(defn render-findings [view]
  (let [host (dom/$ "health-findings")
        rows (mapv finding-row (:findings view))]
    (when host
      (dom/set-html! host (apply str rows))
      (render-refreshed-indicator))))

(defn render
  "Top-level entry called by the orchestrator after a successful
   /health fetch."
  [view]
  (render-header view)
  (render-stats view)
  (render-file-size-buckets view)
  (render-findings view))
