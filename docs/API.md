# LakeView REST API (v1)

**Status:** Draft for internal review
**Scope:** v1 acquisition path = query-engine polling (DESIGN.md Option 2)
**Audience:** integrators, frontend, partner teams

This document specifies the public HTTP surface of LakeView v1. It is the
contract between the ClojureScript UI, third-party automation, and the
LakeView backend. Shape and conventions follow Kpow's REST patterns so
operators familiar with one product navigate the other on instinct.

## 1. Conventions

### 1.1 Base path and versioning

All endpoints live under `/api/v1/`. The major version is encoded in the
path. Breaking changes require a new major version (`/api/v2/`). Additive,
non-breaking changes (new optional fields, new endpoints) ship under v1.

### 1.2 Content type

- Request and response bodies are `application/json; charset=utf-8`.
- Errors use `application/problem+json` per RFC 7807.
- All timestamps are ISO-8601 in UTC, suffixed `Z`. Sub-second precision
  to milliseconds. The single exception is fields named `*-ms`, which
  carry milliseconds since the Unix epoch as integers (matches Iceberg's
  snapshot `committed_at_ms` and avoids re-encoding loss when the source
  is already epoch-millis).
- All byte sizes are integers in bytes. The UI renders the unit; the API
  does not.
- All key names are `kebab-case` to match the internal Clojure data model
  (`lakeview.views`, `lakeview.health`). JSON serialization preserves the
  hyphen. Clients deserializing into snake_case or camelCase must handle
  the conversion on their side.

### 1.3 Authentication

- Bearer tokens via `Authorization: Bearer <token>`. Tokens are issued
  through the same SSO/OIDC flow Kpow uses; reuse Kpow's token if both
  products are co-deployed (DESIGN.md §7.5).
- A token carries a `tenant-id` claim and one of three roles:
  `viewer`, `operator`, `admin` (see §1.4).
- Service-to-service callers (Kpow, Flex) use signed API keys with the
  same role model. Keys are scoped to a single tenant.

### 1.4 RBAC

| Role     | Reads views | Triggers scans | Manages catalogs/engines/users |
| :--      | :--         | :--            | :--                            |
| viewer   | yes         | no             | no                             |
| operator | yes         | yes            | no                             |
| admin    | yes         | yes            | yes                            |

Tenant scoping is enforced before role check. A token cannot see catalogs
in a tenant it does not belong to, regardless of role.

### 1.5 Pagination

List endpoints accept `?limit=` (default 50, max 500) and `?cursor=`.
The response carries:

```json
{
  "items": [...],
  "next-cursor": "opaque-string-or-null",
  "limit": 50
}
```

Cursors are opaque. Clients must not parse them. A null `next-cursor`
indicates the final page.

### 1.6 Error model

All non-2xx responses use `application/problem+json`:

```json
{
  "type": "https://lakeview.factorhouse.io/errors/table-not-found",
  "title": "Table not found",
  "status": 404,
  "detail": "Table prod-glue.analytics.events does not exist in catalog prod-glue.",
  "instance": "/api/v1/catalogs/prod-glue/tables/analytics.events",
  "trace-id": "01HZX..."
}
```

Common error types:

| Type slug              | Status | Trigger                                                  |
| :--                    | :--    | :--                                                      |
| `unauthenticated`      | 401    | Missing or invalid token                                 |
| `forbidden`            | 403    | Token role insufficient or wrong tenant                  |
| `table-not-found`      | 404    | Table-ref does not resolve in its catalog                |
| `engine-unavailable`   | 502    | Configured query engine refused or timed out             |
| `engine-quota`         | 429    | Customer-side engine quota exceeded (Athena, Snowflake)  |
| `validation-failed`    | 400    | Body or query parameters did not pass schema             |
| `scan-in-progress`     | 409    | Scan trigger conflicts with an in-flight scan run        |

### 1.7 Table references

A table is identified by a tuple `{catalog, schema, table}`. URL-encoded
form: `{catalog}/tables/{schema}.{table}`. Schema and table are case-
sensitive and percent-encoded. The literal `.` is the schema/table
separator inside the path segment; a schema or table whose name contains
a literal `.` (rare but legal in Iceberg) is rejected at the API layer
with `validation-failed`. Use the explicit `?schema=&table=` form on
endpoints that accept it for these tables.

