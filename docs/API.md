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
  to milliseconds.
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
sensitive and percent-encoded; catalogs containing dots or slashes are
rejected at registration time.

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

`kind` is one of: `trino`, `athena`, `snowflake`, `databricks-sql`,
`spark`, `duckdb`. Engine-level RBAC requirements per kind are documented
in `resources/grants/` (see `koan/iam-grants-reference`).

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

`{path}` segments are joined with `/`. Returns table-refs:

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
latest cached scan result by default (`Cache-Control` headers reflect the
scan's `committed-at`); pass `?fresh=true` to force a synchronous scan
(operator role required, may exceed normal request timeouts).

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
    "components": {
      "small-files":     {"weight": 0.4, "score": 35, "value": 0.65},
      "manifest-bloat":  {"weight": 0.2, "score": 80, "value": 40.0},
      "delete-burden":   {"weight": 0.2, "score": 70, "value": 0.0375},
      "storage-bloat":   {"weight": 0.2, "score": 50, "value": 1.49}
    }
  },
  "scan-id": "01HZX...",
  "committed-at": "2026-04-30T13:55:00Z"
}
```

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
    "per-day": [{"day": "2026-04-29", "appends": 22, "overwrites": 1, "files-delta": 220}],
    "operations": {"append": 142, "overwrite": 3, "delete": 5},
    "engines":    {"spark": 130, "flink": 20},
    "schema-transitions": [{"from": 2, "to": 3, "at": "2026-04-15T09:00:00Z"}]
  }
}
```

Note: snapshot-row keys are snake_case, matching the engine's metadata
view shape (`lakeview.sql.trino/snapshot-timeline-sql`). Summary keys are
kebab-case. This split is intentional: raw rows preserve the engine's
column names; analytics use the project's idiom.

### 4.3 Storage cost (PRD view 3)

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
  ]
}
```

### 4.4 Schema evolution (PRD view 5)

```
GET /api/v1/catalogs/{catalog-id}/tables/{schema}.{table}/schema
```

Mirrors `lakeview.views/schema-view`. Full per-schema column-level diff
requires direct-metadata reading and is deferred to v2; the v1 response
exposes the schema-id history and the current metadata pointer:

```json
{
  "table-ref": {...},
  "schema-ids": [1, 2, 3],
  "current-schema-id": 3,
  "metadata-pointer": {...}
}
```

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
    {"table-ref": {...}, "score": 32, "weakest-axis": "small-files",
     "components": {"small-files": {...}, "manifest-bloat": {...}}}
  ],
  "summary": {
    "small-files":   {"label": "small-file accumulation", "total": 412.5, "tables": 18},
    "delete-burden": {"label": "delete-file burden",      "total": 7.2,   "tables": 4},
    "storage-bloat": {"label": "time-travel storage",     "total": 2.1,   "tables": 9},
    "manifest-bloat":{"label": "manifest fragmentation",  "total": 91.0,  "tables": 12}
  },
  "by-axis": {
    "small-files":   [{"table-ref": {...}, "magnitude": 0.81, "component": {...}}]
  },
  "recommendations": [
    {"table-ref": {...}, "score": 32,
     "actions": ["compact data files", "expire old snapshots"]}
  ]
}
```

`top` trims `:tables` for the UI; `:summary` and `:by-axis` are computed
over the full set so totals stay accurate.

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
