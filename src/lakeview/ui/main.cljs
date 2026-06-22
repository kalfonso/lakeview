(ns lakeview.ui.main
  "Orchestrator for the LakeView UI. Wires every panel to its DOM
   subtree, drives the initial fetch, schedules the periodic refresh,
   and gates the refresh on document visibility (#69)."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.panels.evolution :as evolution]
            [lakeview.ui.panels.health :as health]
            [lakeview.ui.panels.info :as info]
            [lakeview.ui.panels.partitions :as partitions]
            [lakeview.ui.panels.schema :as schema]
            [lakeview.ui.panels.snapshots :as snapshots]
            [lakeview.ui.panels.statistics :as statistics]
            [lakeview.ui.panels.storage :as storage]
            [lakeview.ui.panels.trend :as trend]
            [lakeview.ui.sidebar :as sidebar]
            [lakeview.ui.tabs :as tabs]
            [lakeview.ui.target :as target]))

(defonce ^:private in-flight (atom false))

(defn- load!
  "Single tick of the data refresh. Pulls /health (drives the page
   header + score card), then fires sparkline / storage / schema /
   snapshots fetches on the same tick. Duplicate ticks are coalesced
   via the `in-flight` flag."
  []
  (when-not @in-flight
    (reset! in-flight true)
    (let [url (api/health-url (target/snapshot))]
      (dom/set-text! (dom/$ "endpoint-meta") (str "GET " url))
      (-> (api/fetch-json url)
          (.then (fn [{:keys [ok? status body raw error]}]
                   (cond
                     error
                     (health/show-banner (str "network error: " error) "error")

                     (not ok?)
                     (let [err (when (and body (map? body)) body)
                           title  (or (:title err) (str status))
                           detail (:detail err)]
                       (health/show-banner
                        (str "error: " title (when detail (str " - " detail)))
                        "error"))

                     :else
                     (do
                       (health/mark-refreshed!)
                       (health/show-banner "" nil)
                       (health/render body)
                       ;; Side fetches: distinct endpoints, each handles
                       ;; its own errors silently so a stalled side call
                       ;; cannot block /health.
                       (trend/load!)
                       (storage/load!)
                       (schema/load!)
                       (evolution/load!)
                       (snapshots/load!)
                       (partitions/load!)))))
          (.then (fn [_] (reset! in-flight false))
                 (fn [_] (reset! in-flight false)))))))

(defn- tick! []
  ;; Visibility-gated polling (#69). Hidden tabs do not poll.
  (when-not (.-hidden js/document)
    (load!)))

(defn ^:export init
  "Entry point referenced by shadow-cljs.edn's :init-fn. Builds the
   navigation target from the URL, wires every interactive element,
   triggers the first load, and schedules the auto-refresh."
  []
  (target/init!)
  (tabs/wire!)
  (schema/wire!)
  (snapshots/wire!)
  (info/wire-activation!)
  (partitions/wire!)
  (statistics/wire-activation!)
  ;; Sidebar table clicks need to re-fire the data loaders against
  ;; the new target. We pass the load fn in here to avoid a cyclic
  ;; dependency between sidebar and main.
  (sidebar/set-on-table-click! (fn [_ _ _]
                                  ;; New table picked: invalidate lazy-loaded
                                  ;; tab caches so the next activation re-fetches.
                                  (info/invalidate!)
                                  (partitions/invalidate!)
                                  (statistics/invalidate!)
                                  (load!)))
  (sidebar/wire!)
  (sidebar/highlight-tree-table)
  (dom/on (dom/$ "btn-sync") "click" (fn [_] (load!)))
  ;; 1 s ticker keeps the "refreshed Ns ago" label counting up
  ;; between scheduler ticks; cheap (textContent only).
  (js/setInterval health/render-refreshed-indicator 1000)
  (js/setInterval tick! (target/refresh-interval-ms))
  (load!))
