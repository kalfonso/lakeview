# LakeView: Iceberg Lakehouse Observability Tool

*2026-05-20T08:39:19Z by Showboat 0.6.1*
<!-- showboat-id: 3e506630-c3ce-4ad2-92c7-81fc0b1fabad -->

## Table of Contents

1. [What LakeView Does](#what-lakeview-does)
2. [The CatalogAdapter Protocol](#the-catalogadapter-protocol)
3. [Health Analytics -- Findings Model](#health-analytics----findings-model)
4. [The Views Layer](#the-views-layer)
5. [The Scanner Loop](#the-scanner-loop)
6. [The REST API](#the-rest-api)
7. [Appendix: Code Listings](#appendix-code-listings)
8. [Suggested Exercise Sequence](#suggested-exercise-sequence)

## What LakeView Does

LakeView is a self-hosted Iceberg lakehouse observability product for platform engineering teams. It gives operators five operational views into their Iceberg tables -- health, change timeline, storage inventory, maintenance debt ranking, and schema evolution -- without requiring a running query engine.

The key architectural decision (made in issue #90, May 2026) is that LakeView reads Iceberg metadata **directly via the Apache Iceberg Java SDK**, walking manifest lists and data-file entries. There is no Trino, Athena, or Snowflake in the read path. Every metric -- file counts, delete burden, snapshot history, schema field list -- comes from one code path: the `CatalogAdapter` protocol.

This shapes the entire codebase. Data flows like this:

1. A configured catalog (REST or AWS Glue) is wrapped in a `CatalogAdapter`
2. The adapter walks Iceberg metadata to produce a stats map
3. Pure analytics functions derive per-axis **findings** (`:ok` / `:watch` / `:act`)
4. A `core.async` scanner loop runs this periodically and writes results to Postgres
5. A reitit-ring REST API serves the results to a ClojureScript/re-frame UI

The stack: Clojure + Iceberg Java SDK on the JVM, ClojureScript with re-frame in the browser, PostgreSQL for persistence, Docker for deployment.

## The CatalogAdapter Protocol

Every metric in LakeView flows through a single Clojure protocol: `lakeview.catalog/CatalogAdapter`. This is the most important file to read first.

*([Listing 1: CatalogAdapter protocol](#listing-1))*

The protocol has eight methods. The most important for understanding the system are:

- `list-namespaces` / `list-tables` -- discovery: what exists in the catalog
- `compute-table-stats` -- the workhorse: walks manifests and data files via the Iceberg Java SDK and returns a map with `:metrics`, `:partitions`, `:file-formats`, `:snapshots`, and `:latest-added-bytes`. Every operational view feeds off this one call.
- `list-snapshots` -- returns the full snapshot history; backs the Change Timeline and Snapshots tabs
- `load-table-schema` / `load-table-schema-json` -- returns the current Iceberg schema for the Schema tab

Two implementations ship in v1: `lakeview.catalog.rest` (Iceberg REST Catalog spec) and `lakeview.catalog.glue` (AWS Glue). Both are `java.io.Closeable` -- callers open an adapter per request, use it, then close it. This is explicit in `lakeview.api/default-catalog-opener`.

The `table-ref` type is the stable unit of table identity across the codebase: a map `{:catalog "name" :schema "ns" :table "tbl"}`. The predicate `catalog/table-ref?` enforces this shape.

## Health Analytics -- Findings Model

`lakeview.health` is a pure Clojure namespace: no I/O, no time, no side effects. It takes a flat metrics map (file counts, byte sizes, manifest stats) and returns a list of per-axis findings. It is trivially testable and has the most unit-test coverage of any namespace.

The entry point is `assess-table` *([Listing 2: assess-table](#listing-2))*, which drives four finding functions in order:

- `small-files-finding` -- files under 32 MiB; scale-aware (tables under 100 files or 1 GiB are always `:ok` regardless of ratio)
- `delete-burden-finding` -- Iceberg v2 positional/equality delete files vs data files; ratio thresholds 0.05 / 0.2
- `manifest-bloat-finding` -- average files per manifest (inverse: more is better); thresholds 50 / 500
- `storage-bloat-finding` -- all-referenced-bytes / current-bytes multiplier; thresholds 1.5x / 3x

Each finding is a map `{:axis :severity :headline :detail :metric}`. The `:headline` is a human-readable sentence the UI renders directly. The `:metric` carries the raw numbers for tooltips.

**Why no composite score?** Issue #94 (May 2026) removed the 0-100 weighted score because a freshly-started table with a few small files scored 40/100, which operators read as "60% broken" when the real message was "table is fine at this scale." The per-axis severity list is self-explanatory and avoids that false alarm.

`rank-debt` in the same file drives PRD view 4 (maintenance-debt prioritization): it scores a list of tables by worst-axis severity, then by count of `:act`-severity findings, producing a ranked work queue for operators.

## The Views Layer

`lakeview.views` sits between the catalog adapter and the API. Each function takes a `CatalogAdapter` plus a `table-ref` (or seq of them) and returns a plain Clojure map ready for JSON serialization. No I/O beyond catalog protocol calls.

*([Listing 3: health-view](#listing-3))*

The five views and their backing functions:

| PRD View | Function | Primary catalog call |
|---|---|---|
| Table health | `health-view` | `compute-table-stats` + `health/assess-table` |
| Change timeline | `timeline-view` | `list-snapshots` + `timeline/analyze` |
| Storage inventory | `storage-view` | `compute-table-stats` |
| Maintenance debt | `debt-view` | `compute-table-stats` per table + `health/rank-debt` |
| Schema evolution | `current-schema-view` / `schema-view` | `load-table-schema` / `list-snapshots` |

`namespaces-view` is a bonus view that powers the sidebar catalog tree (issue #87).

One important wire-shape decision lives here: `snapshot-row-for-wire` stringifies 64-bit snapshot IDs before sending them to the browser. JavaScript's IEEE 754 doubles can only represent integers exactly up to 2^53; Iceberg snapshot IDs regularly exceed that, so without the stringify step the UI would show truncated IDs.

## The Scanner Loop

`lakeview.scanner` is the operational engine. It runs the catalog adapter on a timer and writes results to Postgres.

*([Listing 4: scan-once!](#listing-4))*

`scan-once!` is the unit of work for one health scan:

1. Open a Postgres connection from the pool
2. Call `pg_try_advisory_lock(catalog-id, table-id)` -- **non-blocking**. If another replica already owns the lock, the function returns `{:status :skipped}` immediately. This is how multi-replica deployments stay coordinated without an external scheduler.
3. Write a `scan_runs` row to mark the scan started
4. Call `views/health-view` through the catalog adapter
5. Persist metrics via `persistence/write-health-metrics!`
6. Mark the scan run completed (or failed)
7. Release the advisory lock via `pg_advisory_unlock`

A parallel `timeline-scan-once!` does the same for snapshot history, but uses a negated catalog-id in the advisory lock key so health and timeline scans for the same table never serialize against each other.

*([Listing 5: scanner-loop!](#listing-5))*

`scanner-loop!` wraps `scan-once!` (or any `:scan-fn`) in a `core.async` go-loop with configurable interval. Critically, each tick is offloaded to `a/thread` (a real OS thread), not executed inline on the go-loop dispatch thread -- Iceberg manifest I/O is blocking and would exhaust the small go-loop thread pool if run inline.

The bootstrap code in `lakeview.bootstrap` discovers all registered tables from Postgres at startup and starts a `scanner-loop!` for each one.

## The REST API

`lakeview.api` builds a reitit-ring router that exposes the five views over HTTP.

*([Listing 6: router](#listing-6))*

The URL scheme per `docs/API.md` is:

- `GET /healthz`
- `GET /api/v1/catalogs`
- `GET /api/v1/catalogs/{catalog-id}/namespaces`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/health`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/trend`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/timeline`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/storage`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/schema`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/schema/full`
- `GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/snapshots`

The `{schema}.{table}` segment is a deliberate design choice from `docs/API.md` §1.7: reitit cannot split a URL segment on a literal dot into two path params, so the segment is captured as `:table-ident` and split inside each handler by `split-schema-table`.

Auth is a slice-1 stub: bearer token checked via constant-time compare. OIDC/role enforcement is planned for a follow-up.

The `/trend` endpoint is special: it reads from Postgres time-series (persisted by the scanner loop) rather than live-computing via the catalog adapter. The trend window is floored at the earliest live Iceberg snapshot timestamp so metrics from a prior table incarnation (same name, dropped and recreated) do not bleed into the chart.

## Appendix: Code Listings

<a id="listing-1"></a>

### Listing 1: `src/lakeview/catalog.clj` -- CatalogAdapter protocol

The single read surface every view, scanner, and API handler depends on.

```bash
cat src/lakeview/catalog.clj
```

```output
(ns lakeview.catalog
  "Catalog adapter protocol.

   A catalog adapter knows how to discover the namespace/table topology
   of an Iceberg catalog, resolve a table reference to its current
   metadata pointer, and compute the operational metrics each view
   needs by walking manifests/data files through the Iceberg Java SDK.

   Until issue #90 (the Trino removal) the metric computation lived on
   a parallel `lakeview.engine` protocol that ran SQL against the
   customer's query engine. That path is gone; everything runs through
   the catalog adapter now (DESIGN.md option 1, direct metadata read).

   Adapter implementations: REST, Glue, Polaris, Nessie, Unity, Snowflake.
   See DESIGN.md §6.1 for the v1 catalog matrix.")

(defprotocol CatalogAdapter
  "Read-only discovery surface over an Iceberg catalog."
  (catalog-id [this]
    "Stable, human-readable identifier for this catalog (e.g. \"prod-glue\").")
  (list-namespaces [this]
    "Return a seq of namespace identifiers. Each identifier is a vector of
     string segments, e.g. [\"analytics\"] or [\"finance\" \"raw\"].")
  (list-tables [this namespace]
    "Return a seq of table-ref maps {:catalog :schema :table} for the given
     namespace identifier (vector of strings).")
  (current-snapshot [this table-ref]
    "Return {:snapshot-id :sequence-number :committed-at-ms :schema-id}
     for the table's current snapshot, or nil if the table has no snapshots.")
  (load-table-metadata [this table-ref]
    "Return a map describing the table's full Iceberg metadata pointer:
     {:metadata-location :format-version :schema-id :partition-spec-id
      :sort-order-id :properties}. Used by the schema-evolution view (PRD
     view 5) where metadata-view queries are insufficient.")
  (load-table-schema [this table-ref]
    "Return the table's current Iceberg schema as
     {:schema-id N
      :fields    [{:id N :name S :type S :required? bool :doc S} ...]}.
     `:type` is rendered one level deep: a struct field expands as
     `struct<name type, ...>` with each child shown compactly (nested
     structs collapse to `struct`, lists to `list`, maps to `map`).
     The full recursive shape is available via `load-table-schema-json`.")
  (load-table-schema-json [this table-ref]
    "Return the table's current Iceberg schema as the Iceberg-native
     JSON string (`org.apache.iceberg.SchemaParser/toJson`). Backs the
     Schema tab's \"View JSON\" popup and the `/schema/full` endpoint
     so operators can see the full recursive shape (every stable id,
     every nested field) on demand.")
  (list-snapshots [this table-ref]
    "Return the table's full snapshot list (newest first), each entry
     `{:snapshot-id N :parent-id N|nil :committed-at-ms N
       :operation S :summary {S S} :schema-id N|nil :current? bool}`.

     `:summary` is the verbatim Iceberg Snapshot summary map (engine
     name, files added/deleted, records added, etc.). Backs the
     Snapshots tab (issue #86): the row list comes from the field
     projection here; the click-to-detail stat-card consumes the
     summary map directly without a second roundtrip.")
  (compute-table-stats [this table-ref opts]
    "Walk the table's manifests/data files via the Iceberg Java SDK
     and return everything the operational views consume:
     `{:metrics {...} :partitions [...] :file-formats [...]
       :snapshots [...] :latest-added-bytes N}`. See
     `lakeview.catalog.iceberg-metrics/table->stats` for the contract.
     `opts` accepts `:small-file-threshold-bytes` (default 32 MiB)."))

(defn table-ref?
  "Predicate: is `x` a well-formed table reference?"
  [x]
  (and (map? x)
       (every? #(and (contains? x %) (string? (get x %)))
               [:catalog :schema :table])))
```

<a id="listing-2"></a>

### Listing 2: `src/lakeview/health.clj` lines 235--284 -- `assess-table` and `rank-debt`

The entry point to the pure analytics layer. `assess-table` drives four finding functions and returns `{:findings [...]}`. `rank-debt` sorts a fleet of tables by worst severity.

```bash
sed -n '235,284p' src/lakeview/health.clj
```

```output
(def axes
  "Ordered list of (axis-keyword, finding-fn). Order is what the UI
   renders top-to-bottom in the findings list."
  [[:small-files    small-files-finding]
   [:delete-burden  delete-burden-finding]
   [:manifest-bloat manifest-bloat-finding]
   [:storage-bloat  storage-bloat-finding]])

(defn assess-table
  "Compute the per-axis findings from a flat metrics map.

   Required keys (any may be missing or zero -- defaults to 0):
     :total-files :small-files :total-bytes
     :data-files :delete-files
     :avg-files-per-manifest :manifest-count
     :current-bytes :all-referenced-bytes

   Returns `{:findings [...]}` -- order matches `axes`."
  [metrics]
  {:findings (mapv (fn [[_ f]] (f metrics)) axes)})

(def ^:private severity-order
  "Higher number = worse. Used to rank the maintenance-debt list."
  {:ok 0 :watch 1 :act 2})

(defn- worst-severity-of
  "Highest severity-rank seen across `findings`. Ranking via
   `severity-order` so we can sort numerically."
  [findings]
  (->> findings
       (map (comp severity-order :severity))
       (reduce max 0)))

(defn- act-count [findings]
  (count (filter #(= :act (:severity %)) findings)))

(defn rank-debt
  "Rank a seq of {:table-ref ... :metrics ...} maps by worst-axis
   severity first (act > watch > ok), then by the count of :act
   axes -- the maintenance-debt prioritization view (PRD view 4)."
  [tables]
  (->> tables
       (map (fn [{:keys [table-ref metrics]}]
              (let [{:keys [findings]} (assess-table metrics)]
                {:table-ref      table-ref
                 :findings       findings
                 :worst-severity (worst-severity-of findings)
                 :act-count      (act-count findings)})))
       (sort-by (juxt (comp - :worst-severity)
                      (comp - :act-count)))))
```

<a id="listing-3"></a>

### Listing 3: `src/lakeview/views.clj` lines 55--72 -- `health-view`

The views layer in one function: get stats from adapter, normalize, score, return plain map.

```bash
sed -n '55,72p' src/lakeview/views.clj
```

```output
(defn health-view
  "PRD view 1: table health.

   Returns {:table-ref :metrics :findings :file-size-buckets}.

   Issue #94 dropped the composite 0-100 score (it was misleading on
   small tables -- a fresh table with a handful of small files read
   as `40% healthy`). The new shape is a list of per-axis findings
   tagged with `:ok` / `:watch` / `:act` plus the file-size
   histogram so operators can see the distribution directly."
  [cat table-ref]
  (let [stats   (catalog/compute-table-stats cat table-ref {})
        metrics (normalize-metrics (:metrics stats))
        {:keys [findings]} (health/assess-table metrics)]
    {:table-ref         table-ref
     :metrics           metrics
     :findings          findings
     :file-size-buckets (or (:file-size-buckets stats) [])}))
```

<a id="listing-4"></a>

### Listing 4: `src/lakeview/scanner.clj` lines 68--118 -- `scan-once!`

One full scan cycle: advisory lock, scan-run row, health view, persist, unlock.

```bash
sed -n '68,118p' src/lakeview/scanner.clj
```

```output
(defn scan-once!
  "Run one scan cycle for `table-ref`, end-to-end:

     1. open a Postgres connection
     2. acquire `pg_try_advisory_lock(catalog-id, table-id)`
     3. start a scan-run row
     4. invoke `views/health-view` through the catalog adapter
     5. persist the result via `write-health-metrics!`
     6. mark the scan-run completed (or failed)
     7. release the lock

   Returns one of:
     {:status :ok      :scan-run-id ...}
     {:status :skipped :reason :advisory-lock-busy}
     {:status :failed  :error <ex-info>}"
  [{:keys [datasource catalog tenant-id catalog-id table-id table-ref] :as cfg}]
  (let [conn (jdbc/get-connection datasource)]
    (try
      (with-advisory-lock
        conn (advisory-key catalog-id table-id)
        (fn [conn]
          (let [run (p/start-scan-run! conn
                                       {:tenant-id tenant-id
                                        :table-id  table-id
                                        :catalog-id catalog-id
                                        :engine-id  (engine-id-from cfg)
                                        :scan-kind  "table-health"
                                        :acquisition-mode "direct-metadata"})]
            (try
              (let [view (views/health-view catalog table-ref)
                    res  (p/write-health-metrics!
                          conn
                          {:table-id table-id
                           :scan-run-id (:id run)
                           :health-view-result view})]
                (p/finish-scan-run! conn {:scan-run-id (:id run)
                                          :status "completed"})
                {:status :ok
                 :scan-run-id (:id run)
                 :rows-written (:rows-written res)})
              (catch Throwable t
                (log/warn t "scan failed for" table-ref)
                (p/finish-scan-run!
                 conn
                 {:scan-run-id (:id run)
                  :status "failed"
                  :error {:type (.getName (class t))
                          :message (.getMessage t)}})
                {:status :failed :error t})))))
      (finally
        (.close conn)))))
```

<a id="listing-5"></a>

### Listing 5: `src/lakeview/scanner.clj` lines 177--223 -- `scanner-loop!`

The `core.async` go-loop that drives periodic scanning. Each tick is offloaded to `a/thread` to avoid blocking the go-loop dispatch pool.

```bash
sed -n '177,223p' src/lakeview/scanner.clj
```

```output
(defn scanner-loop!
  "Run a scan function on a fixed interval until `(stop!)` is called.

   Config:
     :datasource    next.jdbc datasource for Postgres
     :catalog       a `lakeview.catalog/CatalogAdapter` (Iceberg SDK)
     :tenant-id     UUID
     :catalog-id    BIGINT primary key in `catalogs`
     :table-id      BIGINT primary key in `tables`
     :table-ref     {:catalog :schema :table}
     :scan-fn       function called as (scan-fn cfg). Defaults to
                    `scan-once!` (health scan); pass
                    `timeline-scan-once!` for the snapshot-history loop.
     :interval-ms   default 300_000 ms = 5 min
     :on-tick       optional fn called with each scan result

   The scan-fn runs blocking JDBC + Iceberg manifest I/O. Running it
   inline on a `core.async` go-loop dispatch thread would tie up one
   of the (small) default dispatch pool threads for the duration of
   the scan. We therefore offload each tick to `a/thread`.

   Returns {:stop! (fn []) :stopped (promise)}."
  [{:keys [interval-ms on-tick scan-fn]
    :or   {interval-ms 300000 scan-fn scan-once!}
    :as   cfg}]
  (let [stop-ch (a/chan)
        done    (promise)]
    (a/go-loop []
      (let [scan-ch (a/thread
                      (try
                        (scan-fn cfg)
                        (catch Throwable t
                          (log/error t "scanner-loop! tick errored")
                          {:status :failed :error t})))
            [r port] (a/alts! [stop-ch scan-ch])]
        (if (= port stop-ch)
          (deliver done :stopped)
          (do
            (when on-tick (on-tick r))
            (let [[_ port2] (a/alts! [stop-ch (a/timeout interval-ms)])]
              (if (= port2 stop-ch)
                (deliver done :stopped)
                (recur)))))))
    {:stop! (fn []
              (a/close! stop-ch)
              done)
     :stopped done}))
```

<a id="listing-6"></a>

### Listing 6: `src/lakeview/api.clj` lines 571--630 -- `router`

The reitit-ring router: all ten endpoints, bearer-token middleware on the `/api/v1` subtree, and the `{schema}.{table}` URL convention.

```bash
sed -n '571,630p' src/lakeview/api.clj
```

```output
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
     ;; /snapshots returns the table's snapshot list (newest first)
     ;; loaded through the catalog adapter (Iceberg SDK). Backs the
     ;; Snapshots tab (issue #86); each row carries the Iceberg
     ;; summary map so the click-to-detail card needs no second
     ;; roundtrip.
     ["/catalogs/:catalog-id/tables/:table-ident/snapshots"
      {:get (snapshots-handler {::datasource     datasource
                                ::catalog-opener catalog-opener})}]]]
   {}))
```

## Suggested Exercise Sequence

### Exercise 1: The Protocol as Architecture

Open `src/lakeview/catalog.clj` and read the full file (73 lines). It contains only the protocol definition and one predicate -- no implementation.

After reading, answer: What are the eight methods on `CatalogAdapter`? Which one method does the most work (i.e., what does `compute-table-stats` return, and which views depend on it)? Why does the file contain no implementation code -- where do the actual implementations live, and why is that separation useful?

### Exercise 2: From Metric to Finding

Open `src/lakeview/health.clj`. Read only the `small-files-finding` function (lines 49-126) and the `assess-table` function (lines 243-254).

After reading, answer: A table has 50 files totaling 2 GiB, and 45 of those files are under 32 MiB. What severity does `small-files-finding` assign, and what headline string does it produce? Then trace how `assess-table` turns a raw metrics map into a `{:findings [...]}` result -- what is the role of the `axes` vector?
