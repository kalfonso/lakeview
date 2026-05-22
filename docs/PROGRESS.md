# LakeView - Progress Tracker

**Last updated:** May 2026  
**Branch:** `main`

---

## Completed

### Infrastructure and Setup

| Issue | Description |
| :-- | :-- |
| #1 | CI: GitHub Actions test workflow + PR template |
| #2 | Persistence: initial PostgreSQL migration schema |
| #3 | Docs: REST API specification (`docs/API.md`) |
| #41 | Test fixture: docker-compose Iceberg lakehouse for integration tests |
| #42 | Deps: wire core JVM deps (Iceberg, PostgreSQL, REST server) |
| #67 | Container: multi-stage Docker image, uberjar build, bootstrap system, Postgres compose service |

### Catalog Adapters and Data Access

| Issue | Description |
| :-- | :-- |
| #35 | Iceberg REST catalog adapter (`lakeview.catalog.rest`) |
| #47 | AWS Glue catalog adapter (`lakeview.catalog.glue`) |
| #90 | **Drop Trino; route every view through the Iceberg Java SDK** (DESIGN.md Option 1). Removed `lakeview.engine` protocol and all Trino SQL paths. Every operational view now derives from `compute-table-stats` manifest walk. |

### Core Analytics and Scanning

| Issue | Description |
| :-- | :-- |
| early | Initial health scoring (0-100 composite), maintenance debt ranker, timeline analytics, schema-diff modules |
| #38 | Persistence: `LAKEVIEW_AUTO_MIGRATE` toggle, operator CLI, rollback round-trip acceptance test |
| #55 | Timeline scan: isolated advisory lock, `upsert-snapshots!`, `read-recent-snapshots`, `/timeline` endpoint, fan-out in system bootstrap |
| #60 | Scan cadence: per-table and per-catalog interval overrides; `audit_events` table and recording middleware |
| #74 | 30-day trend panel: `/trend` endpoint, time-series persistence with bucketing, sparkline UI |
| #94 | **Drop 0-100 composite health score.** Replaced with per-axis findings (`:ok` / `:watch` / `:act`) each carrying a headline, detail, and raw metric map. Scale-aware small-files rule added. |

### Operational Views (PRD views 1-5)

| Issue | View | Description |
| :-- | :-- | :-- |
| early + #94 | Health (view 1) | `assess-table`: small-files, delete-burden, manifest-bloat, storage-bloat findings |
| #55 | Timeline (view 2) | Snapshot history scan, persist, `/timeline` endpoint with summary analytics |
| #79 | Storage (view 3) | `/storage` endpoint: current vs all-referenced bytes, time-travel bytes, partition table, file-format breakdown |
| early | Debt analytics (view 4) | `debt.clj`: `rank-by-axis`, `summarize`, `recommend` - fully implemented as pure functions |
| #81 + #85 | Schema current state (view 5) | `/schema` endpoint, field list via Iceberg Java SDK (not Trino), one-level type rendering |
| #97 | Schema evolution (view 5) | `/schema/history` endpoint, schema evolution tab, `evolve_demo_schema` fixture script |

### UI Panels

| Issue | Panel | Description |
| :-- | :-- | :-- |
| #40 | Health | ClojureScript Health tab, slice 1 |
| #69 | Health | Auto-refresh + last-refreshed indicator |
| #71 | Health | Refactor to match mockup app shell; delete-burden affordance fix |
| #74 | Trend | 30-day sparklines under the Health tab |
| #79 | Storage | Retention, format breakdown, partition table |
| #81 | Schema | Live field list with filter |
| #86 | Snapshots | Full snapshot list with click-to-detail stat card |
| #87 | Sidebar | Expandable catalog -> namespace -> table tree |
| #92 | All | Move inline UI JS into shadow-cljs bundle |
| #97 | Schema evolution | Schema history timeline tab |

### Fixes and Docs

| Issue | Description |
| :-- | :-- |
| #59 | Code audit: medium + low security/quality findings addressed |
| #83 + #85 | Iceberg converter: wrap Avro record under `value`; map `varbinary` to `binary`; rewrite Trino `row(...)` to Iceberg `struct<...>` |
| #20 | IAM and grant reference scripts per engine |
| #26 | DuckDB connector review: deferred from v1 (metadata-view gap analysis in `docs/connector-duckdb-review.md`) |

---

## Partially Done (backend complete, API or UI missing)

| Area | Backend | API endpoint | UI panel |
| :-- | :-- | :-- | :-- |
| Maintenance debt (view 4) | `lakeview.debt/analyze` fully implemented | No `/debt` route in `lakeview.api` | No panel file |

---

## Remaining v1 Scope

These items are in the PRD as v1 deliverables but are not yet shipped.

### Maintenance Debt View (PRD view 4)

- Wire `/api/v1/catalogs/{id}/debt` and `/api/v1/catalogs/{id}/namespaces/{path}/debt` routes in `lakeview.api` (backend logic in `lakeview.debt` is ready)
- Build the Maintenance Debt UI panel

### Admin and Management API

The API spec (`docs/API.md` §2) defines these endpoints; none are implemented:

- `POST /api/v1/catalogs` - register a catalog via API (currently catalog registration is bootstrap-only)
- `POST /api/v1/engines` - register an engine (deferred, no engine path in v1)
- `GET/POST /api/v1/catalogs/{id}/scans` - scan trigger and status polling
- `GET /api/v1/engines`

### Findings Stream

- `GET /api/v1/findings` - derived alert list (not implemented)
- `POST /api/v1/findings/{id}/ack` - operator acknowledgement (not implemented)

### Auth and Multi-Tenancy

- Bearer token auth is a dev stub; OIDC/SSO enforcement is not wired
- Multi-tenancy: `tenant-id` is present in the persistence schema but not enforced at the API layer
- Role enforcement (`viewer` / `operator` / `admin`) not implemented beyond the single dev token

### Additional Catalog Adapters

- Polaris
- Nessie
- Unity Catalog (Databricks-hosted and OSS)

### Streaming Correlation (Kpow / Flex)

- `GET /api/v1/integrations/kpow/tables-for-topic`
- `GET /api/v1/integrations/kpow/topics-for-table`
- Bidirectional enrichment: Iceberg table views with upstream Kafka topic and Flink job context

### Deployment

- AWS Marketplace listing
- Helm chart

---

## v2+ Roadmap (out of v1 scope)

| Item | Notes |
| :-- | :-- |
| MetricsReporter integration | Push-based ingestion from Iceberg-writing engines (Spark, Flink, Kafka Connect). Requires reporter SDK + `POST /api/v1/ingest/metrics-reports` endpoint. |
| Query-engine polling (optional path) | Trino, Athena, Snowflake adapters for customers who prefer not to grant storage-prefix access. Metric contract is already engine-agnostic. |
| Orphan file detection | Requires manifest walk + storage prefix listing; only possible via direct metadata read (Option 1). |
| Dollar-cost attribution | Storage view 3 surfaces bytes only; pricing/billing-API integration deferred. |
| File compression-codec breakdown | Requires reading file footers; not exposed in Iceberg metadata views. |
| Puffin / column statistics observability | Statistics staleness surfaced as a finding axis in v2+. |
| Schema evolution full per-column diffs | `schema_diff.clj` module exists; producing diffs from real Iceberg metadata is a v2 concern. |
| Maintenance execution | Compaction, snapshot expiry, orphan cleanup. Optional Amoro integration as backend. |
| Cross-region Postgres replication / HA | RPO/RTO not committed in v1; backup/restore is customer-managed. |
| Databricks SQL connector | Deferred from v1; lands alongside Unity Catalog adapter. |
