(ns lakeview.api
  "Reitit-ring router for the slice 1 REST surface.

   v1 surface:
     GET /healthz
     GET /api/v1/catalogs
     GET /api/v1/catalogs/{cid}/tables/{schema}.{table}/health
     GET /api/v1/catalogs/{cid}/tables/{schema}.{table}/timeline?days=30
     GET /                     -- static landing page (the Health UI)
     GET /assets/*             -- static assets (JS/CSS for the UI)

   The bearer-token middleware is the slice 1 stub: it accepts a single
   dev token configured under `:auth :dev-token`. Real OIDC + role
   enforcement lands per `docs/API.md` §1.3 in a follow-up."
  (:require [clojure.java.io :as io]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [reitit.ring :as ring]
            [lakeview.json :as ljson]
            [lakeview.persistence :as p]
            [lakeview.timeline :as timeline]))

(defn- problem
  "Build an `application/problem+json` body per `docs/API.md` §1.6."
  [{:keys [type title status detail instance]}]
  {:status status
   :headers {"Content-Type" "application/problem+json"}
   :body (ljson/write
          (cond-> {:type (or type
                             (str "https://lakeview.factorhouse.io/errors/"
                                  (case status
                                    400 "validation-failed"
                                    401 "unauthenticated"
                                    403 "forbidden"
                                    404 "not-found"
                                    "internal")))
                   :title  title
                   :status status}
            detail   (assoc :detail detail)
            instance (assoc :instance instance)))})

(defn- json-response
  ([body] (json-response 200 body))
  ([status body]
   {:status status
    :headers {"Content-Type" "application/json; charset=utf-8"}
    :body (ljson/write body)}))

(defn- constant-time-equals?
  "Length-checked constant-time byte compare via `MessageDigest/isEqual`.
   Avoids the early-exit timing leak of `=`/`not=` on String values."
  [^String a ^String b]
  (and (some? a) (some? b)
       (= (.length a) (.length b))
       (java.security.MessageDigest/isEqual
        (.getBytes a "UTF-8")
        (.getBytes b "UTF-8"))))

(defn wrap-bearer-token
  "Slice-1 bearer-token gate. Reads the configured dev token from
   `(:dev-token auth-cfg)`. If it is nil, no token check is enforced --
   useful for unit tests against the router."
  [handler {:keys [dev-token]}]
  (fn [req]
    (let [authz (get-in req [:headers "authorization"])]
      (cond
        (nil? dev-token)
        (handler req)

        (or (nil? authz)
            (not (.startsWith ^String authz "Bearer ")))
        (problem {:status 401
                  :title  "Missing bearer token"
                  :detail "Authorization header missing or malformed."})

        (not (constant-time-equals? (subs authz 7) dev-token))
        (problem {:status 401 :title "Invalid bearer token"})

        :else (handler req)))))

(defn- find-catalog
  "Look up a catalog by its `name` -- the `{catalog-id}` URL segment in
   API.md §1.7 maps to `catalogs.name` (operator-chosen, constrained to
   `[A-Za-z0-9_-]+`)."
  [ds catalog-name]
  (jdbc/execute-one!
   ds
   ["SELECT id, name, type, config FROM catalogs
       WHERE name = ? AND deleted_at IS NULL" catalog-name]
   {:builder-fn rs/as-unqualified-kebab-maps}))

(defn- ->table-ref
  "Compose the canonical table_ref string used in `tables.table_ref`."
  [{:keys [catalog schema table]}]
  (str catalog "." schema "." table))

(defn- list-catalogs-handler [{::keys [datasource]}]
  (fn [_req]
    (let [rows (jdbc/execute!
                datasource
                ["SELECT name AS id, name, type
                    FROM catalogs WHERE deleted_at IS NULL
                   ORDER BY name"]
                {:builder-fn rs/as-unqualified-kebab-maps})]
      (json-response {:items rows
                      :next-cursor nil
                      :limit (count rows)}))))

(defn- split-schema-table
  "Per `docs/API.md` §1.7 the URL segment `{schema}.{table}` is joined
   by a literal `.`. A schema or table name containing a `.` is
   rejected and the caller is expected to use the (yet-to-ship) explicit
   `?schema=&table=` form. Reitit cannot split a segment on `.` into two
   path params, so we pull the segment as a single `:table-ident` and
   split here.

   Returns [schema table] on success, nil on a malformed segment."
  [^String table-ident]
  (when table-ident
    (let [parts (.split table-ident "\\.")]
      (when (= 2 (alength parts))
        [(aget parts 0) (aget parts 1)]))))

(defn- health-handler [{::keys [datasource]}]
  (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
    (let [cat        (find-catalog datasource catalog-id)
          [schema table] (split-schema-table table-ident)]
      (cond
        (or (nil? schema) (nil? table))
        (problem {:status 400 :title "Invalid table identifier"
                  :detail (str "Expected `schema.table`, got `" table-ident
                               "`. Schemas or tables whose names contain "
                               "`.` are not yet supported in the path "
                               "form; use ?schema=&table= instead.")
                  :instance (:uri req)})

        (nil? cat)
        (problem {:status 404 :title "Catalog not found"
                  :detail (str "Catalog '" catalog-id "' is not registered.")
                  :instance (:uri req)})

        :else
        (let [tref {:catalog (:name cat) :schema schema :table table}
              row  (p/read-latest-health datasource {:table-ref tref})]
          (if row
            (json-response row)
            (problem {:status 404 :title "Table not found"
                      :detail (str "No health metrics recorded for "
                                   (->table-ref tref) ".")
                      :instance (:uri req)})))))))

(def ^:private default-timeline-days 30)
(def ^:private max-timeline-days 365)

(defn- parse-days
  "Coerce the `days` query string param to an int in [1, 365]. Returns
   `:invalid` for non-integer or out-of-range values, `nil` for an
   absent param (caller substitutes the default)."
  [s]
  (cond
    (nil? s) nil
    (and (string? s) (.isBlank ^String s)) nil
    :else
    (let [n (try (Long/parseLong (str s))
                 (catch Exception _ nil))]
      (if (and n (<= 1 n max-timeline-days))
        (int n)
        :invalid))))

(defn- query-param
  "Pluck a single named query-string param without depending on a
   wrap-params middleware. Reitit's bare router does not parse the
   query string for us; this function returns nil when the param is
   absent or empty."
  [^String qs ^String k]
  (when (and qs (not (.isEmpty qs)))
    (let [needle (str k "=")]
      (some (fn [^String pair]
              (when (.startsWith pair needle)
                (subs pair (.length needle))))
            (.split qs "&")))))

(defn- timeline-handler [{::keys [datasource]}]
  (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
    (let [cat        (find-catalog datasource catalog-id)
          [schema table] (split-schema-table table-ident)
          parsed     (parse-days (query-param (:query-string req) "days"))
          days       (or parsed default-timeline-days)]
      (cond
        (or (nil? schema) (nil? table))
        (problem {:status 400 :title "Invalid table identifier"
                  :detail (str "Expected `schema.table`, got `" table-ident
                               "`. Schemas or tables whose names contain "
                               "`.` are not yet supported in the path "
                               "form; use ?schema=&table= instead.")
                  :instance (:uri req)})

        (= :invalid parsed)
        (problem {:status 400 :title "Invalid `days` parameter"
                  :detail (str "Expected an integer in [1, "
                               max-timeline-days "].")
                  :instance (:uri req)})

        (nil? cat)
        (problem {:status 404 :title "Catalog not found"
                  :detail (str "Catalog '" catalog-id "' is not registered.")
                  :instance (:uri req)})

        :else
        (let [tref {:catalog (:name cat) :schema schema :table table}
              rows (p/read-recent-snapshots
                    datasource
                    {:table-ref tref :days days})]
          (if (nil? rows)
            (problem {:status 404 :title "Table not found"
                      :detail (str "Table " (->table-ref tref)
                                   " is not registered.")
                      :instance (:uri req)})
            (json-response
             {:table-ref tref
              :days      days
              :snapshots rows
              :summary   (timeline/analyze rows)})))))))

(defn- healthz-handler [_deps]
  (fn [_req] (json-response {:status "ok"})))

(defn- index-handler
  "Serve the static slice-1 Health UI page. Located at the conventional
   `resources/public/index.html`."
  [_deps]
  (let [body (slurp (io/resource "public/index.html"))]
    (fn [_req]
      {:status 200
       :headers {"Content-Type" "text/html; charset=utf-8"}
       :body body})))

(defn router
  "Build the reitit-ring router.

   Bearer-token middleware is applied to the entire `/api/v1` subtree so
   that the catalog list (which leaks registered catalog names) is gated
   by the same auth check as the per-table health endpoint. `/healthz`
   and the static UI sit outside the gate by design."
  [{:keys [datasource auth] :as deps}]
  (ring/router
   [["/healthz" {:get (healthz-handler deps)}]
    ["/" {:get (index-handler deps)}]
    ["/api/v1" {:middleware [[wrap-bearer-token auth]]}
     ["/catalogs" {:get (list-catalogs-handler {::datasource datasource})}]
     ;; Reitit does not support multi-param segments separated by a
     ;; literal `.` (it would treat `:schema.:table` as a single param
     ;; named "schema.table"). Per docs/API.md §1.7 the wire form is
     ;; `{schema}.{table}` joined by a dot, so we capture the whole
     ;; segment as `:table-ident` and split it inside the handler.
     ["/catalogs/:catalog-id/tables/:table-ident/health"
      {:get (health-handler {::datasource datasource})}]
     ["/catalogs/:catalog-id/tables/:table-ident/timeline"
      {:get (timeline-handler {::datasource datasource})}]]]
   {}))

(defn handler
  "Top-level handler: router + 404 default for unmatched routes + a
   classpath-asset path for `/assets/*`."
  [deps]
  (ring/ring-handler
   (router deps)
   (ring/routes
    (ring/create-resource-handler {:path "/assets" :root "public/assets"})
    (ring/create-default-handler
     {:not-found (fn [req]
                   (problem {:status 404 :title "Not found"
                             :instance (:uri req)}))}))))