`{catalog-id}` is the customer-chosen ID supplied at registration and is
constrained to `[A-Za-z0-9_-]+` so it is safe in path segments without
percent-encoding. The catalog's display name is unconstrained.

## 2. Catalog and engine management (admin)

### 2.1 List catalogs

```
GET /api/v1/catalogs
```

Returns catalogs visible to the caller's tenant.

```json
{
  "items": [
    {
      "id": "prod-glue",
      "kind": "glue",
      "display-name": "Production Glue",
      "tenant-id": "t-default",
      "registered-at": "2026-04-30T12:00:00Z",
      "engine-id": "trino-prod"
    }
  ],
  "next-cursor": null,
  "limit": 50
}
```

### 2.2 Register a catalog

```
POST /api/v1/catalogs       (admin)
```

Body:

```json
{
  "id": "prod-glue",
  "kind": "glue",
  "display-name": "Production Glue",
  "engine-id": "trino-prod",
  "credentials-ref": "secret://kpow/prod-glue"
}
```

`kind` is one of: `rest`, `glue`, `polaris`, `nessie`, `unity-databricks`,
`unity-oss`. The adapter is selected by `kind`. Credentials are passed by
reference, never inline. Returns 201 with the created resource.

### 2.3 List engines

```
GET /api/v1/engines
```

```json
{
  "items": [
    {
      "id": "trino-prod",
      "kind": "trino",
      "endpoint": "https://trino.internal:443",
      "default-catalog": "iceberg",
      "tenant-id": "t-default"
    }
  ]
}
```

### 2.4 Register an engine

```
POST /api/v1/engines        (admin)
```

`kind` is one of: `trino`, `athena`, `snowflake`, `spark`. Engine-level
RBAC requirements per kind are documented in `resources/grants/` (see
`koan/iam-grants-reference`). Databricks SQL is deferred to v2 alongside
direct-metadata-read mode; DuckDB is deferred pending metadata-view
exposure -- see `docs/connector-duckdb-review.md`.

## 3. Discovery

### 3.1 List namespaces

```
GET /api/v1/catalogs/{catalog-id}/namespaces
```

```json
{
  "items": [
    {"path": ["analytics"]},
    {"path": ["finance", "raw"]}
  ]
}
```

### 3.2 List tables in a namespace

```
GET /api/v1/catalogs/{catalog-id}/namespaces/{path}/tables
```

`{path}` is the dot-joined namespace identifier (e.g. `finance.raw`),
percent-encoded as a single path segment. Iceberg permits `/` and `.`
inside segment names; the dot-joined form keeps the URL unambiguous as
long as raw segments are URL-encoded by the client. Servers MUST NOT
split `{path}` on `/`. Returns table-refs:

```json
{
  "items": [
    {"catalog": "prod-glue", "schema": "analytics", "table": "events"}
  ]
}
```

### 3.3 Get table summary

```
GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}
```

Returns the table-ref plus the catalog's current-snapshot pointer and
metadata-pointer (per `lakeview.catalog/CatalogAdapter`):

```json
{
  "table-ref": {"catalog": "prod-glue", "schema": "analytics", "table": "events"},
  "current-snapshot": {
    "snapshot-id": 12345678901234,
    "sequence-number": 42,
    "committed-at-ms": 1714478400000,
    "schema-id": 3
  },
  "metadata-pointer": {
    "metadata-location": "s3://lake/analytics/events/metadata/00042-...metadata.json",
    "format-version": 2,
    "schema-id": 3,
    "partition-spec-id": 0,
    "sort-order-id": 0,
    "properties": {"write.format.default": "parquet"}
  }
}
```

## 4. Operational views (the five PRD views)

All five view endpoints are read-only and idempotent. They serve the
latest cached scan result; `Cache-Control` headers reflect the scan's
`committed-at`. To refresh, an operator triggers an async scan via
§5.1 and re-reads the view once the scan reaches `succeeded`. There is
no synchronous "force scan" query parameter in v1: scan latency on a
large catalog can exceed any reasonable HTTP timeout, and a blocking
flag would mask that cost from the caller.

### 4.1 Table health (PRD view 1)

```
GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/health
```

Mirrors `lakeview.views/health-view`:

