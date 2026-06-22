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

(declare default-catalog-opener)

(defn- health-handler
  "Live-compute the table-health view via the catalog adapter (Iceberg
   Java SDK). Includes the file-size buckets (#94) which are only
   surfaced on the live path -- the persisted metric rows feed /trend
   instead. Mirrors the /storage handler's open-adapter-per-request
   pattern."
  [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
      (let [cat            (find-catalog datasource catalog-id)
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
          (let [tref {:catalog (:name cat) :schema schema :table table}]
            (try
              (let [^Closeable adapter (open cat)]
                (try
                  (let [view (views/health-view adapter tref)]
                    (json-response
                     (assoc view
                            :committed-at (str (java.time.Instant/now)))))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "health-handler: failed for %s.%s.%s"
                           (:name cat) schema table)
                (problem {:status 502 :title "Catalog unavailable"
                          :detail (.getMessage e)
                          :instance (:uri req)})))))))))

(def ^:private trend-series
  "Series for the 30-day trend panel (issue #74).
   Order matters -- the spark-card renders rows in this order.

   Post-#94 the composite `health.score` line is gone; the trend now
   tracks the underlying scalars directly. Operators looking for
   per-axis severity over time follow `findings` on the Health tab."
  [{:name "health.metrics.small-files"     :label "Small files"}
   {:name "health.metrics.total-files"     :label "Total files"}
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

(defn- iceberg-earliest-snapshot-ts
  "Earliest live-iceberg snapshot timestamp for the table, as an
   `OffsetDateTime` in UTC, or nil if the table has no snapshots /
   the adapter fails. Used as a floor on the trend window so metrics
   recorded against a prior table incarnation (DROP + CREATE under
   the same fully-qualified name keeps the same `tables.id` row) do
   not bleed into the chart -- the trend reflects the live table's
   own history, not the postgres row's history."
  [open cat tref]
  (try
    (let [^Closeable adapter (open cat)]
      (try
        (let [snaps (catalog/list-snapshots adapter tref)
              ms    (->> snaps
                         (keep :committed-at-ms)
                         (reduce (fn [a b] (if (< a b) a b)) Long/MAX_VALUE))]
          (when (and (number? ms) (< ms Long/MAX_VALUE))
            (-> (java.time.Instant/ofEpochMilli ms)
                (.atOffset java.time.ZoneOffset/UTC))))
        (finally (.close adapter))))
    (catch Exception _ nil)))

(defn- trend-handler [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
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
                window   (-> (java.time.OffsetDateTime/now java.time.ZoneOffset/UTC)
                             (.minusDays n-days))
                ice-min  (iceberg-earliest-snapshot-ts open cat tref)
                since    (if (and ice-min (.isAfter ice-min window))
                           ice-min
                           window)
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
                            :series    series})))))))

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

(defn default-catalog-opener
  "Built-in catalog opener used by every catalog-backed endpoint when
   the deps map does not supply one. Reads the catalog row's `:type`
   + `:config` JSONB and returns a `Closeable`
   `lakeview.catalog/CatalogAdapter` via the Iceberg Java SDK.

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

(defn- storage-handler [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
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

          :else
          (let [tref {:catalog (:name cat) :schema schema :table table}]
            (try
              (let [^Closeable adapter (open cat)]
                (try
                  (json-response (-> (views/storage-view adapter tref top-n)
                                     (assoc :table-ref tref)))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "storage-handler: failed to load %s.%s.%s"
                           (:name cat) schema table)
                (problem {:status 502 :title "Catalog unavailable"
                          :detail (.getMessage e)
                          :instance (:uri req)})))))))))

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

