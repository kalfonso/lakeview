(ns lakeview.ui.sidebar
  "Sidebar catalog tree (issue #87). One-level namespace tree per
   catalog: click a catalog row to expand its namespaces; click a
   namespace to expand its tables; click a table to navigate."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.target :as target]))

;; on-table-click is set by main/init to avoid a cyclic require.
(defonce ^:private on-table-click (atom (fn [_ _ _])))

(defn set-on-table-click!
  [f]
  (reset! on-table-click f))

(defn highlight-tree-table
  "Mark the row whose catalog/namespace/table matches the current
   target as `.active`; remove the class from every other row."
  []
  (let [t (target/snapshot)]
    (doseq [^js el (dom/query-all "#catalog-tree .catalog-tree-table")]
      (let [active? (and (= (.. el -dataset -catalog)   (:catalog t))
                         (= (.. el -dataset -namespace) (:schema  t))
                         (= (.. el -dataset -table)     (:table   t)))]
        (dom/toggle-class! el "active" active?)))))

(defn navigate-to-table!
  [catalog-id namespace-id table-id]
  (target/navigate-to! catalog-id namespace-id table-id)
  (highlight-tree-table)
  ((deref on-table-click) catalog-id namespace-id table-id))

(defn- load-catalog-tree
  [catalog-id]
  (-> (api/fetch-json (api/namespaces-url catalog-id))
      (.then (fn [{:keys [ok? status body]}]
               (if ok?
                 body
                 (throw (js/Error. (str "namespaces " status))))))))

(defn render-table-nodes [parent-el catalog namespace tables]
  (dom/set-html!
   parent-el
   (apply str
          (for [t (or tables [])]
            (str "<div class=\"catalog-tree-row catalog-tree-table\""
                 " data-catalog=\""  (dom/escape-html catalog)   "\""
                 " data-namespace=\""(dom/escape-html namespace) "\""
                 " data-table=\""    (dom/escape-html t)         "\">"
                 "<span class=\"catalog-tree-caret\"></span>"
                 "<span class=\"catalog-tree-label\">" (dom/escape-html t) "</span>"
                 "</div>")))))

(defn render-namespace-nodes [parent-el catalog namespaces]
  (dom/set-html!
   parent-el
   (apply str
          (for [[idx ns] (map-indexed vector (or namespaces []))]
            (str "<div class=\"catalog-tree-row catalog-tree-namespace\""
                 " data-catalog=\""    (dom/escape-html catalog)     "\""
                 " data-namespace=\""  (dom/escape-html (:name ns))  "\""
                 " data-tables=\""
                   (js/encodeURIComponent (js/JSON.stringify (clj->js (or (:tables ns) []))))
                 "\">"
                   "<span class=\"catalog-tree-caret\">+</span>"
                   "<span class=\"catalog-tree-label\">" (dom/escape-html (:name ns)) "</span>"
                 "</div>"
                 "<div class=\"catalog-tree-tables-" idx "\" data-expanded=\"false\"></div>")))))

(defn toggle-catalog-row [^js row]
  (let [catalog (.. row -dataset -catalog)
        ^js next-el (.-nextElementSibling row)
        children? (and next-el
                       (.. next-el -classList)
                       (.contains (.-classList next-el) "catalog-tree-children"))
        caret (.querySelector row ".catalog-tree-caret")]
    (if children?
      (do (.remove next-el)
          (dom/set-text! caret "+"))
      (do
        (dom/set-text! caret "...")
        (-> (load-catalog-tree catalog)
            (.then (fn [view]
                     (dom/set-text! caret "-")
                     (let [container (.createElement js/document "div")]
                       (set! (.-className container) "catalog-tree-children")
                       (.insertBefore (.-parentNode row) container (.-nextSibling row))
                       (render-namespace-nodes container catalog (:namespaces view))
                       (highlight-tree-table))))
            (.catch (fn [_] (dom/set-text! caret "+"))))))))

(defn toggle-namespace-row [^js row]
  (let [catalog   (.. row -dataset -catalog)
        namespace (.. row -dataset -namespace)
        tables    (-> (or (.. row -dataset -tables) "%5B%5D")
                      js/decodeURIComponent
                      js/JSON.parse
                      (js->clj))
        ^js next-el (.-nextElementSibling row)
        caret   (.querySelector row ".catalog-tree-caret")]
    (when next-el
      (let [expanded? (= (.. next-el -dataset -expanded) "true")]
        (if expanded?
          (do (dom/set-html! next-el "")
              (set! (.. next-el -dataset -expanded) "false")
              (dom/set-text! caret "+"))
          (do (render-table-nodes next-el catalog namespace tables)
              (set! (.. next-el -dataset -expanded) "true")
              (dom/set-text! caret "-")
              (highlight-tree-table)))))))

(defn wire!
  "Single click delegate on `#catalog-tree` that dispatches the
   right handler based on which kind of row the user hit."
  []
  (dom/on (dom/$ "catalog-tree") "click"
          (fn [ev]
            (let [target-el (.-target ev)
                  ^js table-row (.closest target-el ".catalog-tree-table")]
              (cond
                table-row
                (navigate-to-table! (.. table-row -dataset -catalog)
                                    (.. table-row -dataset -namespace)
                                    (.. table-row -dataset -table))

                :else
                (let [ns-row (.closest target-el ".catalog-tree-namespace")]
                  (if ns-row
                    (toggle-namespace-row ns-row)
                    (when-let [cat-row (.closest target-el ".catalog-tree-catalog")]
                      (toggle-catalog-row cat-row)))))))))