```json
{
  "table-ref": {...},
  "metrics": {
    "total-files": 12450,
    "small-files": 8120,
    "total-bytes": 412334566677,
    "small-file-bytes": 91234567,
    "partition-count": 365,
    "avg-file-size": 33121883,
    "p50-file-size": 18004112,
    "data-files": 12000,
    "delete-files": 450,
    "manifest-count": 311,
    "avg-files-per-manifest": 40.0,
    "total-manifest-bytes": 18234556,
    "current-bytes": 410000000000,
    "all-referenced-bytes": 612000000000,
    "snapshot-count": 87
  },
  "health": {
    "score": 62,
    "weights": {
      "small-files": 0.4, "manifest-bloat": 0.2,
      "delete-burden": 0.2, "storage-bloat": 0.2
    },
    "components": {
      "small-files":    {"score": 35, "ratio": 0.65,
                         "small-files": 8120, "total-files": 12450},
      "manifest-bloat": {"score": 80, "manifest-count": 311,
                         "avg-files-per-manifest": 40.0},
      "delete-burden":  {"score": 70, "ratio": 0.0375,
                         "delete-files": 450, "data-files": 12000},
      "storage-bloat":  {"score": 50, "multiplier": 1.49,
                         "current-bytes": 410000000000,
                         "all-referenced-bytes": 612000000000}
    }
  },
  "scan-id": "01HZX...",
  "committed-at": "2026-04-30T13:55:00Z"
}
```

`weights` is the global weighting vector applied to the component
scores; it sums to 1.0 and is exposed for the UI to render the
contribution bar. Each component map carries `:score` (0-100) plus the
raw inputs used to derive it - the keys vary per axis because the
debt is shaped differently (a count ratio for small-files, a count of
manifests, a byte multiplier for storage-bloat). Treat the per-axis
keys as a documented union, not a uniform shape.

### 4.2 Change timeline (PRD view 2)

```
GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/timeline?days=30
```

`days` defaults to 30, max 365. Mirrors `lakeview.views/timeline-view`:

```json
{
  "table-ref": {...},
  "days": 30,
  "snapshots": [
    {
      "snapshot_id": 12345,
      "parent_id": 12344,
      "committed_at": "2026-04-29T22:00:00Z",
      "operation": "append",
      "files_added": 14,
      "files_deleted": 0,
      "total_bytes_after": 412334566677,
      "engine": "spark"
    }
  ],
  "summary": {
    "totals":     {"commits": 150, "files-added": 2300, "files-deleted": 80},
    "operations": {"append": 142, "overwrite": 3, "delete": 5},
    "engines":    {"spark": 130, "flink": 20},
    "daily": [
      {"day": "2026-04-29", "commits": 23, "files-added": 220,
       "files-deleted": 5, "operations": {"append": 22, "overwrite": 1}}
    ],
    "transitions": [
      {"from": 2, "to": 3, "snapshot-id": 12345,
       "committed-at": "2026-04-15T09:00:00Z"}
    ]
  }
}
```

Note: snapshot-row keys are snake_case, matching the engine's metadata
view shape (`lakeview.sql.trino/snapshot-timeline-sql`). Summary keys
are kebab-case. This split is intentional: raw rows preserve the
engine's column names; analytics use the project's idiom.

Summary structure mirrors `lakeview.timeline/analyze`. `daily` buckets
are UTC-day; rows whose `committed_at` is missing or unparseable are
counted in `totals`/`operations`/`engines` but excluded from `daily`
and `transitions` (they cannot be ordered). `transitions` keys are
kebab-case; `committed-at` carries the ISO-8601 timestamp of the
snapshot at which `schema_id` changed.

### 4.3 Storage size (PRD view 3)

```
GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/storage?top-partitions=20
```

Mirrors `lakeview.views/storage-view`. `top-partitions` defaults to 20,
max 200.

```json
{
  "table-ref": {...},
  "current-bytes": 410000000000,
  "all-referenced-bytes": 612000000000,
  "time-travel-bytes": 202000000000,
  "bloat-multiplier": 1.49,
  "snapshot-count": 87,
  "partitions": [
    {"partition": "{\"day\": \"2026-04-29\"}", "partition_bytes": 14000000000,
     "partition_records": 90123456, "partition_files": 312}
  ],
  "file-formats": [
    {"file-format": "PARQUET", "files": 14000, "bytes": 410000000000},
    {"file-format": "ORC",     "files":   429, "bytes":  246000000000}
  ]
}
```

`file-formats` is sorted by bytes descending. PRD storage view 3
calls out file-format breakdown as a v1 deliverable; codec
breakdown (parquet/zstd vs parquet/snappy) requires file-footer
reads and stays v2+.

