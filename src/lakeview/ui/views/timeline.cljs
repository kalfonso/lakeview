(ns lakeview.ui.views.timeline
  "PRD view 2: live Change Timeline panel.

   Renders the response from `GET /api/v1/catalogs/{c}/tables/{s}.{t}/timeline`
   per docs/API.md §4.2. The mockup's Timeline tab uses an absolute-positioned
   horizontal axis with dot events; the issue (#55 'Out of scope') explicitly
   biases the v1 cljs render to a tabular layout so we ship without a charting
   dependency. Operation/engine breakdown chips and the daily bucket are
   rendered as labelled CSS bars (re-using the `.component-bar` classes from
   the Health panel)."
  (:require [clojure.string :as str]
            [re-frame.core :as rf]
            [lakeview.ui.api]))

;; ----- formatting --------------------------------------------------------

(def ^:private thousands-re
  (js/RegExp. "\\B(?=(\\d{3})+(?!\\d))" "g"))

(defn fmt-int
  "Comma-thousands a non-negative integer; nil/missing renders as 0."
  [n]
  (let [n (or n 0)]
    (-> (.toString n)
        (.replace thousands-re ","))))

(defn- safe-pct [num denom]
  (if (or (nil? denom) (zero? denom)) 0
      (Math/round (* 100.0 (/ (or num 0) (double denom))))))

(defn- as-str
  "Coerce a label that may arrive as keyword or string. JSON keys come
   through `js->clj :keywordize-keys true` so the analytics summary's
   `{:append 142}` originated as `{\"append\" 142}` on the wire; raw
   snapshot rows preserve the engine's strings (`\"append\"`) verbatim."
  [v]
  (cond (keyword? v) (name v)
        (nil? v)     ""
        :else        (str v)))

(defn- op-class
  "CSS class suffix for an operation badge. Append/overwrite/delete/replace
   match the mockup's op-dot palette; anything else falls through to a
   neutral grey."
  [op]
  (case (as-str op)
    "append"    "op-append"
    "overwrite" "op-overwrite"
    "delete"    "op-delete"
    "replace"   "op-replace"
    "op-other"))

;; ----- breakdown rows ----------------------------------------------------

(defn- breakdown-rows
  "Build hiccup rows for an `{label count}` map (operations or engines).
   Pure transform so unit tests can call it directly. The bar width
   reflects the share of the total."
  [counts label-formatter]
  (let [total (apply + (vals (or counts {})))]
    (for [[label n] (sort-by (comp - second) (or counts {}))]
      ^{:key (as-str label)}
      [:div.timeline-breakdown-row
       [:div.timeline-breakdown-label (label-formatter label)]
       [:div.component-bar-wrap
        [:div.component-bar.bar-info
         {:style {:width (str (safe-pct n total) "%")}}]]
       [:div.timeline-breakdown-count (fmt-int n)]
       [:div.timeline-breakdown-pct
        (str (safe-pct n total) "%")]])))

(defn totals-strip
  "Top-of-panel totals card. `summary` is `:summary` from the response;
   `days` is the requested window so the user knows the denominator."
  [{:keys [summary days]}]
  (let [{:keys [commits files-added files-deleted]}
        (get summary :totals)]
    [:div.stats-row
     [:div.stat-card
      [:div.stat-label "Commits"]
      [:div.stat-value (fmt-int commits)]
      [:div.stat-sub (str "last " (or days 30) " days")]]
     [:div.stat-card
      [:div.stat-label "Files added"]
      [:div.stat-value (fmt-int files-added)]
      [:div.stat-sub "across all snapshots"]]
     [:div.stat-card
      [:div.stat-label "Files deleted"]
      [:div.stat-value (fmt-int files-deleted)]
      [:div.stat-sub "across all snapshots"]]
     [:div.stat-card
      [:div.stat-label "Engines"]
      [:div.stat-value (fmt-int (count (:engines summary)))]
      [:div.stat-sub
       (str/join ", "
                 (->> (:engines summary)
                      (sort-by (comp - second))
                      (map (comp as-str first))))]]]))

(defn operations-card
  "Operation-mix breakdown card. Counts come from `summary.operations`."
  [summary]
  [:div.timeline-breakdown
   [:div.section-head
    [:span.section-head-title "Operations"]]
   (into [:div.timeline-breakdown-body]
         (breakdown-rows (:operations summary)
                         (fn [op]
                           [:span.timeline-op-label
                            [:span {:class (str "op-dot " (op-class op))}]
                            (as-str op)])))])

(defn engines-card
  "Engine-mix breakdown card. Counts come from `summary.engines`."
  [summary]
  [:div.timeline-breakdown
   [:div.section-head
    [:span.section-head-title "Engines"]]
   (into [:div.timeline-breakdown-body]
         (breakdown-rows (:engines summary) as-str))])

(defn daily-table
  "Daily-bucket breakdown rendered as a flat table (mockup is bias-tabular
   per #55 scope). Rows are sorted newest-first."
  [summary]
  [:div.table-wrap
   [:div.section-head
    [:span.section-head-title "Daily activity"]]
   [:table.data-table
    [:thead
     [:tr
      [:th "day"]
      [:th.num "commits"]
      [:th.num "files added"]
      [:th.num "files deleted"]
      [:th "operations"]]]
    (into [:tbody]
          (for [{:keys [day commits files-added files-deleted operations]}
                (sort-by :day #(compare %2 %1) (or (:daily summary) []))]
            ^{:key day}
            [:tr
             [:td.mono day]
             [:td.num (fmt-int commits)]
             [:td.num (fmt-int files-added)]
             [:td.num (fmt-int files-deleted)]
             [:td (str/join " "
                              (for [[op n] (sort-by (comp - second) (or operations {}))]
                                (str (as-str op) ":" n)))]]))]])

(defn transitions-card
  "Schema-id transitions card. Empty when the table never changed schema
   in the requested window."
  [summary]
  (let [trs (or (:transitions summary) [])]
    [:div.table-wrap
     [:div.section-head
      [:span.section-head-title
       (str "Schema transitions (" (count trs) ")")]]
     (if (empty? trs)
       [:div.placeholder "No schema changes in this window."]
       [:table.data-table
        [:thead
         [:tr
          [:th.num "from"]
          [:th.num "to"]
          [:th "snapshot id"]
          [:th "committed at"]]]
        (into [:tbody]
              (for [{:keys [from to snapshot-id committed-at]} trs]
                ^{:key (str snapshot-id)}
                [:tr
                 [:td.num (fmt-int from)]
                 [:td.num (fmt-int to)]
                 [:td.mono (str snapshot-id)]
                 [:td.mono (or committed-at "-")]]))])]))

(defn snapshots-table
  "Raw snapshot rows, newest-first. Keys are snake_case because the API
   preserves the engine's column names (docs/API.md §4.2)."
  [snapshots]
  [:div.table-wrap
   [:div.section-head
    [:span.section-head-title (str "Snapshots (" (count snapshots) ")")]]
   [:table.data-table
    [:thead
     [:tr
      [:th "snapshot id"]
      [:th "operation"]
      [:th.num "files added"]
      [:th.num "files deleted"]
      [:th "engine"]
      [:th "committed at"]
      [:th.num "schema"]
      [:th "parent"]]]
    (into [:tbody]
          (for [{:keys [snapshot_id parent_id committed_at operation
                        files_added files_deleted engine schema_id]}
                snapshots]
            ^{:key (str snapshot_id)}
            [:tr
             [:td.mono (str snapshot_id)]
             [:td [:span.snapshot-row-op
                   [:span {:class (str "op-dot " (op-class operation))}]
                   (or operation "unknown")]]
             [:td.num (fmt-int files_added)]
             [:td.num (fmt-int files_deleted)]
             [:td (or engine "-")]
             [:td.mono (or committed_at "-")]
             [:td.num (fmt-int schema_id)]
             [:td.mono (when parent_id (str parent_id))]]))]])

;; ----- panel + error -----------------------------------------------------

(defn error-banner [{:keys [status detail]}]
  [:div.banner.banner-error
   [:strong (str "Timeline fetch failed (" status "). ")]
   [:span (or detail "no detail")]])

(defn panel
  "Pure render of the Timeline panel from a parsed response map. Extracted
   so the unit test can render it without mounting React."
  [{:keys [error response loading? days]}]
  [:div
   (when error (error-banner error))
   (when loading? [:div.banner.banner-info "Loading timeline..."])
   (when response
     (let [{:keys [snapshots summary]} response
           stale? (boolean loading?)]
       [:div {:class (when stale? "is-stale")
              :aria-busy (when stale? "true")}
        (totals-strip {:summary summary :days (or (:days response) days)})
        [:div.timeline-grid
         (operations-card summary)
         (engines-card summary)]
        (daily-table summary)
        (transitions-card summary)
        (snapshots-table (or snapshots []))]))])

;; ----- re-frame plumbing --------------------------------------------------

(def ^:private default-days 30)

(rf/reg-event-fx
 :timeline/fetch
 (fn [{:keys [db]} [_ table-ref days]]
   (let [days (or days default-days)]
     {:db (assoc db :timeline/state {:loading? true :table-ref table-ref :days days})
      :fetch-timeline {:table-ref  table-ref
                       :days       days
                       :on-success [:timeline/loaded]
                       :on-error   [:timeline/failed]}})))

(rf/reg-event-db
 :timeline/loaded
 (fn [db [_ response]]
   (update db :timeline/state assoc :loading? false :response response :error nil)))

(rf/reg-event-db
 :timeline/failed
 (fn [db [_ err]]
   (update db :timeline/state assoc :loading? false :error err)))

(rf/reg-sub
 :timeline/state
 (fn [db _] (get db :timeline/state)))

(defn live-panel
  "Re-frame-bound mount point. Subscribes to the timeline state set by
   the `:timeline/fetch` event."
  []
  (let [state @(rf/subscribe [:timeline/state])]
    [panel state]))
