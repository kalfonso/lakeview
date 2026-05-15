(ns lakeview.ui.tabs
  "Tab strip + URL-hash persistence. The active tab survives a page
   refresh via `location.hash`; users can also deep-link to a tab
   (e.g. /?catalog=...#storage)."
  (:require [lakeview.ui.dom :as dom]))

(defn activate-tab
  "Activate `name` if such a tab/panel exists. Returns true when the
   activation actually happened so the caller can decide whether to
   persist the selection."
  [name]
  (let [tab   (.querySelector js/document (str ".tab[data-tab=\"" name "\"]"))
        panel (dom/$ (str "tab-" name))]
    (if (and tab panel)
      (do (doseq [t (dom/query-all ".tab")]   (dom/remove-class! t "active"))
          (doseq [p (dom/query-all ".panel")] (dom/remove-class! p "active"))
          (dom/add-class! tab "active")
          (dom/add-class! panel "active")
          true)
      false)))

(defn- read-hash []
  (let [h (or (.. js/window -location -hash) "")]
    (if (and (string? h) (pos? (.-length h)))
      (.substring h 1)
      "")))

(defn wire!
  "Bind tab clicks + hashchange + initial restoration."
  []
  (doseq [^js t (dom/query-all ".tab")]
    (dom/on t "click"
            (fn [_]
              (let [name (.. t -dataset -tab)]
                (when (activate-tab name)
                  ;; replaceState (not `=`) so we do not push a new
                  ;; history entry per click.
                  (.replaceState js/history nil "" (str "#" name)))))))
  (let [from-hash (read-hash)]
    (when (seq from-hash) (activate-tab from-hash)))
  (.addEventListener js/window "hashchange"
                     (fn [_]
                       (let [from-hash (read-hash)]
                         (when (seq from-hash) (activate-tab from-hash))))))
