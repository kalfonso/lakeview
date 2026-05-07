(ns lakeview.ui.views.health
  "PRD view 1: live Health panel.

   Renders the response from `GET /api/v1/catalogs/{c}/tables/{s}.{t}/health`
   per docs/API.md §4.1: composite score gauge, per-axis component bars,
   raw metrics table. CSS classes mirror mockups/lakeview_ui.html so the
   visual stays in sync without a redesign."
  (:require [re-frame.core :as rf]
            [lakeview.ui.api]))

;; ----- score grading (matches mockup's good/warn/bad bands) ---------------

(defn grade
  "Map a 0-100 score to one of `:good` / `:warn` / `:bad`. Thresholds match
   the mockup's `gradeFor`: >=75 good, >=55 warn, otherwise bad."
  [score]
  (cond
    (nil? score)  :bad
    (>= score 75) :good
    (>= score 55) :warn
    :else         :bad))

(defn- bar-class [g]
  (case g :good "bar-good" :warn "bar-warn" "bar-bad"))

(defn- score-class [g]
  (case g :good "" :warn " warn" " bad"))

;; ----- per-axis raw-value formatting -------------------------------------

(defn- pct-of [n d]
  (if (or (nil? d) (zero? d)) 0
      (Math/round (* 100.0 (/ (or n 0) (double d))))))

(defmulti axis-value
  "Return the human string for the right-side `value` cell of a component
   row. Dispatched on the component key because the per-axis shape varies
   (count ratios for small-files, multipliers for storage-bloat, etc.)."
  (fn [k _] k))

(defmethod axis-value :small-files [_ {:keys [small-files total-files]}]
  (str (or small-files 0) " / " (or total-files 0)
       " (" (pct-of small-files total-files) "%)"))

(defmethod axis-value :delete-burden [_ {:keys [delete-files data-files ratio]}]
  (let [pct (Math/round (* 100.0 (or ratio 0)))]
    (str (or delete-files 0) " / " (or data-files 0) " (" pct "%)")))

(defmethod axis-value :manifest-bloat [_ {:keys [avg-files-per-manifest manifest-count]}]
  (str "avg " (Math/round (or avg-files-per-manifest 0))
       " files / " (or manifest-count 0) " manifests"))

(defmethod axis-value :storage-bloat [_ {:keys [multiplier]}]
  (cond
    (nil? multiplier) "n/a"
    (or (= multiplier ##Inf) (= multiplier "Infinity")) "+inf x"
    :else (str (.toFixed (js/Number. multiplier) 2) "x")))

(defmethod axis-value :default [_ _] "")

(def ^:private axis-order
  "Display order for component rows; mirrors the weight grouping in
   `lakeview.health/weights` and matches the mockup."
  [:small-files :manifest-bloat :delete-burden :storage-bloat])

(def ^:private axis-label
  ;; "Delete burden" matches the PRD glossary entry ("Delete file
  ;; burden") and disambiguates the score-vs-count read in the
  ;; components-card -- a 100/100 score next to a 0/N detail string
  ;; was being read as "100 delete files" rather than "best score".
  {:small-files    "Small files"
   :manifest-bloat "Manifest bloat"
   :delete-burden  "Delete burden"
   :storage-bloat  "Storage bloat"})

;; ----- relative-time formatter (issue #69 last-updated indicator) --------

(defn relative-time
  "Render a millisecond delta (now - committed-at) as a short
   human string. Buckets: 'just now' (< 5s), 'Ns ago' (< 60s),
   'Nm ago' (< 60m), 'Nh ago' otherwise. nil / negative -> '-'."
  [delta-ms]
  (cond
    (or (nil? delta-ms) (neg? delta-ms)) "-"
    (< delta-ms 5000)                    "just now"
    (< delta-ms 60000)                   (str (Math/floor (/ delta-ms 1000)) "s ago")
    (< delta-ms 3600000)                 (str (Math/floor (/ delta-ms 60000)) "m ago")
    :else                                (str (Math/floor (/ delta-ms 3600000)) "h ago")))

;; ----- pure renderers -----------------------------------------------------

(defn score-card
  "Hiccup builder for the composite-score tile. Invoked as a function so
   tests can inspect the returned tree without mounting React.

   `age-text` is the relative-time string for the most recent fetch
   (issue #69). When nil, the refreshed-indicator row is omitted."
  ([health] (score-card health nil))
  ([{:keys [score]} age-text]
   (let [g     (grade score)
         score (or score 0)]
     [:div.score-card
      [:div {:class (str "score-num" (score-class g))} score]
      [:div.score-grade "/ 100"]
      [:div.score-trend (str "axis " (name g))]
      (when age-text
        [:div.score-refreshed
         {:style {:font-size "10px" :color "#6e7681" :margin-top "8px"
                  :letter-spacing ".04em"}}
         (str "last refreshed " age-text)])])))

(defn component-row
  "Hiccup builder: one per-axis row in the breakdown card. The raw
   per-axis value (e.g. `8120 / 12450 (65%)` for small-files) is shown
   as a mono subtitle next to the axis label so users can see *why*
   without flipping to the raw-metrics table."
  [k component weight]
  (let [score (or (:score component) 0)
        g     (grade score)]
    [:div.component-row
     [:div.component-name
      (axis-label k)
      [:span.mono {:style {:margin-left "8px" :font-size "10px"}}
       (axis-value k component)]]
     [:div.component-bar-wrap
      [:div {:class (str "component-bar " (bar-class g))
             :style {:width (str score "%")}}]]
     [:div.component-value score]
     [:div.component-weight
      (str "x" (.toFixed (js/Number. (or weight 0)) 2))]]))

(defn components-card
  "Hiccup builder for the per-axis breakdown card with composite row."
  [{:keys [score weights components]}]
  [:div.components-card
   [:div {:style {:font-size "11px" :color "#6e7681"
                  :letter-spacing "0.06em" :text-transform "uppercase"
                  :margin-bottom "10px"}}
    "Component breakdown"]
   (into [:div]
         (for [k axis-order
               :let [c (get components k)]
               :when c]
           (with-meta (component-row k c (get weights k))
                      {:key (name k)})))
   [:div.component-row {:style {:font-weight 500
                                :border-top "1px solid #21262d"
                                :padding-top "10px" :margin-top "4px"}}
    [:div.component-name {:style {:color "#e6edf3"}} "Composite (weighted)"]
    [:div.component-bar-wrap
     [:div {:class (str "component-bar " (bar-class (grade score)))
            :style {:width (str (or score 0) "%")}}]]
    [:div.component-value (or score 0)]
    [:div.component-weight "x1.00"]]])

(defn metrics-table
  "Hiccup builder: raw metrics rendered as a flat table so the
   responder is debuggable without the React devtools."
  [metrics]
  [:div.table-wrap
   [:div.section-head
    [:span.section-head-title "Raw metrics"]]
   [:table.data-table
    (into [:tbody]
          (for [[k v] (sort-by (comp name first) (or metrics {}))]
            (with-meta
              [:tr
               [:td (name k)]
               [:td.num (cond
                          (nil? v) "-"
                          (number? v) (str v)
                          :else (str v))]]
              {:key (name k)})))]])

(defn error-banner [{:keys [status detail]}]
  [:div.banner.banner-error
   [:strong (str "Health fetch failed (" status "). ")]
   [:span (or detail "no detail")]])

(defn panel
  "Pure render of the Health panel from a parsed response map. Extracted
   so the unit test can render it without mounting the re-frame app.
   The component builders are invoked as plain functions (not held as
   reagent component refs) so the returned tree is fully realized.

   `:last-fetched-ms` (issue #69) is the wall-clock time the latest
   fetch completed; combined with `:now-ms` it drives the
   `last refreshed Ns ago` indicator on the score card. Tests pass an
   explicit `:now-ms` to keep the renderer deterministic; production
   callers omit it and the panel reads `js/Date.now`."
  [{:keys [error response loading? last-fetched-ms now-ms]}]
  (let [now      (or now-ms (when (exists? js/Date) (.now js/Date)))
        delta    (when (and last-fetched-ms now) (- now last-fetched-ms))
        age-text (when delta (relative-time delta))]
    [:div
     (when error (error-banner error))
     (when loading? [:div.banner.banner-info "Loading health..."])
     (when response
       (let [{:keys [health metrics]} response]
         [:div
          [:div.health-grid
           (score-card health age-text)
           (components-card health)]
          (metrics-table metrics)]))]))

;; ----- re-frame plumbing --------------------------------------------------

(rf/reg-event-fx
 :health/fetch
 (fn [{:keys [db]} [_ table-ref]]
   ;; Preserve the prior :response while loading? is true so a tick
   ;; refresh does not flash the panel back to a blank state. The
   ;; previous shape clobbered :response, which made every poll tick
   ;; visibly redraw to "Loading..." instead of in-place updating.
   (let [prior (get db :health/state)]
     {:db (assoc db :health/state (-> prior
                                      (assoc :loading? true
                                             :table-ref table-ref)
                                      (dissoc :error)))
      :fetch-health {:table-ref  table-ref
                     :on-success [:health/loaded]
                     :on-error   [:health/failed]}})))

(rf/reg-event-fx
 :health/loaded
 (fn [{:keys [db]} [_ response]]
   {:db (assoc db :health/state {:loading?         false
                                 :response         response
                                 :last-fetched-ms  (.now js/Date)})
    :health/poll-completed nil}))

(rf/reg-event-fx
 :health/failed
 (fn [{:keys [db]} [_ err]]
   ;; Keep the prior :response on error so the user retains visibility
   ;; into the most recent successful scan; surface the error in the
   ;; banner alongside it. Polling continues regardless.
   (let [prior (get db :health/state)]
     {:db (assoc db :health/state (-> prior
                                      (assoc :loading? false :error err)))
      :health/poll-completed nil})))

(rf/reg-sub
 :health/state
 (fn [db _] (get db :health/state)))

(defn live-panel
  "Re-frame-bound mount point. Subscribes to the health state set by
   the `:health/fetch` event. The `last-fetched-ms` field is set by
   `:health/loaded` and feeds the issue-#69 last-refreshed indicator."
  []
  (let [state @(rf/subscribe [:health/state])]
    [panel state]))