(defn- evolution-handler
  "Schema-evolution timeline for a table (issue #97). Loads every
   historical schema known to iceberg via the catalog adapter, then
   diffs adjacent schemas by stable column id to produce the
   add/drop/rename/type-change rows the UI tab renders."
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
                  (json-response (-> (views/evolution-view adapter tref)
                                     (assoc :table-ref tref)))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "evolution-handler: failed for %s.%s.%s"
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

(defn- parse-non-neg-long
  "Parse a query-string value as a long >= 0, returning `default` on
   nil/blank/garbage."
  [s default]
  (if (or (nil? s) (= "" s))
    default
    (try
      (let [n (Long/parseLong s)]
        (if (neg? n) default n))
      (catch Exception _ default))))

(def ^:private default-partitions-limit 10)
(def ^:private max-partitions-limit     500)

(defn- parse-partitions-limit
  "Resolve `?limit=N` for the /partitions endpoint. Defaults to 10 (the
   issue's `last 10 partitions` default); clamps above 500 so a runaway
   client cannot ask for an unbounded list; 0/invalid falls back to
   the default."
  [v]
  (let [n (try (Integer/parseInt (or v "")) (catch Exception _ nil))]
    (cond
      (or (nil? n) (<= n 0))     default-partitions-limit
      (> n max-partitions-limit) max-partitions-limit
      :else                      n)))

(defn- url-decode [^String s]
  (when s
    (java.net.URLDecoder/decode s "UTF-8")))

(defn- partitions-handler
  "Partitions tab data (issue #104).

   Returns the partition list sorted by partition key descending --
   `event_date=2026-05-21` ahead of `event_date=2026-05-20`, so the
   default top-10 reads as the most recent partitions for the common
   date-partitioned table.

   `?limit=N` (default 10) caps the returned list; `?search=str` is a
   case-insensitive substring filter on the partition key applied
   before the limit. The wire shape carries the total partition count
   and the filtered count so the UI can render `12 of 1,432 partitions`
   without a second roundtrip."
  [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
      (let [cat            (find-catalog datasource catalog-id)
            [schema table] (split-schema-table table-ident)
            limit          (parse-partitions-limit (query-param req "limit"))
            search         (some-> (query-param req "search") url-decode)]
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
                  (json-response
                   (views/partitions-view adapter tref
                                          {:limit  limit
                                           :search search}))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "partitions-handler: failed for %s.%s.%s"
                           (:name cat) schema table)
                (problem {:status 502 :title "Catalog unavailable"
                          :detail (.getMessage e)
                          :instance (:uri req)})))))))))

(defn- info-handler
  "Table-info tab data (issue #100). One round trip pulls every
   field the metadata pane renders plus the orphan-files rollup.

   `?older-than-days=` (default 3) is the floor on file mtime for
   orphan detection -- files younger than the cutoff are skipped to
   avoid flagging in-flight commits. `?max-files=` (default 500)
   caps the flat orphan list so the response stays bounded.

   Orphan detection lists every file under the table location, which
   is comparatively expensive; the UI is expected to fetch this
   endpoint on tab activation rather than on every poll tick."
  [{::keys [datasource catalog-opener]}]
  (let [open (or catalog-opener default-catalog-opener)]
    (fn [{{:keys [catalog-id table-ident]} :path-params :as req}]
      (let [cat            (find-catalog datasource catalog-id)
            [schema table] (split-schema-table table-ident)
            days           (parse-non-neg-long (query-param req "older-than-days") 3)
            max-files      (parse-non-neg-long (query-param req "max-files") 500)]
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
          (let [tref {:catalog (:name cat) :schema schema :table table}
                cat-type (:type cat)]
            (try
              (let [^Closeable adapter (open cat)]
                (try
                  (json-response
                   (views/info-view adapter cat-type tref
                                    {:older-than-days days
                                     :max-files       max-files}))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "info-handler: failed for %s.%s.%s"
                           (:name cat) schema table)
                (problem {:status 502 :title "Catalog unavailable"
                          :detail (.getMessage e)
                          :instance (:uri req)})))))))))

