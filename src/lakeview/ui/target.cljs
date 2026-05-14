(ns lakeview.ui.target
  "URL-derived navigation target (catalog/schema/table/token) plus
   the helpers that keep the URL and the in-memory state in sync.")

(def ^:private token-key "lakeview-token")

(defn query-param
  "Read a single query-string parameter, returning `fallback` when
   the parameter is absent or blank."
  ([pname] (query-param pname nil))
  ([pname fallback]
   (let [v (when (and (exists? js/URLSearchParams) (exists? js/window))
             (.get (js/URLSearchParams. (.. js/window -location -search)) pname))]
     (if (and v (seq (.trim v)))
       v
       fallback))))

(defn- read-token []
  ;; `?token=` wins over sessionStorage so a copy/paste URL with a
  ;; new token swaps the bearer. The URL value is cached in
  ;; sessionStorage so navigations within the same tab keep it;
  ;; closing the tab discards it. Mirrors the legacy inline JS.
  (let [from-query (some-> (query-param "token") not-empty)]
    (when from-query
      (.setItem js/sessionStorage token-key from-query))
    (or from-query
        (some-> js/sessionStorage (.getItem token-key) not-empty))))

(defonce ^:private target
  (atom nil))

(defn init!
  "Build the target atom from the current URL. Defaults match the
   docker-compose fixture (`iceberg-rest` / `demo` / `customers`)."
  []
  (reset! target
          {:catalog (query-param "catalog" "iceberg-rest")
           :schema  (query-param "schema"  "demo")
           :table   (query-param "table"   "customers")
           :token   (read-token)})
  @target)

(defn snapshot
  "Current target map (catalog/schema/table/token)."
  []
  (or @target (init!)))

(defn catalog [] (:catalog (snapshot)))
(defn schema  [] (:schema  (snapshot)))
(defn table   [] (:table   (snapshot)))
(defn token   [] (:token   (snapshot)))

(defn navigate-to!
  "Switch the target to a new table. Replaces (does not push) the
   browser history entry and writes the result back into the atom so
   subsequent fetches use the new identifiers."
  [catalog-id namespace-id table-id]
  (swap! target assoc
         :catalog catalog-id
         :schema  namespace-id
         :table   table-id)
  (let [params (js/URLSearchParams. (.. js/window -location -search))]
    (.set params "catalog" catalog-id)
    (.set params "schema"  namespace-id)
    (.set params "table"   table-id)
    (.replaceState js/history nil ""
                   (str "?" (.toString params)
                        (.. js/window -location -hash)))))

(def ^:private default-refresh-ms 30000)
(def ^:private min-refresh-ms 5000)

(defn refresh-interval-ms
  "Resolve the auto-refresh interval. `?refresh=N` (seconds) overrides
   the 30 s default; the value is clamped up to a 5 s floor so the
   browser does not peg the API."
  []
  (let [param (query-param "refresh")]
    (cond
      (nil? param) default-refresh-ms
      :else        (let [n (js/parseInt param 10)]
                     (if (js/isNaN n)
                       default-refresh-ms
                       (max (* n 1000) min-refresh-ms))))))
