(ns lakeview.ui.panels.schema
  "Schema tab (issue #81): current-state field list + filter input +
   `View JSON` popup that pretty-prints the full Iceberg-native shape."
  (:require [clojure.string :as str]
            [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.target :as target]))

(defonce ^:private fields-state (atom []))

(defn render-schema-rows [fields]
  (let [filter-el (dom/$ "schema-filter")
        q (some-> filter-el .-value str/lower-case)
        match? (fn [f]
                 (or (-> (or (:name f) "") str/lower-case (.includes q))
                     (-> (or (:type f) "") str/lower-case (.includes q))
                     (-> (or (:doc  f) "") str/lower-case (.includes q))))
        filtered (if (and q (seq q)) (filter match? fields) fields)]
    (dom/set-html!
     (dom/$ "schema-rows")
     (apply str
            (for [f filtered]
              (str "<tr>"
                     "<td class=\"num mono\">"
                       (if (nil? (:id f)) "-" (dom/escape-html (:id f)))
                     "</td>"
                     "<td style=\"color:#e6edf3;font-weight:500\">"
                       (dom/escape-html (or (:name f) "-"))
                     "</td>"
                     "<td><span class=\"type-pill\">"
                       (dom/escape-html (or (:type f) "-"))
                     "</span></td>"
                     "<td>"
                       (if (:required? f)
                         "<span class=\"badge badge-amber\" style=\"font-size:10px\">required</span>"
                         "<span style=\"color:#484f58;font-size:11px\">optional</span>")
                     "</td>"
                     "<td style=\"color:#6e7681\">"
                       (dom/escape-html (or (:doc f) ""))
                     "</td>"
                   "</tr>"))))))

(defn render-schema [view]
  (let [fields (or (:fields view) [])
        n (count fields)]
    (reset! fields-state fields)
    (dom/set-text! (dom/$ "schema-head")
                   (str n " field" (if (= n 1) "" "s")))
    (render-schema-rows fields)))

(defn load! []
  (-> (api/fetch-json (api/schema-url (target/snapshot)))
      (.then (fn [{:keys [ok? body]}]
               (when ok? (render-schema body))))))

(defn close-schema-json-modal []
  (dom/set-display! (dom/$ "schema-json-modal") "none"))

(defn open-schema-json-modal []
  (let [modal (dom/$ "schema-json-modal")
        body  (dom/$ "schema-json-body")]
    (dom/set-text! body "loading...")
    (dom/set-display! modal "flex")
    (-> (api/fetch-text (api/schema-full-url (target/snapshot)))
        (.then (fn [{:keys [ok? status raw error]}]
                 (cond
                   error
                   (dom/set-text! body (str "network error: " error))

                   (not ok?)
                   (dom/set-text! body (str "error " status ": " raw))

                   :else
                   (let [pretty (try
                                  (js/JSON.stringify (js/JSON.parse raw) nil 2)
                                  (catch :default _ raw))]
                     (dom/set-text! body pretty))))))))

(defn wire!
  "Attach the filter input handler, the View-JSON link, the close
   link, and the click-outside-to-close handler on the modal backdrop."
  []
  (dom/on (dom/$ "schema-filter") "input"
          (fn [_] (render-schema-rows @fields-state)))
  (dom/on (dom/$ "schema-view-json") "click"
          (fn [ev]
            (.preventDefault ev)
            (open-schema-json-modal)))
  (dom/on (dom/$ "schema-json-close") "click"
          (fn [ev]
            (.preventDefault ev)
            (close-schema-json-modal)))
  (dom/on (dom/$ "schema-json-modal") "click"
          (fn [ev]
            (when (= (.. ev -target -id) "schema-json-modal")
              (close-schema-json-modal)))))
