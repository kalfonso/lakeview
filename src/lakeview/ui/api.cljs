(ns lakeview.ui.api
  "Thin fetch wrapper for the LakeView REST API plus the re-frame
   `:fetch-health` effect. Tokens follow #39's dev-stub: read from a
   `?token=` query string on first load and cached in `sessionStorage`
   under `lakeview-token`. Real OIDC is out of slice 1 scope.

   TODO(slice-2 OIDC): replace this dev-stub end-to-end. Tracking
   in issue #46 (audit Medium item, PR #45). Until then,
   sessionStorage means the token clears on tab close, which is the
   right default for a dev stub even if the lifecycle is short."
  (:require [re-frame.core :as rf]))

(def ^:private token-key "lakeview-token")

(defn- query-param [pname]
  (when (exists? js/URLSearchParams)
    (.get (js/URLSearchParams. (.. js/window -location -search)) pname)))

(defn dev-token
  "Return the dev bearer token, preferring `?token=` then sessionStorage.
   Caches the URL-supplied value in sessionStorage so navigations within
   the same tab keep it; closing the tab discards it."
  []
  (let [from-query (some-> (query-param "token") not-empty)]
    (when from-query (.setItem js/sessionStorage token-key from-query))
    (or from-query
        (some-> js/sessionStorage (.getItem token-key) not-empty))))

(defn health-url
  [{:keys [catalog-id schema table]}]
  (str "/api/v1/catalogs/" (js/encodeURIComponent catalog-id)
       "/tables/"
       (js/encodeURIComponent schema) "."
       (js/encodeURIComponent table)
       "/health"))

(defn- request-headers []
  (let [h #js {"Accept" "application/json"}]
    (when-let [t (dev-token)]
      (aset h "Authorization" (str "Bearer " t)))
    h))

(defn- handle-response [resp body on-success on-error]
  (if (.-ok resp)
    (rf/dispatch (conj on-success (js->clj body :keywordize-keys true)))
    (rf/dispatch (conj on-error
                       {:status (.-status resp)
                        :detail (or (and body (aget body "detail"))
                                    (and body (aget body "title"))
                                    "fetch failed")}))))

(defn fetch-health!
  "Issue GET /health and dispatch `on-success`/`on-error` re-frame events
   with the parsed body. Errors carry `:status` and `:detail` so the UI
   can render an RFC7807 message verbatim."
  [{:keys [table-ref on-success on-error]}]
  (-> (js/fetch (health-url table-ref) #js {:headers (request-headers)})
      (.then (fn [^js resp]
               (.then (.json resp)
                      (fn [body] (handle-response resp body on-success on-error))
                      (fn [_]    (handle-response resp nil  on-success on-error)))))
      (.catch (fn [err]
                (rf/dispatch (conj on-error
                                   {:status 0
                                    :detail (or (some-> err .-message) "network error")}))))))

(rf/reg-fx :fetch-health fetch-health!)
