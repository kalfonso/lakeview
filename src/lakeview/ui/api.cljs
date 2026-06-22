(ns lakeview.ui.api
  "Thin fetch wrapper for the LakeView REST API. Builds URLs for the
   per-table endpoints and threads the dev bearer token into every
   request.

   The token follows #39's dev stub: read from `?token=` on first load,
   cached in `sessionStorage` under `lakeview-token`. Real OIDC is
   still out of scope (tracked in issue #46)."
  (:require [lakeview.ui.target :as target]))

(defn- table-base
  "Common prefix for every per-table endpoint."
  [{:keys [catalog schema table]}]
  (str "/api/v1/catalogs/" (js/encodeURIComponent catalog)
       "/tables/"
       (js/encodeURIComponent schema) "."
       (js/encodeURIComponent table)))

(defn health-url    [t] (str (table-base t) "/health"))
(defn trend-url     [t] (str (table-base t) "/trend?days=30"))
(defn storage-url   [t] (str (table-base t) "/storage?top-partitions=20"))
(defn schema-url    [t] (str (table-base t) "/schema"))
(defn schema-full-url [t] (str (table-base t) "/schema/full"))
(defn schema-history-url [t] (str (table-base t) "/schema/history"))
(defn snapshots-url [t] (str (table-base t) "/snapshots"))
(defn info-url        [t] (str (table-base t) "/info"))
(defn statistics-url  [t] (str (table-base t) "/statistics"))

(defn partitions-url
  "Build the /partitions URL. `limit` is the row cap; `search` is an
   optional substring filter on the partition key. Both flow into the
   server query so the wire payload is already trimmed for render."
  ([t] (partitions-url t 10 nil))
  ([t limit search]
   (let [base   (str (table-base t) "/partitions?limit="
                     (js/encodeURIComponent (str (or limit 10))))]
     (if (and search (pos? (.-length (str search))))
       (str base "&search=" (js/encodeURIComponent search))
       base))))

(defn namespaces-url [catalog-id]
  (str "/api/v1/catalogs/" (js/encodeURIComponent catalog-id) "/namespaces"))

(defn- request-headers []
  (let [h #js {"Accept" "application/json"}]
    (when-let [t (target/token)]
      (aset h "Authorization" (str "Bearer " t)))
    h))

(defn fetch-json
  "Issue GET `url` and return a Promise resolving to
   `{:ok? bool :status int :body parsed-json}`. The body is parsed
   with `js->clj :keywordize-keys true` so callers can work in
   idiomatic Clojure.

   The promise itself never rejects: network failures resolve to
   `{:ok? false :status 0 :body nil :error message}` so panel
   loaders can ignore transient errors with a single conditional."
  [url]
  (-> (js/fetch url #js {:headers (request-headers)})
      (.then (fn [^js resp]
               (-> (.text resp)
                   (.then (fn [text]
                            (let [parsed (when (and text (pos? (.-length text)))
                                           (try (js/JSON.parse text)
                                                (catch :default _ nil)))]
                              {:ok?    (.-ok resp)
                               :status (.-status resp)
                               :body   (when parsed
                                         (js->clj parsed :keywordize-keys true))
                               :raw    text}))))))
      (.catch (fn [err]
                {:ok?    false
                 :status 0
                 :body   nil
                 :error  (or (some-> err .-message) "network error")}))))

(defn fetch-text
  "Like `fetch-json` but returns the raw response body verbatim,
   for endpoints that emit Iceberg-native JSON we want to pretty-print
   client-side without round-tripping through the Clojure data model."
  [url]
  (-> (js/fetch url #js {:headers (request-headers)})
      (.then (fn [^js resp]
               (-> (.text resp)
                   (.then (fn [text]
                            {:ok?    (.-ok resp)
                             :status (.-status resp)
                             :raw    text})))))
      (.catch (fn [err]
                {:ok?    false
                 :status 0
                 :raw    nil
                 :error  (or (some-> err .-message) "network error")}))))