`time-travel-bytes` is the cumulative `added-files-size` across all
snapshots minus the latest snapshot's contribution -- the "byte-size
of snapshot history". A table with N snapshots reports the bytes
added by every commit except the most recent one. Strict on-disk
time-travel cost (bytes reclaimable by `expire_snapshots`) needs
manifest-walk data the query-engine path does not expose; the v2
direct-metadata-read path will compute it precisely.

### 4.4 Schema (current state)

```
GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/schema
```

Mirrors `lakeview.views/current-schema-view`. Reads Trino's
`information_schema.columns` for the requested table and returns one
row per column.

```json
{
  "table-ref": {...},
  "fields": [
    {"ordinal": 1, "name": "order_id", "type": "bigint",
     "required?": true,  "doc": "Primary key"},
    {"ordinal": 2, "name": "status",   "type": "varchar",
     "required?": false, "doc": ""}
  ]
}
```

`required?` is derived from `is_nullable`: `NO` -> `true`, `YES` ->
`false`. Live-computed via the query engine on each request; no
PG cache. 503 if the deployment runs without a configured engine.

Schema **evolution** (per-snapshot column diffs, PRD view 5) is a
separate slice and will land at its own endpoint (e.g. `/schema/
evolution`) once stable column IDs from the direct-metadata-read
path are available.

### 4.5 Maintenance debt (PRD view 4)

Cross-table, scoped by catalog or namespace.

```
GET /api/v1/catalogs/{catalog-id}/debt?top=50
GET /api/v1/catalogs/{catalog-id}/namespaces/{path}/debt?top=50
```

Mirrors `lakeview.views/debt-view`:

```json
{
  "tables": [
    {"table-ref": {...}, "score": 32,
     "components": {"small-files": {...}, "manifest-bloat": {...},
                    "delete-burden": {...}, "storage-bloat": {...}}}
  ],
  "summary": {
    "small-files":   {"label": "small-file accumulation",
                      "total": 145823, "tables": 18},
    "delete-burden": {"label": "delete-file ratio",
                      "total": 612, "tables": 4},
    "storage-bloat": {"label": "snapshot/time-travel bloat",
                      "total": 1740012345678, "tables": 9},
    "manifest-bloat":{"label": "manifest fragmentation",
                      "total": 91234, "tables": 12}
  },
  "by-axis": {
    "small-files":   [{"table-ref": {...}, "magnitude": 8120,
                       "component": {"score": 35, "ratio": 0.65,
                                     "small-files": 8120,
                                     "total-files": 12450}}]
  },
  "recommendations": [
    {"table-ref": {...}, "score": 32,
     "actions": [
       {"axis": "small-files",
        "label": "small-file accumulation",
        "action": "Compact small data files (rewrite-data-files target-size 128MB).",
        "score": 35}
     ]}
  ]
}
```

`magnitude` is per-axis and NOT a [0,1] ratio: it is a raw debt
quantum whose unit depends on the axis - a count for `small-files`
(small-file count) and `delete-burden` (delete-file count), a byte
delta for `storage-bloat` (`all-referenced-bytes - current-bytes`),
and a manifest-count-weighted gap from the 1000-files-per-manifest
target for `manifest-bloat`. Sort orders are comparable within an
axis but not across axes.

`recommendations[].actions` is a vector (length 0 or 1 in v1) of
`{axis, label, action, score}` maps - the worst component for the
table plus the canonical maintenance action that addresses it. Tables
already at full health on every axis return an empty `actions` vector.

`top` is a UI trimming knob for `:tables` only; `:summary` and
`:by-axis` are computed over the full set so totals stay accurate.
Per-axis `:by-axis` lists are themselves trimmed by the server's
`top-n` (default 10, not exposed as a query param in v1).

`summary.<axis>.total` is in the axis' native unit and is comparable
to the magnitudes inside `by-axis.<axis>` for that same axis - sums
of those magnitudes match per-axis totals. The unit changes per axis
(see the `magnitude` note below); the UI is responsible for rendering
"145,823 small files" vs "1.7 TB time-travel bloat".

## 5. Scans

Scans are the operation that polls a catalog's tables through the
configured engine to refresh cached views.

### 5.1 Trigger a scan

```
POST /api/v1/catalogs/{catalog-id}/scans       (operator)
```

Body (all optional):

