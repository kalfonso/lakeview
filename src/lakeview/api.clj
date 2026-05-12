(ns lakeview.api
  "Reitit-ring router for the slice 1 REST surface.

   v1 surface implemented in this PR:
     GET /healthz
     GET /api/v1/catalogs
     GET /api/v1/catalogs/{cid}/tables/{schema}.{table}/health
     GET /                     -- static landing page (the Health UI)
     GET /assets/*             -- static assets (JS/CSS for the UI)

   The bearer-token middleware is the slice 1 stub: it accepts a single
   dev token configured under `:auth :dev-token`. Real OIDC + role
   enforcement lands per `docs/API.md` §1.3 in a follow-up."
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [reitit.ring :as ring]
            [lakeview.catalog :as catalog]
            [lakeview.catalog.glue :as glue]
            [lakeview.catalog.rest :as rest-catalog]
            [lakeview.json :as ljson]
            [lakeview.persistence :as p]
            [lakeview.timeline :as timeline]
            [lakeview.views :as views])
  (:import (java.io Closeable)))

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

(defn- catalog-config
  "Decode the JSONB `:config` column on a catalog row to a Clojure map.
   Returns `{}` when the column is missing or unparseable. Tests pass
   plain Clojure maps via the stub datasource so we accept either."
  [cat]
  (let [v (:config cat)]
    (cond
      (nil? v)                       {}
      (map? v)                       v
      (instance? org.postgresql.util.PGobject v)
      (try (ljson/read (.getValue ^org.postgresql.util.PGobject v))
           (catch Exception _ {}))
      (string? v) (try (ljson/read v) (catch Exception _ {}))
      :else                          {})))

(defn- engine-catalog-name
  "Resolve the catalog name to use in engine SQL. Bootstrap stores
   `:trino_catalog` in `catalogs.config` for cases where the lakeview
   name and the Trino-side JDBC catalog id differ (see issue #79;
   the docker fixture has `iceberg-rest` as the lakeview name and
   `iceberg` as the Trino catalog). Falls back to the lakeview name
   when not present."
  [cat]
  (or (:trino_catalog (catalog-config cat))
      (:name cat)))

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

(def ^:private trend-series
  "Mockup-pinned series for the 30-day trend panel (issue #74).
   Order matters -- the spark-card renders rows in this order."
  [{:name "health.score"                   :label "Health score"}
   {:name "health.metrics.small-files"     :label "Small files"}
   {:name "health.metrics.snapshot-count"  :label "Snapshots"}
   {:name "health.metrics.total-bytes"     :label "Total bytes"}])

(def ^:private default-trend-days 30)
(def ^:private max-trend-days     365)

(defn- parse-days
  "Resolve `?days=N`. Defaults to 30. 0/invalid -> default. Values
   above 365 clamp down to match the /timeline contract in API.md."
  [v]
  (let [n (try (Integer/parseInt (or v "")) (catch Exception _ nil))]
    (cond
      (or (nil? n) (<= n 0)) default-trend-days
      (> n max-trend-days)   max-trend-days
      :else                  n)))

(defn- ->iso [v]
  ;; next.jdbc returns Postgres TIMESTAMPTZ as java.sql.Timestamp under
  ;; the default builder, whose `toString` is "yyyy-MM-dd HH:mm:ss.SSSSSS"
  ;; (no T separator, no zone). Coerce to ISO-8601 in Z form so the
  ;; sparkline JSON is unambiguous and easy to parse client-side.
  (when v
    (cond
      (instance? java.time.OffsetDateTime v)
      (.toString (.withOffsetSameInstant ^java.time.OffsetDateTime v
                                         java.time.ZoneOffset/UTC))

      (instance? java.sql.Timestamp v)
      (.toString (.atOffset (.toInstant ^java.sql.Timestamp v)
                            java.time.ZoneOffset/UTC))

      :else (str v))))

(defn- query-param
  "Pull a single value from the raw `:query-string` -- avoids pulling
   in `parameters-middleware` for one parameter."
  [req k]
  (when-let [qs (:query-string req)]
    (some (fn [pair]
            (let [[pk pv] (.split ^String pair "=" 2)]
              (when (= pk k) (or pv ""))))
          (.split ^String qs "&"))))

(defn- bucket-for-days
  "Pick a `date_trunc` bucket that yields roughly 24-100 points for
   the requested window. Hardcoded thresholds are deliberate: the
   spark-card visual breaks down outside that range (too few = jagged,
   too many = the issue this fix addresses)."
  [days]
  (cond
    (<= days 2)  "hour"
    (<= days 90) "day"
    :else        "week"))

(defn- trend-handler [{::keys [datasource]}]
  (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
    (let [cat            (find-catalog datasource catalog-id)
          [schema table] (split-schema-table table-ident)
          n-days         (parse-days (query-param req "days"))
          bucket         (bucket-for-days n-days)]
      (cond
        (or (nil? schema) (nil? table))
        (problem {:status 400 :title "Invalid table identifier"
                  :detail (str "Expected `schema.table`, got `" table-ident "`.")
                  :instance (:uri req)})

        (nil? cat)
        (problem {:status 404 :title "Catalog not found"
                  :detail (str "Catalog '" catalog-id "' is not registered.")
                  :instance (:uri req)})

        :else
        (let [tref     {:catalog (:name cat) :schema schema :table table}
              table-id (p/find-table-id datasource (->table-ref tref))
              since    (-> (java.time.OffsetDateTime/now java.time.ZoneOffset/UTC)
                           (.minusDays n-days))
              series-by-name (p/read-health-trend
                              datasource
                              {:table-id     table-id
                               :metric-names (mapv :name trend-series)
                               :since        since
                               :bucket       bucket})
              series   (mapv (fn [{:keys [name label]}]
                               {:name   name
                                :label  label
                                :points (mapv (fn [{:keys [observed-at value-num]}]
                                                {:t (->iso observed-at)
                                                 :v value-num})
                                              (get series-by-name name []))})
                             trend-series)]
          (json-response {:table-ref tref
                          :days      n-days
                          :bucket    bucket
                          :series    series}))))))

(defn- snapshot-row->wire
  "Map a persisted snapshot row to the engine-shape (snake_case) the
   timeline panel and `lakeview.timeline/analyze` consume. Files-added/
   deleted/total-bytes/engine come from the verbatim `:summary` JSONB
   we stored at scan time."
  [row]
  (let [s (or (:summary row) {})]
    {:snapshot_id        (:snapshot-id row)
     :parent_id          (:parent-snapshot-id row)
     :committed_at       (->iso (:committed-at row))
     :operation          (:operation row)
     :schema_id          (:schema-id row)
     :files_added        (:files_added s)
     :files_deleted      (:files_deleted s)
     :total_bytes_after  (:total_bytes_after s)
     :engine             (or (:engine-name row) (:engine s))}))

(defn- timeline-handler [{::keys [datasource]}]
  (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
    (let [cat            (find-catalog datasource catalog-id)
          [schema table] (split-schema-table table-ident)
          n-days         (parse-days (query-param req "days"))]
      (cond
        (or (nil? schema) (nil? table))
        (problem {:status 400 :title "Invalid table identifier"
                  :detail (str "Expected `schema.table`, got `" table-ident "`.")
                  :instance (:uri req)})

        (nil? cat)
        (problem {:status 404 :title "Catalog not found"
                  :detail (str "Catalog '" catalog-id "' is not registered.")
                  :instance (:uri req)})

        :else
        (let [tref     {:catalog (:name cat) :schema schema :table table}
              table-id (p/find-table-id datasource (->table-ref tref))
              rows     (p/read-recent-snapshots datasource
                                                {:table-id table-id
                                                 :days     n-days})
              wire     (mapv snapshot-row->wire rows)]
          (json-response {:table-ref tref
                          :days      n-days
                          :snapshots wire
                          :summary   (timeline/analyze wire)}))))))

(def ^:private default-top-partitions 20)
(def ^:private max-top-partitions     200)

(defn- parse-top-partitions
  "Resolve `?top-partitions=N` for the storage endpoint. Defaults to 20
   per `docs/API.md` §4.3; clamps above 200; 0/invalid falls back to
   default."
  [v]
  (let [n (try (Integer/parseInt (or v "")) (catch Exception _ nil))]
    (cond
      (or (nil? n) (<= n 0))     default-top-partitions
      (> n max-top-partitions)   max-top-partitions
      :else                      n)))

(defn- storage-handler [{::keys [datasource engine]}]
  (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
    (let [cat            (find-catalog datasource catalog-id)
          [schema table] (split-schema-table table-ident)
          top-n          (parse-top-partitions (query-param req "top-partitions"))]
      (cond
        (or (nil? schema) (nil? table))
        (problem {:status 400 :title "Invalid table identifier"
                  :detail (str "Expected `schema.table`, got `" table-ident "`.")
                  :instance (:uri req)})

        (nil? cat)
        (problem {:status 404 :title "Catalog not found"
                  :detail (str "Catalog '" catalog-id "' is not registered.")
                  :instance (:uri req)})

        (nil? engine)
        ;; Storage view 3 live-computes via the engine. A deployment
        ;; without a configured engine cannot serve this endpoint.
        (problem {:status 503 :title "Engine unavailable"
                  :detail "Storage view requires a configured query engine."
                  :instance (:uri req)})

        :else
        (let [;; Engine SQL uses the Trino-side catalog id (e.g.
              ;; `iceberg`); the URL uses the lakeview name (e.g.
              ;; `iceberg-rest`). The response carries the lakeview
              ;; name so the client URL round-trips.
              engine-tref {:catalog (engine-catalog-name cat)
                           :schema  schema :table table}
              tref        {:catalog (:name cat) :schema schema :table table}]
          (json-response (-> (views/storage-view engine engine-tref top-n)
                             (assoc :table-ref tref))))))))

(defn default-catalog-opener
  "Built-in catalog opener used by the schema endpoint when the deps
   map does not supply one. Reads the catalog row's `:type` + `:config`
   JSONB and returns a `Closeable` `lakeview.catalog/CatalogAdapter`.

   Per request: open, use, close. Iceberg's `RESTCatalog`/`GlueCatalog`
   are cheap to construct (HTTP client setup); caching can land later
   if the per-request cost shows up in profiles."
  [cat]
  (let [cfg (assoc (catalog-config cat) :id (:name cat))]
    (case (:type cat)
      "rest" (rest-catalog/open cfg)
      "glue" (glue/open cfg)
      (throw (ex-info (str "unsupported catalog type: " (pr-str (:type cat)))
                      {:type (:type cat) :name (:name cat)})))))

(defn- schema-handler [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
      (let [cat            (find-catalog datasource catalog-id)
            [schema table] (split-schema-table table-ident)]
        (cond
          (or (nil? schema) (nil? table))
          (problem {:status 400 :title "Invalid table identifier"
                    :detail (str "Expected `schema.table`, got `" table-ident "`.")
                    :instance (:uri req)})

          (nil? cat)
          (problem {:status 404 :title "Catalog not found"
                    :detail (str "Catalog '" catalog-id "' is not registered.")
                    :instance (:uri req)})

          :else
          (let [tref {:catalog (:name cat) :schema schema :table table}]
            (try
              (let [^Closeable adapter (open cat)]
                (try
                  (json-response (-> (views/current-schema-view adapter tref)
                                     (assoc :table-ref tref)))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "schema-handler: failed to load %s.%s.%s"
                           (:name cat) schema table)
                (problem {:status 502 :title "Catalog unavailable"
                          :detail (.getMessage e)
                          :instance (:uri req)})))))))))

(defn- schema-full-handler
  "Return the full Iceberg-native JSON schema for the table. Backs the
   Schema tab's \"View JSON\" popup. The body is the raw string from
   `SchemaParser.toJson` so the recursive shape and stable ids match
   the on-disk metadata.json byte-for-byte."
  [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
      (let [cat            (find-catalog datasource catalog-id)
            [schema table] (split-schema-table table-ident)]
        (cond
          (or (nil? schema) (nil? table))
          (problem {:status 400 :title "Invalid table identifier"
                    :detail (str "Expected `schema.table`, got `" table-ident "`.")
                    :instance (:uri req)})

          (nil? cat)
          (problem {:status 404 :title "Catalog not found"
                    :detail (str "Catalog '" catalog-id "' is not registered.")
                    :instance (:uri req)})

          :else
          (try
            (let [^Closeable adapter (open cat)]
              (try
                (let [tref {:catalog (:name cat) :schema schema :table table}
                      js   (catalog/load-table-schema-json adapter tref)]
                  {:status 200
                   :headers {"Content-Type" "application/json; charset=utf-8"}
                   :body    js})
                (finally (.close adapter))))
            (catch Exception e
              (log/warnf e "schema-full-handler: failed to load %s.%s.%s"
                         (:name cat) schema table)
              (problem {:status 502 :title "Catalog unavailable"
                        :detail (.getMessage e)
                        :instance (:uri req)}))))))))

(defn- snapshots-handler
  "Return the table's snapshot list (newest first) via the catalog
   adapter. Each entry carries the Iceberg snapshot summary map so the
   UI's click-to-detail stat-card can render without a second
   roundtrip. Issue #86."
  [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
      (let [cat            (find-catalog datasource catalog-id)
            [schema table] (split-schema-table table-ident)]
        (cond
          (or (nil? schema) (nil? table))
          (problem {:status 400 :title "Invalid table identifier"
                    :detail (str "Expected `schema.table`, got `" table-ident "`.")
                    :instance (:uri req)})

          (nil? cat)
          (problem {:status 404 :title "Catalog not found"
                    :detail (str "Catalog '" catalog-id "' is not registered.")
                    :instance (:uri req)})

          :else
          (let [tref {:catalog (:name cat) :schema schema :table table}]
            (try
              (let [^Closeable adapter (open cat)]
                (try
                  (json-response (views/snapshots-view adapter tref))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "snapshots-handler: failed to load %s.%s.%s"
                           (:name cat) schema table)
                (problem {:status 502 :title "Catalog unavailable"
                          :detail (.getMessage e)
                          :instance (:uri req)})))))))))

(defn- namespaces-handler
  "Return the catalog's namespace/table tree (issue #87): one entry per
   namespace with its table names. Single-level only; hierarchical
   namespaces are a follow-up."
  [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id]} :path-params :as req}]
      (let [cat (find-catalog datasource catalog-id)]
        (cond
          (nil? cat)
          (problem {:status 404 :title "Catalog not found"
                    :detail (str "Catalog '" catalog-id "' is not registered.")
                    :instance (:uri req)})

          :else
          (try
            (let [^Closeable adapter (open cat)]
              (try
                (json-response (assoc (views/namespaces-view adapter)
                                      :catalog (:name cat)))
                (finally (.close adapter))))
            (catch Exception e
              (log/warnf e "namespaces-handler: failed for %s" (:name cat))
              (problem {:status 502 :title "Catalog unavailable"
                        :detail (.getMessage e)
                        :instance (:uri req)}))))))))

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
  [{:keys [datasource engine auth catalog-opener] :as deps}]
  (ring/router
   [["/healthz" {:get (healthz-handler deps)}]
    ["/" {:get (index-handler deps)}]
    ["/api/v1" {:middleware [[wrap-bearer-token auth]]}
     ["/catalogs" {:get (list-catalogs-handler {::datasource datasource})}]
     ;; /catalogs/{cid}/namespaces returns the sidebar tree: each
     ;; namespace + the tables under it. Live read through the catalog
     ;; adapter (Iceberg SDK), so newly-created tables show up without
     ;; waiting for a scanner pass. Issue #87.
     ["/catalogs/:catalog-id/namespaces"
      {:get (namespaces-handler {::datasource     datasource
                                 ::catalog-opener catalog-opener})}]
     ;; Reitit does not support multi-param segments separated by a
     ;; literal `.` (it would treat `:schema.:table` as a single param
     ;; named "schema.table"). Per docs/API.md §1.7 the wire form is
     ;; `{schema}.{table}` joined by a dot, so we capture the whole
     ;; segment as `:table-ident` and split it inside the handler.
     ["/catalogs/:catalog-id/tables/:table-ident/health"
      {:get (health-handler {::datasource datasource})}]
     ["/catalogs/:catalog-id/tables/:table-ident/trend"
      {:get (trend-handler {::datasource datasource})}]
     ["/catalogs/:catalog-id/tables/:table-ident/timeline"
      {:get (timeline-handler {::datasource datasource})}]
     ;; /storage live-computes via the engine -- it does not read from
     ;; the persisted metrics store. Issue #79.
     ["/catalogs/:catalog-id/tables/:table-ident/storage"
      {:get (storage-handler {::datasource datasource ::engine engine})}]
     ;; /schema loads the table through the catalog adapter (Iceberg
     ;; Java SDK). Independent of the query engine -- the field list +
     ;; types come straight from the Iceberg metadata.json. Issue #81.
     ["/catalogs/:catalog-id/tables/:table-ident/schema"
      {:get (schema-handler {::datasource     datasource
                             ::catalog-opener catalog-opener})}]
     ;; /schema/full returns the Iceberg-native JSON schema with the
     ;; complete recursive shape (every stable id, every nested field).
     ;; Backs the Schema tab's "View JSON" popup.
     ["/catalogs/:catalog-id/tables/:table-ident/schema/full"
      {:get (schema-full-handler {::datasource     datasource
                                  ::catalog-opener catalog-opener})}]
     ;; /snapshots returns the table's snapshot list (newest first)
     ;; loaded through the catalog adapter (Iceberg SDK). Backs the
     ;; Snapshots tab (issue #86); each row carries the Iceberg
     ;; summary map so the click-to-detail card needs no second
     ;; roundtrip.
     ["/catalogs/:catalog-id/tables/:table-ident/snapshots"
      {:get (snapshots-handler {::datasource     datasource
                                ::catalog-opener catalog-opener})}]]]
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