(defn- statistics-handler
  "Statistics tab data. Returns column-level statistics, Puffin/NDV
   presence, bounds-overlap scores, and four query-planning findings.

   Computed on demand via the catalog adapter (manifest walk); results
   are NOT persisted to the metrics table -- column stats volume is
   O(files * columns) and does not fit the flat time-series schema.
   Only the four findings are persisted (via the scanner, not here)."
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
                  (json-response (views/statistics-view adapter tref))
                  (finally (.close adapter))))
              (catch Exception e
                (log/warnf e "statistics-handler: failed for %s.%s.%s"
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
  [{:keys [datasource auth catalog-opener] :as deps}]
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
      {:get (health-handler {::datasource     datasource
                             ::catalog-opener catalog-opener})}]
     ["/catalogs/:catalog-id/tables/:table-ident/trend"
      {:get (trend-handler {::datasource     datasource
                            ::catalog-opener catalog-opener})}]
     ["/catalogs/:catalog-id/tables/:table-ident/timeline"
      {:get (timeline-handler {::datasource datasource})}]
     ;; /storage live-computes via the catalog adapter (Iceberg Java
     ;; SDK). Post-#90 there is no separate engine: every view comes
     ;; off manifests + data-file metadata.
     ["/catalogs/:catalog-id/tables/:table-ident/storage"
      {:get (storage-handler {::datasource     datasource
                              ::catalog-opener catalog-opener})}]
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
     ;; /schema/history returns the per-schema add/drop/rename/type-
     ;; change rows the Schema-evolution tab (issue #97) renders. Diffs
     ;; adjacent schemas by stable Iceberg column id.
     ["/catalogs/:catalog-id/tables/:table-ident/schema/history"
      {:get (evolution-handler {::datasource     datasource
                                ::catalog-opener catalog-opener})}]
     ;; /snapshots returns the table's snapshot list (newest first)
     ;; loaded through the catalog adapter (Iceberg SDK). Backs the
     ;; Snapshots tab (issue #86); each row carries the Iceberg
     ;; summary map so the click-to-detail card needs no second
     ;; roundtrip.
     ["/catalogs/:catalog-id/tables/:table-ident/snapshots"
      {:get (snapshots-handler {::datasource     datasource
                                ::catalog-opener catalog-opener})}]
     ;; /partitions backs the Partitions tab (issue #104). Sorted by
     ;; partition key desc so the default top-10 reads as the most
     ;; recent partitions for date-partitioned tables. `?limit=N` caps
     ;; the list; `?search=str` is a case-insensitive substring filter
     ;; on the partition key applied before the limit.
     ["/catalogs/:catalog-id/tables/:table-ident/partitions"
      {:get (partitions-handler {::datasource     datasource
                                 ::catalog-opener catalog-opener})}]
     ;; /info backs the Table-info tab (issue #100). Pairs the iceberg
     ;; metadata pointer (uuid, format-version, sort-order, location,
     ;; current snapshot id, catalog type) with the orphan-files
     ;; rollup. Defaults to `older-than-days=3` so in-flight commits
     ;; do not flag as orphans.
     ["/catalogs/:catalog-id/tables/:table-ident/info"
      {:get (info-handler {::datasource     datasource
                           ::catalog-opener catalog-opener})}]
     ;; /statistics backs the Statistics tab. Column-level bounds,
     ;; null rates, overlap scores, and Puffin/NDV presence. On-demand
     ;; only (not persisted) -- see statistics-handler docstring.
     ["/catalogs/:catalog-id/tables/:table-ident/statistics"
      {:get (statistics-handler {::datasource     datasource
                                 ::catalog-opener catalog-opener})}]]]
   {}))

(defn handler
  "Top-level handler: router + 404 default for unmatched routes + a
   classpath-asset path for `/assets/*` and the shadow-cljs bundle
   at `/js/*` (issue #92)."
  [deps]
  (ring/ring-handler
   (router deps)
   (ring/routes
    (ring/create-resource-handler {:path "/assets" :root "public/assets"})
    ;; #92: serve the compiled CLJS bundle (main.js) and its
    ;; goog-source-map sidecars from the classpath so the static
    ;; index.html can load `/js/main.js`.
    (ring/create-resource-handler {:path "/js" :root "public/js"})
    (ring/create-default-handler
     {:not-found (fn [req]
                   (problem {:status 404 :title "Not found"
                             :instance (:uri req)}))}))))