```json
{
  "scope": "catalog",                  // catalog | namespace | tables
  "namespace": ["analytics"],          // required if scope=namespace
  "tables": [{"schema": "analytics", "table": "events"}],
  "acquisition-mode": "query-engine"   // see persistence schema; v1 only mode
}
```

Returns 202 with a scan record:

```json
{"scan-id": "01HZX...", "state": "queued", "submitted-at": "..."}
```

### 5.2 Scan status

```
GET /api/v1/catalogs/{catalog-id}/scans/{scan-id}
```

```json
{
  "scan-id": "01HZX...",
  "state": "running",         // queued | running | succeeded | failed | partial
  "submitted-at": "...",
  "started-at": "...",
  "finished-at": null,
  "tables-total": 320,
  "tables-completed": 142,
  "errors": [{"table-ref": {...}, "type": "engine-unavailable", "detail": "..."}]
}
```

### 5.3 List recent scans

```
GET /api/v1/catalogs/{catalog-id}/scans?state=failed&limit=20
```

## 6. Findings

A finding is a derived alert (e.g. "table X dropped below health-score
50"). v1 surfaces findings as a read-only stream; remediation actions
land in v3+.

### 6.1 List findings

```
GET /api/v1/findings?status=open&severity=warning,critical&limit=100
```

```json
{
  "items": [
    {
      "id": "01HZX...",
      "table-ref": {...},
      "rule": "health-score-drop",
      "severity": "warning",
      "status": "open",
      "first-seen": "2026-04-29T10:00:00Z",
      "last-seen": "2026-04-30T13:55:00Z",
      "context": {"score-now": 42, "score-prev": 71}
    }
  ]
}
```

### 6.2 Acknowledge a finding

```
POST /api/v1/findings/{id}/ack       (operator)
```

```json
{"note": "tracked in JIRA-1234"}
```

## 7. Streaming integration (Kpow / Flex)

Bidirectional links per DESIGN.md §7.6. Two endpoints serve the
machine-to-machine path; the matching pair lives in Kpow.

### 7.1 Lookup tables for a Kafka topic

```
GET /api/v1/integrations/kpow/tables-for-topic?topic={topic}&cluster-id={id}
```

Returns table-refs that are written from the given topic, derived from
Iceberg snapshot summaries (`engine-name`, sink connector ids) plus
explicit registration metadata.

### 7.2 Lookup topics for a table

```
GET /api/v1/integrations/kpow/topics-for-table?catalog={c}&schema={s}&table={t}
```

Returns Kafka topic identifiers, queried back from Kpow over its REST
API. LakeView caches the response with a short TTL (default 60s).

## 8. Forward compatibility

The v1 contract reserves namespace for v2 and v3 work without breaking
existing consumers.

### 8.1 v2 — direct metadata read (DESIGN.md Option 1)

- `acquisition-mode` on scan triggers will accept `direct-metadata`.
- Schema view will gain `column-history` populated from Iceberg Java
  `loadTable`, alongside the existing `schema-ids` list.
- A new endpoint `/api/v1/catalogs/{id}/tables/{schema}.{table}/orphans`
  ships when v2 lands; clients should treat 404 as "not yet enabled".

### 8.2 v3 — MetricsReporter ingestion (DESIGN.md Option 3)

- Inbound: `POST /api/v1/ingest/metrics-reports` accepts batched scan
  and commit reports. Authenticated with an HMAC-signed reporter-key
  scoped to a single tenant.
- Outbound: views become near-real-time; `committed-at` on view
  responses tracks the latest report rather than the last poll.
- `acquisition-mode` accepts `metrics-reporter`. When set, polling for
  the scoped tables stops automatically.

### 8.3 Deprecation policy

- Field removals require a 6-month deprecation window with `Sunset`
  response headers.
- Field additions are non-breaking and ship in v1.
- Behavior changes that alter response shape require a new major
  version path.

## 9. Open questions

- Webhooks for findings: push to Slack/PagerDuty/email directly, or
  only via Kpow's existing notification rail? The latter avoids
  duplicating notification config; the former keeps LakeView usable
  standalone.
- Bulk view endpoints: should `health` and `storage` accept a list of
  table-refs in a single request to reduce round-trips for the fleet
  dashboard, or rely on the cross-table `debt` endpoint as the
  aggregate surface?
- OpenAPI 3.1 generation: hand-written spec versus generated from
  Clojure schemas (Malli or spec). Hand-written is faster to ship; a
  generated spec stays honest. v1 ships hand-written, v2 reconsiders.
