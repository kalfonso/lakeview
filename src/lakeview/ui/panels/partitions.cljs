(ns lakeview.ui.panels.partitions
  "Partitions tab (issue #104 / mockup line 570).

   Renders the partition list returned by /partitions: one row per
   partition with files / records / size / relative-size bar, the
   section header summarises `N of M partitions`, and two controls
   (`limit` input + `search` input) re-trigger the fetch when the
   operator narrows or expands the view.

   The endpoint is moderately expensive (it walks every data file via
   the catalog adapter), so the panel coalesces in-flight requests
   and debounces the search input."
  (:require [lakeview.ui.api :as api]
            [lakeview.ui.dom :as dom]
            [lakeview.ui.format :as fmt]
            [lakeview.ui.target :as target]))

(defonce ^:private state
  (atom {:limit 10 :search "" :in-flight false}))

(defonce ^:private debounce-timer (atom nil))

(defn- partition-row-html [{:keys [partition files bytes records]} max-bytes]
  (let [b      (or bytes 0)
        denom  (if (and max-bytes (pos? max-bytes)) max-bytes 1)
        pct    (js/Math.round (* (/ b denom) 100))]
    (str "<tr>"
           "<td class=\"mono\">"
             (dom/escape-html (if (seq (str partition)) (str partition) "(unpartitioned)"))
           "</td>"
           "<td class=\"num\">" (fmt/fmt-num (or files 0)) "</td>"
           "<td class=\"num\">" (fmt/fmt-num (or records 0)) "</td>"
           "<td class=\"num\">" (fmt/fmt-bytes b) "</td>"
           "<td><div class=\"partition-bar-wrap\">"
             "<div class=\"partition-bar\" style=\"width:" pct "%\"></div>"
           "</div></td>"
         "</tr>")))

(defn render [view]
  (let [rows           (or (:partitions view) [])
        total          (or (:partition-count view) 0)
        filtered       (or (:filtered-count view) (count rows))
        search         (:search view)
        max-bytes      (reduce (fn [m r] (max m (or (:bytes r) 0))) 0 rows)
        empty-el       (dom/$ "partitions-empty")
        head           (dom/$ "partitions-head")]
    (dom/set-text!
     head
     (cond
       (zero? total)        "0 partitions"
       (= filtered total)   (str (count rows) " of " (fmt/fmt-num total)
                                 " partition" (if (= 1 total) "" "s"))
       :else                (str (count rows) " of " (fmt/fmt-num filtered)
                                 " match" (if (= 1 filtered) "" "es")
                                 " - " (fmt/fmt-num total) " total"
                                 (when (seq search)
                                   (str " - filter \"" search "\"")))))
    (if (zero? (count rows))
      (do (dom/set-display! empty-el "")
          (dom/set-html! (dom/$ "partitions-rows") ""))
      (do (dom/set-display! empty-el "none")
          (dom/set-html!
           (dom/$ "partitions-rows")
           (apply str (map #(partition-row-html % max-bytes) rows)))))))

(defn- current-controls []
  (let [limit-el  (dom/$ "partitions-limit")
        search-el (dom/$ "partitions-search")
        raw-lim   (when limit-el (.-value limit-el))
        n         (js/parseInt (or raw-lim "") 10)
        limit     (if (or (js/isNaN n) (<= n 0)) 10 n)
        search    (when search-el (.. search-el -value (trim)))]
    {:limit limit :search (or search "")}))

(defn load!
  "Fetch /partitions with the current controls and render. Coalesces
   concurrent fetches via the `:in-flight` flag so a fast key-repeat
   in the search box does not stack pending requests."
  []
  (when-not (:in-flight @state)
    (let [{:keys [limit search]} (current-controls)
          t (target/snapshot)]
      (swap! state assoc :in-flight true :limit limit :search search)
      (-> (api/fetch-json (api/partitions-url t limit search))
          (.then (fn [{:keys [ok? body]}]
                   (when ok? (render body))
                   (swap! state assoc :in-flight false)))
          (.then (fn [_] nil)
                 (fn [_] (swap! state assoc :in-flight false)))))))

(defn- debounced-load! []
  (when-let [t @debounce-timer]
    (js/clearTimeout t))
  (reset! debounce-timer (js/setTimeout load! 200)))

(defn- maybe-load-from-hash! []
  (let [h (.. js/window -location -hash)]
    (when (and h (= "#partitions" h))
      (load!))))

(defn invalidate!
  "Reset cached controls when the active table changes so the next
   load! starts from the default view."
  []
  (when-let [s (dom/$ "partitions-search")] (set! (.-value s) ""))
  (when-let [l (dom/$ "partitions-limit")]  (set! (.-value l) "10"))
  (swap! state assoc :limit 10 :search ""))

(defn wire!
  "Bind tab-activation + control changes. Tab click and `#partitions`
   hash both trigger the initial fetch; the limit input fires on
   change; the search input is debounced so each keystroke does not
   round-trip."
  []
  (when-let [tab (.querySelector js/document ".tab[data-tab=\"partitions\"]")]
    (dom/on tab "click" (fn [_] (load!))))
  (when-let [limit-el (dom/$ "partitions-limit")]
    (dom/on limit-el "change" (fn [_] (load!))))
  (when-let [search-el (dom/$ "partitions-search")]
    (dom/on search-el "input" (fn [_] (debounced-load!))))
  (.addEventListener js/window "hashchange"
                     (fn [_] (maybe-load-from-hash!)))
  (maybe-load-from-hash!))
