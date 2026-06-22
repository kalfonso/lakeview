(ns lakeview.ui.panels.snapshots
  "Snapshots tab (issue #86 / #88). Renders one row per snapshot and
   surfaces the Iceberg summary map for the selected row in the
   stat-card below."
  (:require [clojure.string :as str]
            [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defonce ^:private snapshots-state (atom []))

(defn pick-summary
  "Pull a value from the Iceberg snapshot summary map by key. The
   API returns Clojure keywords with hyphens; preserve the legacy
   underscore fallback so the renderer survives an encoding change."
  [summary k]
  (cond
    (nil? summary) nil
    (some? (get summary (keyword k))) (get summary (keyword k))
    :else (get summary (keyword (str/replace k "-" "_")))))

(defn snapshot-row-html [s idx]
  (let [current? (or (get s :current?) (get s :current))
        id-cell-color (if current? "color:#93c5fd" "")
        badge (if current?
                " <span class=\"badge badge-green\" style=\"font-size:10px;padding:1px 5px\">current</span>"
                "")
        op (dom/escape-html (or (:operation s) "-"))
        ;; Missing keys mean "zero of that thing happened in this commit"
        ;; (e.g. an append has no deleted-data-files entry). Show 0
        ;; instead of "-" so the rows line up with the mockup.
        added   (or (pick-summary (:summary s) "added-data-files")   0)
        deleted (or (pick-summary (:summary s) "deleted-data-files") 0)
        records (or (pick-summary (:summary s) "added-records")      0)]
    (str "<tr class=\"snapshot-row\" data-idx=\"" idx "\">"
           "<td class=\"mono\" style=\"" id-cell-color "\">"
             ;; #86: render the full-precision snapshot id; stringify
             ;; defensively so a numeric type does not lose digits.
             (dom/escape-html (str (:snapshot-id s)))
             badge
           "</td>"
           "<td><span class=\"snapshot-row-op\">"
             "<span class=\"op-dot " (fmt/op-class (:operation s)) "\"></span>"
             op
           "</span></td>"
           "<td class=\"num\">" (fmt/fmt-num (js/Number added)) "</td>"
           "<td class=\"num\">" (fmt/fmt-num (js/Number deleted)) "</td>"
           "<td class=\"num\">" (fmt/fmt-num (js/Number records)) "</td>"
           "<td class=\"mono\">" (dom/escape-html (fmt/fmt-ts (:committed-at-ms s))) "</td>"
           "<td class=\"mono\">"
             (if (nil? (:parent-id s)) "-" (dom/escape-html (str (:parent-id s))))
           "</td>"
         "</tr>")))

(defn render-snapshots [view]
  (let [snapshots (or (:snapshots view) [])
        cur (:current-snapshot-id view)
        head (dom/$ "snapshots-head")]
    (reset! snapshots-state snapshots)
    (dom/set-text!
     head
     (str (count snapshots)
          " snapshot" (if (= (count snapshots) 1) "" "s")
          (when (some? cur) (str " - current: " cur))))
    (dom/set-html!
     (dom/$ "snapshots-rows")
     (apply str (map-indexed (fn [i s] (snapshot-row-html s i)) snapshots)))))

(defn render-snapshot-detail [s]
  (let [title (dom/$ "snapshot-detail-title")
        body  (dom/$ "snapshot-detail-body")
        entries (vec (:summary s))]
    (dom/set-text! title (str "snapshot " (:snapshot-id s) " - " (or (:operation s) "")))
    (if (zero? (count entries))
      (dom/set-html! body "<span style=\"color:#9ca3af\">no summary properties</span>")
      (dom/set-html!
       body
       (str "<table style=\"font-size:11px;border-collapse:collapse;width:100%\">"
            (apply str
                   (for [[k v] entries]
                     (str "<tr>"
                            "<td style=\"padding:2px 12px 2px 0;color:#9ca3af;white-space:nowrap\">"
                              (dom/escape-html (str/replace (name k) "_" "-"))
                            "</td>"
                            "<td style=\"padding:2px 0;color:#d4d4d8\">"
                              (dom/escape-html (str v))
                            "</td>"
                          "</tr>")))
            "</table>")))))

(defn load! []
  (-> (api/fetch-json (api/snapshots-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render-snapshots body))))))

(defn wire!
  "Click handler that highlights a snapshot row and populates the
   detail card. Uses event delegation on the tbody so the handler
   survives every re-render."
  []
  (dom/on (dom/$ "snapshots-rows") "click"
          (fn [ev]
            (let [^js tr (.closest (.-target ev) "tr.snapshot-row")]
              (when tr
                (let [idx (js/parseInt (.. tr -dataset -idx) 10)
                      snapshots @snapshots-state]
                  (when (and (not (js/isNaN idx)) (get snapshots idx))
                    (doseq [r (or (.querySelectorAll js/document
                                                     "#snapshots-rows .snapshot-row.selected")
                                  [])]
                      (.remove (.-classList r) "selected"))
                    (.add (.-classList tr) "selected")
                    (render-snapshot-detail (get snapshots idx)))))))))
