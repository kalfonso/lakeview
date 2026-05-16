(ns lakeview.ui.panels.evolution
  "Schema evolution tab (issue #97 / mockup line 558).

   Fetches `/schema/history` and renders one row per add / drop /
   rename / type-change ordered newest-schema-first. Each row pairs a
   schema-version label and committed-at timestamp with the change
   kind, the affected field name (`old -> new` for renames) and a
   detail blurb (iceberg type, or `from -> to` for type changes)."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defn- kind-class [k]
  (case k
    "add"    "diff-kind-add"
    "drop"   "diff-kind-drop"
    "rename" "diff-kind-rename"
    "type"   "diff-kind-type"
    "diff-kind-add"))

(defn- kind-label [k]
  (case k
    "add"    "+ added"
    "drop"   "- dropped"
    "rename" "~ renamed"
    "type"   "= type change"
    k))

(defn- snap-cell-text
  "First column text. `v<id>` for the schema version + the
   yyyy-mm-dd HH:MM portion of the timestamp the schema first
   appeared at (skipping seconds to keep the column narrow). Falls
   back to `pending` when no snapshot has used the schema yet."
  [{:keys [schema-id committed-at-ms]}]
  (str "v" schema-id
       (if committed-at-ms
         (let [full (fmt/fmt-ts committed-at-ms)]
           (str " - "
                (if (>= (count full) 16) (.substring full 0 10) full)))
         " - pending")))

(defn- diff-row-html [row]
  (let [k     (:kind row)
        klass (kind-class k)
        label (kind-label k)]
    (str "<div class=\"diff-row\">"
           "<div class=\"diff-snap\">"   (dom/escape-html (snap-cell-text row)) "</div>"
           "<div class=\"" klass "\">"    (dom/escape-html label) "</div>"
           "<div class=\"diff-field\">"   (dom/escape-html (or (:field row) "")) "</div>"
           "<div class=\"diff-detail\">"  (dom/escape-html (or (:detail row) "")) "</div>"
         "</div>")))

(defn render [view]
  (let [head       (dom/$ "evolution-head")
        totals-el  (dom/$ "evolution-totals")
        host       (dom/$ "evolution-rows")
        empty-el   (dom/$ "evolution-empty")
        changes    (or (:changes view) [])
        totals     (or (:totals view) {})
        schema-n   (or (:schema-count totals) (count (or (:schemas view) [])))
        change-n   (or (:change-count totals) (count changes))]
    (dom/set-text! head
                   (str "Schema evolution - tracked via stable column IDs ("
                        schema-n " schema" (if (= 1 schema-n) "" "s") ")"))
    (dom/set-text! totals-el (str change-n " change" (if (= 1 change-n) "" "s")))
    (if (zero? change-n)
      (do (dom/set-html!    host "")
          (dom/set-display! empty-el ""))
      (do (dom/set-display! empty-el "none")
          (dom/set-html!    host (apply str (map diff-row-html changes)))))))

(defn load! []
  (-> (api/fetch-json (api/schema-history-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render body))))))
