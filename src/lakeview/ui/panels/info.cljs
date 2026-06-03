(ns lakeview.ui.panels.info
  "Table info tab (issue #100 / mockup line 713).

   Two cards side by side:
     1. Table metadata -- iceberg-side pointer (uuid, format-version,
        location, current snapshot id, sort order, catalog type).
     2. Orphan files  -- count + total size + per-partition rollup.

   The /info endpoint runs orphan detection on every call, which is
   moderately expensive (it lists the table prefix on object storage
   and walks every snapshot's manifests). The panel deliberately
   loads only on tab activation -- not on every poll tick -- so
   visiting the Health tab does not pay the cost."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defn- badge-html [text klass]
  (str "<span class=\"badge " klass "\" "
       "style=\"font-size:11px;padding:2px 8px\">"
       (dom/escape-html (str text))
       "</span>"))

(defn- format-version-badge [v]
  (if v (badge-html (str "v" v) "badge-blue") "-"))

(defn- catalog-type-badge [t]
  (if (seq t) (badge-html t "badge-gray") "-"))

(defn- render-metadata [m]
  (dom/set-text! (dom/$ "info-uuid")             (or (:uuid m) "-"))
  (dom/set-html! (dom/$ "info-format-version")   (format-version-badge (:format-version m)))
  (dom/set-text! (dom/$ "info-location")         (or (:location m) "-"))
  (dom/set-text! (dom/$ "info-current-snapshot") (or (:current-snapshot-id m) "-"))
  (dom/set-text! (dom/$ "info-sort-order")       (or (:sort-order m) "unsorted"))
  (dom/set-html! (dom/$ "info-catalog-type")     (catalog-type-badge (:catalog-type m))))

(defn- partition-row-html [{:keys [partition files bytes]}]
  (str "<tr>"
         "<td class=\"mono\">" (dom/escape-html (str partition)) "</td>"
         "<td class=\"num\">"  (dom/escape-html (str (or files 0))) "</td>"
         "<td class=\"num\">"  (dom/escape-html (fmt/fmt-bytes (or bytes 0))) "</td>"
       "</tr>"))

(defn- render-orphans [o]
  (let [supported? (boolean (:supported? o))
        total      (or (:total-files o) 0)
        bytes      (or (:total-bytes o) 0)
        cutoff-d   (or (:older-than-days o) 0)
        parts      (or (:partitions o) [])
        notes      (or (:notes o) [])
        empty-el   (dom/$ "info-orphan-empty")
        note-el    (dom/$ "info-orphan-note")
        table-el   (dom/$ "info-orphan-table")]
    (dom/set-text! (dom/$ "info-orphan-foot")
                   (str "cutoff: > " cutoff-d " day"
                        (if (= 1 cutoff-d) "" "s") " old"))
    (dom/set-text! (dom/$ "info-orphan-count")
                   (if supported? (str total) "unavailable"))
    (dom/set-text! (dom/$ "info-orphan-bytes")
                   (if supported? (fmt/fmt-bytes bytes) "-"))
    (cond
      (not supported?)
      (do (dom/set-display! empty-el "none")
          (dom/set-display! table-el "none")
          (dom/set-display! note-el "")
          (dom/set-text!    note-el (or (first notes)
                                        "Orphan detection unavailable for this storage backend.")))

      (zero? total)
      (do (dom/set-display! empty-el "")
          (dom/set-display! table-el "none")
          (dom/set-display! note-el "none"))

      :else
      (do (dom/set-display! empty-el "none")
          (dom/set-display! note-el "none")
          (dom/set-display! table-el "")
          (dom/set-html! (dom/$ "info-orphan-rows")
                         (apply str (map partition-row-html parts)))))))

(defn render [view]
  (render-metadata (or (:metadata view) {}))
  (render-orphans  (or (:orphans  view) {})))

(defonce ^:private last-target (atom nil))

(defn load!
  "Fetch /info and render. Coalesces duplicate fetches against the
   same target so re-activating the tab doesn't re-trigger the
   storage walk on every click."
  []
  (let [t (target/snapshot)]
    (when (not= t @last-target)
      (reset! last-target t)
      (-> (api/fetch-json (api/info-url t))
          (.then (fn [{:keys [ok? body]}]
                   (when ok? (render body))))))))

(defn invalidate!
  "Clear the in-target cache so the next `load!` re-fetches. Called
   when the active table changes -- we do not eagerly hit /info on
   table change since orphan detection is moderately expensive."
  []
  (reset! last-target nil))

(defn- maybe-load-from-hash! []
  (let [h (.. js/window -location -hash)]
    (when (and h (= "#info" h))
      (load!))))

(defn wire-activation!
  "Lazy load: only hit /info the first time the Table-info tab becomes
   active, and on subsequent activations after a table change.
   Subscribes to both `.tab[data-tab=info]` click events and the
   browser hashchange so deep-linking via `#info` fires the fetch
   without needing a click."
  []
  (let [tab (.querySelector js/document ".tab[data-tab=\"info\"]")]
    (when tab
      (dom/on tab "click" (fn [_] (load!)))))
  (.addEventListener js/window "hashchange"
                     (fn [_] (maybe-load-from-hash!)))
  (maybe-load-from-hash!))
