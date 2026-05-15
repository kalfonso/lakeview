# Iceberg Observability Product — Design Document

**Status:** Draft for internal review   
**Author:** @ksague   
**Last updated:** April 2026   
**Audience:** FactorHouse engineering and leadership

## Context

FactorHouse ships Kpow (Kafka observability) and Flex (Flink observability), both targeting platform engineering teams running streaming infrastructure in production. The natural extension of this product family is observability for the lakehouse layer that streaming pipelines feed into. Apache Iceberg is the dominant open table format and is increasingly the destination for Kafka and Flink workloads.

This document explores design options for a third FactorHouse product — working name **LakeView** — that gives platform engineers operational visibility into their Iceberg lakehouse. It surveys existing open source and commercial options, lays out architectural alternatives with trade-offs, and proposes a phased implementation approach.

## Goals

* Design LakeView MVP features  
* Governed access to LakeHouse data  
* Maintain FactorHouse's deployment philosophy: self-hosted, customer controls their data.

## Non Goals

* Provide a query editor: this can be considered further down the track. A viable option to avoid access to third-party systems to query the data.  
* Implement a general data observability tool: though it can evolve to this in later iterations.  
* Offer DeltaLake/Hudi metadata observability: can be added later on depending on clients’ needs.

## 

## Landscape analysis

### Target user and buyer

Same as Kpow: data platform engineering teams and data platform leads at companies running Iceberg in production, typically fed from Kafka/Flink. Buyer is Head of Data Platform, VP Engineering, or CTO at companies in the $100M–$2B revenue range.

### Open source options

**Nimtable.** Apache 2.0, backed by RisingWave Labs. Web UI and REST API for browsing Iceberg catalogs (REST, Glue, S3 Tables, JDBC), inspecting schemas/snapshots/manifests, running ad-hoc SQL queries. Can serve as a REST catalog endpoint. Active development, \~1 year old. Stack is TypeScript/React frontend, Java/Kotlin backend. Closest direct comparison to what we'd build. Not aligned with FactorHouse's Clojure stack; using it as a foundation would create a stack mismatch and force us into a "fork of Nimtable" positioning that's hard to differentiate or charge enterprise prices for.

**Apache Amoro (incubating).** Lakehouse management system focused on automated maintenance — file compaction, expiration, deduplication. Architecture centers on Amoro Management Service (AMS) plus distributed Optimizer workers. Java-based. Claimed 10x performance over Iceberg's Spark RewriteFiles procedure. Strong as a *maintenance backend* but not as a UI/observability *foundation*. Worth supporting as an optional pluggable maintenance executor alongside the maintenance-execution phase (see roadmap); not a foundation for v1.

**OLake.** Go-based ingestion and CDC platform replicating databases into Iceberg. Adjacent to our space, not directly competitive. Their roadmap mentions "upcoming table observability and optimization features" but it isn't shipped today. Worth tracking as a potential partner or as a competitive signal in adjacent territory.

### Commercial options

**Generic data observability vendors.** Sifflet, Monte Carlo, Acceldata are extending into Iceberg-aware observability but retrofitting row-level data quality frameworks onto a format whose distinctive failure modes are metadata-level. SaaS-first deployment models are a hard sell to enterprise security teams. Heavy footprint relative to a focused operational tool.

**Cloud-native lakehouse tooling.** AWS Glue auto-optimize, Snowflake-managed Iceberg, Databricks Unity, Cloudera Lakehouse Optimizer all offer built-in maintenance and observability — but each is tied to its own catalog/compute platform. The cross-catalog enterprise reality (Iceberg in Glue, queried by Snowflake, transformed by Databricks) is unaddressed.

**Streaming vendors with Iceberg ingestion.** Confluent Tableflow, Redpanda Iceberg Topics, AutoMQ Table Topics, Aiven's Iceberg Topics. These are competitors to FactorHouse's customer base in adjacent territory but focused on the *ingest* side; the *operations* side post-ingestion remains under-served.

### Industry Gap

Cross-catalog operational visibility for Iceberg, integrated with the streaming context that produced the data (Kafka, Apache Flink, Apache Spark), with strong security Governance. No existing tool solves all three.

## Design

The central architectural question is *how the product learns about the state of customer Iceberg tables*. This decision drives the security design, deployment model, engineering cost, and feature coverage. There are four viable options, each with trade-offs.

### Option 1 — Direct metadata reading via Iceberg library

Product uses the Iceberg Java library to load tables from configured catalogs and walk metadata files (metadata.json, manifest lists, manifests, Puffin) directly from object storage.

**Pros**

* Most complete coverage: every metadata-level fact is accessible.  
* Independent of customer query engines; works even if no engine is running.  
* Catches metadata-level issues that queries cannot (orphan files, manifest bloat, catalog vs storage drift). (This is something [SiffletData](https://www.siffletdata.com/blog/iceberg-observability) provides)  
* Iceberg Java library handles spec versions (v1, v2, v3) and storage backends.  
* Can support strict storage-prefix IAM where data files are explicitly denied.

**Cons**

* Requires storage credentials (S3, GCS, ADLS, R2) plus catalog credentials.  
* More security review surface: customer must trust product with metadata-file read access.  
* Object storage egress costs at scale (potentially cross-AZ, cross-region, cross-cloud).  
* Metadata file parsing is heavier than SQL queries (large manifests on big tables).  
* Higher engineering complexity per storage backend.

**Viability:** High for customers willing to grant metadata-prefix storage access. Lower for highly regulated customers without prefix-level IAM discipline.

### Option 2 — Polling Iceberg metadata views via query engines

Product connects to a customer query engine (Trino, Athena, Spark, Snowflake, Databricks SQL) and runs SQL against Iceberg metadata tables (`$files`, `$snapshots`, `$manifests`, `$partitions`, `$history`, `$metadata_log_entries`, `$refs`).

**Pros**

* No direct storage access required; the query engine handles file reads.  
* No spec-version handling required; engine handles v1/v2/v3 transparently.  
* No storage backend handling required; engine handles S3/GCS/ADLS/R2 transparently.  
* Cleanest catalog adapter design: adapters only need discovery, not metadata parsing.  
* Most enterprises already have a query engine they'd point us at; trivial onboarding.  
* 70–80% of operational insights are answerable via metadata tables.

**Cons**

* Per-engine SQL dialect quirks; coverage of metadata tables varies by engine.  
* Cannot detect orphan files (queries only see metadata-referenced files by definition).  
* Cannot detect catalog vs storage drift.  
* Limited Puffin/statistics file forensics.  
* Schema evolution history is shallow: engines expose current schema well, history poorly.  
* Query execution costs (Athena per-TB-scanned, Snowflake per-credit) accrue on customer side.  
* Engine-level RBAC must be configured to allow metadata views without data SELECT: requires Catalog or engine specific support.

**Viability:** High. This is the approach taken by AWS for monitoring Glue-cataloged Iceberg tables and is well-supported across major engines.

### Option 3 — Iceberg MetricsReporter integration

Customer configures a FactorHouse-provided `MetricsReporter` implementation in their Iceberg-writing engines (Kafka Connect, Spark, Flink, Trino, custom apps). Reporter sends scan and commit reports to the product over HTTPS as operations happen.

**Pros**

* Best option for security: product never reads customer data or metadata; events are pushed to LakeView.  
* Real-time event stream of scans and commits, no polling.  
* No catalog or storage credentials required for customers.  
* Reports include rich context: table name, snapshot id, operation type, file/record/byte deltas, engine info.

**Cons**

* Iceberg core API supports the interface but engine emission varies. Spark and Flink Iceberg sinks support it well; managed Snowflake Iceberg writes don't expose external reporters; Databricks-managed writes don't either.  
* Customers must configure the reporter in every engine that writes to Iceberg; coverage gaps possible.  
* Cold tables (no recent activity) are invisible until something happens.  
* No baseline state: first commit report shows the delta, not the prior full state.  
* Schema and partition spec details are thin in reports (schema id only, not the schema itself).  
* The catalog property `metrics-reporter-impl` accepts a single class; supporting alongside customer's existing `LoggingMetricsReporter` requires a composite reporter pattern.  
* Reporters were introduced in Iceberg 1.2; older deployments lack support.  
* No `MaintenanceReport` type today: compaction/expiry detail is partially captured in commit reports.  
* Initial onboarding is slow: product appears empty until traffic flows.

**Viability:** High for the security story, medium for coverage. Best as one signal among several rather than the sole signal.

### Option 4 — Hybrid

Combine multiple acquisition methods, letting customers choose their tier based on security design and feature coverage requirements.

**Pros**

* Customers self-select per their constraints.  
* Best security story possible (Option 3 mode) for high-compliance customers.  
* Best coverage possible (Options 1+2+3) for customers willing to grant access.  
* Differentiated commercial position: no competitor offers this flexibility.

**Cons**

* Highest engineering complexity: multiple ingestion paths to build and maintain.  
* More UI surface to communicate which mode covers which views.  
* Documentation burden multiplies.

**Viability:** High as the long-term architecture. Risky as the v1 scope.

## Recommendation: Option 1 (direct metadata read) -- post-#90 update

The v1 implementation initially shipped on **Option 2** (polling metadata
views via Trino) for fastest time-to-functional. Issue #90 (May 2026)
re-platformed the entire read path onto **Option 1 (direct metadata
read via the Iceberg Java SDK)**. Trino is gone from the runtime stack.

### Why the switch

* **Removes the brittle dependency.** Storage was the only view that
  required Trino; it was the only panel that broke when the Trino
  container OOM'd or was reachable from a different network than the
  catalog. With Option 1 every panel reads through one code path.
* **One source of truth.** Health, storage, timeline, schema and
  snapshots now all derive from the same `compute-table-stats`
  manifest walk. There are no per-engine SQL dialect quirks to keep
  in sync.
* **No engine-side RBAC story to wire.** Customers grant LakeView
  access to the catalog (REST/Glue) + storage metadata prefix; nothing
  on a query engine needs special scoping.
* **The Option-2 gaps that motivated v3 (orphan detection, manifest
  forensics, catalog/storage drift) are now in scope.** They only need
  manifest reads, which we already do.

### Phased roadmap (revised)

**v1 (shipped): Iceberg Java SDK direct metadata read.** REST + Glue
catalog adapters; every operational view derived from
`compute-table-stats`. No query engine in the path.

**v2: MetricsReporter integration.** Ship reporter SDK, ingest endpoint,
event-sourced enrichment on top of the periodic manifest walk. Real-time
activity layer for customers running Iceberg-writing engines
(Spark/Flink/Kafka Connect) that support `MetricsReporter`.

**v2+: query-engine polling (optional secondary path).** For customers
who want to avoid granting LakeView S3 metadata-prefix access, expose
a Trino/Athena/Snowflake adapter that runs the same metric shape
against `$files`/`$snapshots`/`$manifests`. The metric contract is
already engine-agnostic.

**v3+: Maintenance execution.** Optional Amoro integration as a
backend; native maintenance for customers not running Amoro.

---

## Technical architecture

### Stack

* **Backend:** Clojure on JVM. Direct interop with Iceberg Java library for catalog discovery and table loading.  
* **Frontend:** ClojureScript with Reagent/re-frame, reusing Kpow component library.  
* **Persistence:** PostgreSQL.  
* **API:** Pedestal or Reitit \+ Jetty, REST conventions matching Kpow.  
* **Auth:** Shared with Kpow where possible; SSO/OIDC for enterprise.  
* **Deployment:** Docker, Helm chart, AWS Marketplace AMI.

### Components

* **Catalog adapters** (Clojure protocol): per-catalog implementations wrapping Iceberg Java `Catalog` subclasses. The protocol is the single read surface: discovery (namespaces/tables), metadata pointer (`load-table-metadata`), schema (`load-table-schema`, `load-table-schema-json`), snapshot history (`list-snapshots`), and the operational metrics bundle (`compute-table-stats`, which walks manifests + data files for files/bytes/partitions/formats/manifests stats).
* **Scanner/scheduler:** `core.async`\-based orchestration. Adaptive polling per table based on activity. Bounded concurrency. PostgreSQL advisory locks for cross-replica coordination.  
* **Metadata store:** PostgreSQL schema covering catalogs, namespaces, tables, snapshots, schemas, manifests, partition specs, scan runs, derived metrics time-series, findings.  
* **Analytics engine:** Pure Clojure functions deriving per-axis health findings (`:ok` / `:watch` / `:act`), debt rankings, drift detection from raw metadata. Async post-scan computation. (Pre-#94 this produced a 0-100 composite score; that path is gone -- see `lakeview.health/assess-table`.)  
* **REST API \+ UI:** Thin layer over derived metrics. Five views as React components on Kpow's design system.  
* **Kpow/Flex integration:** Bidirectional with Kpow/Flex. For Iceberg tables backing Kafka topics or ingested via Apache Flink. See "Streaming integration" below.

### Metadata reference (Iceberg Java SDK + reference SQL for the future v2+ engine path)

Issue #90 moved every operational view onto the Iceberg Java SDK; the
runtime no longer issues SQL. The reference SQL below is preserved
for the future v2+ optional engine path (Trino/Athena/Snowflake)
documented in the roadmap, and as a readable spec of what each metric
means. The reference dialect is Trino.

**Table health -- data files (per table):**

Covers the small-file, total-size, and partition-count axes of the
table-health findings. Restricted to `content = 0` (data files);
delete files are queried separately below to feed the delete-burden
finding.

| SELECT  COUNT(\*) AS total\_files,  COALESCE(SUM(file\_size\_in\_bytes), 0) AS total\_bytes,  COALESCE(AVG(file\_size\_in\_bytes), 0) AS avg\_file\_size,  COALESCE(APPROX\_PERCENTILE(file\_size\_in\_bytes, 0.5), 0) AS p50\_file\_size,  SUM(CASE WHEN file\_size\_in\_bytes \< 33554432 THEN 1 ELSE 0 END) AS small\_files,  SUM(CASE WHEN file\_size\_in\_bytes \< 33554432 THEN file\_size\_in\_bytes ELSE 0 END) AS small\_file\_bytes,  COUNT(DISTINCT partition) AS partition\_countFROM \<catalog\>.\<schema\>.\<table\>$filesWHERE content \= 0; |
| :---- |

**Delete file burden (per table):**

PRD view 1 names "delete file burden" as a health-score component.
Iceberg `$files.content` is an enum: `0` = data file, `1` = positional
delete file, `2` = equality delete file. Delete files are an Iceberg
v2 spec feature; v1 tables return zero rows from the query below.
Engines without v2 support (rare in v1's connector list) raise on
`content > 0`; the adapter coerces the result to zero in that case
rather than failing the scan.

The delete-burden finding (see `lakeview.health/delete-burden-finding`)
binds to `delete_files / GREATEST(data_files, 1)`:
ratio < 0.05 -> `:ok`, 0.05 - 0.2 -> `:watch`, >= 0.2 -> `:act`.
Bytes and record counts are surfaced in the UI tooltip but do not
enter the severity calculation.

| SELECT  COUNT(\*) AS delete\_files,  COALESCE(SUM(record\_count), 0) AS delete\_records,  COALESCE(SUM(file\_size\_in\_bytes), 0) AS delete\_bytes,  SUM(CASE WHEN content \= 1 THEN 1 ELSE 0 END) AS positional\_delete\_files,  SUM(CASE WHEN content \= 2 THEN 1 ELSE 0 END) AS equality\_delete\_filesFROM \<catalog\>.\<schema\>.\<table\>$filesWHERE content \> 0; |
| :---- |

**Snapshot timeline:**

| SELECT snapshot\_id, parent\_id, committed\_at, operation,       summary\['added-data-files'\] AS files\_added,       summary\['deleted-data-files'\] AS files\_deleted,       summary\['total-files-size'\] AS total\_bytes\_after,       summary\['engine-name'\] AS engineFROM \<catalog\>.\<schema\>.\<table\>$snapshotsWHERE committed\_at \> CURRENT\_TIMESTAMP \- INTERVAL '30' DAYORDER BY committed\_at DESC; |
| :---- |

**Storage breakdown:**

\-- Current snapshot

| SELECT SUM(file\_size\_in\_bytes) AS current\_bytes FROM \<table\>$files; |
| :---- |

\-- All retained data files including historical snapshots (Trino: $all\_files; filter to data files via content = 0)

| SELECT SUM(file\_size\_in\_bytes) AS all\_referenced\_bytes,       COUNT(DISTINCT snapshot\_id) AS snapshot\_countFROM \<table\>$all\_filesWHERE content = 0; |
| :---- |

**Per-partition cost:**

| SELECT partition,       SUM(file\_size\_in\_bytes) AS partition\_bytes,       SUM(record\_count) AS partition\_records,       COUNT(\*) AS partition\_filesFROM \<table\>$filesGROUP BY partitionORDER BY partition\_bytes DESC LIMIT 100; |
| :---- |

**Manifest health:**

| SELECT COUNT(\*) AS manifest\_count,       SUM(length) AS total\_manifest\_bytes,       AVG(added\_data\_files\_count \+ existing\_data\_files\_count) AS avg\_files\_per\_manifestFROM \<table\>$manifests; |
| :---- |


**File format breakdown:**

| SELECT file\_format, COUNT(\*) AS files, SUM(file\_size\_in\_bytes) AS bytesFROM \<catalog\>.\<schema\>.\<table\>$filesWHERE content = 0GROUP BY file\_format; |
| :---- |

Note: compression detection requires reading file footers (out of v1 scope). The metrics columns on `$files` expose per-column sizes but not codec.

**Schema evolution (partial via metadata views; complete via Iceberg Java library):**

| SELECT schema\_id, MIN(committed\_at) AS first\_seen FROM \<table\>$snapshots GROUP BY schema\_id ORDER BY first\_seen; |
| :---- |

Then resolve schema details via `loadTable` for full diff.

#### Schema tab display contract (current state)

The Schema tab loads the table through the catalog adapter (Iceberg Java
library) rather than the query engine, so the field list and types come
straight from `Table.schema()`. The rendering rule is **one level deep**:

- Top-level field rows: `{:id :name :type :required? :doc}`. `:id` is
  Iceberg's stable column id; it survives renames.
- The `:type` string expands exactly one level:
  - Primitive (`string`, `binary`, `int`, `long`, `timestamptz`, ...):
    Iceberg's own `toString()`.
  - Struct: `struct<name type, ...>` listing the immediate child fields
    and each child's compact type.
  - List: `list<elementType>`.
  - Map: `map<keyType, valueType>`.
- Inside a struct/list/map, any further nested complex type collapses to
  a bare keyword (`struct`, `list`, `map`). The UI is a scannable
  overview, not a recursive tree -- the goal is for `kafka_metadata`,
  `archival_metadata`, and `value` to read at a glance as
  `struct<field1 type1, ..., fieldn typen>` without dumping the whole
  shape of every nested object inline.

A "View JSON" link on the tab fetches the full Iceberg-native schema
JSON (`SchemaParser.toJson(schema)`) via a separate endpoint and shows
it in a modal popup. That path carries the complete recursive shape and
every stable id, so operators auditing schema evolution or chasing a
column id can still pull the canonical form on demand without crowding
the default view.

**Engine coverage note.** The reference SQL above runs as-written on
engines that expose Spark-style metadata namespaces (Trino, Athena, Spark,
Snowflake INFORMATION\_SCHEMA, Databricks SQL). v1 ships adapters for
Trino (reference dialect), Athena, Snowflake, and Spark only; Databricks
SQL is deferred to v2 to land alongside direct-metadata-read mode and
proper Unity Catalog acceptance coverage. DuckDB does not currently
expose `<table>$<view>` metadata views; its iceberg extension surfaces
only `iceberg_metadata()` and `iceberg_snapshots()` table-valued
functions, neither of which projects `file_size_in_bytes`, the partition
tuple, snapshot `summary` map, or `schema_id`. DuckDB is therefore
deferred from the v1 connector list -- see `docs/connector-duckdb-review.md`
for the gap analysis.

### 7.4 RBAC for product access to metadata views

Per-engine reference grants documented in onboarding docs. Pattern: customer creates a dedicated database role/user, grants `SELECT` on metadata views only, denies `SELECT` on base tables. Where engines do not natively support this distinction at the metadata-view level, customers either grant base-table SELECT (broader access) or use direct-metadata-read mode in v3.

Reference grant patterns to document (v1 connectors):

* Trino with Ranger/OPA: policy excluding base-table SELECT, allowing metadata-table SELECT.  
* Snowflake: grants on `INFORMATION_SCHEMA.ICEBERG_*` views, deny on base tables.  
* Apache Spark / Athena: catalog-level grants per Glue/Unity model.

Databricks SQL (USE CATALOG/SCHEMA \+ BROWSE, no SELECT on tables) is the
cleanest native metadata-vs-data DCL split in the ecosystem; the grant
pattern is documented when the v2 Databricks SQL connector lands.

### Internal RBAC

Mirror Kpow's tenancy and role model. Three baseline roles: viewer (read-only views), operator (scans, alerts), admin (catalog management, credentials, users). Multi-tenancy restricting which catalogs/tables a user can see, matching Kpow's controls.

### Streaming integration

When Kpow is present in the same deployment, exchange APIs:

- LakeView calls Kpow: "for this Iceberg table location, which Kafka topics write to it?" (via configured connectors and Flink job metadata in Flex).  
- Kpow calls LakeView: "for this Kafka topic, which Iceberg tables consume from it?" (via reverse mapping).

Bidirectional integration via published APIs rather than embedded UI components — products remain independently deployable but deeply coordinated when co-deployed.

## 8\. Concurrent ecosystem work

Two parallel efforts strengthen the product's long-term position.

### 8.1 Iceberg spec proposal: standardized metadata privileges

Propose an extension to the Iceberg REST Catalog spec standardizing a `READ_METADATA` privilege distinct from `READ_DATA`, plus a capability discovery endpoint and scoped credential vending. Goals: portable security contract for metadata-consuming tools, cleaner enterprise IAM story, foundation for v3 direct-metadata-read mode.

Tier 1 (privilege identifiers) and Tier 2 (capability discovery \+ scoped credentials) only; defer richer access control to engines and governance tools.

Engagement plan: community discussion thread → design document → spec PR with reference implementation. Recruit co-authors from Polaris, Snowflake, and one enterprise user. Expected timeline 6–12 months from first thread to acceptance.

### 8.2 MetricsReporter spec extensions

Engage upstream on:

- Standardizing a `CompositeMetricsReporter` pattern in Iceberg core for clean coexistence with customer's existing reporters.  
- Proposing a `MaintenanceReport` type for compaction/expiry/cleanup operations.  
- Possibly a periodic `TableStateReport` for cold-table coverage.

These benefit the v2 reporter integration and improve the ecosystem.

---

## 9\. Risks and mitigations

| Risk | Likelihood | Impact | Mitigation |
| :---- | :---- | :---- | :---- |
| Per-engine SQL dialect quirks slow query connector development | High | Medium | Trino-first, rigorous adapter test suites against real engine instances |
| Customer query execution costs surprise customers | Medium | Medium | Expose projected scan cost in UI before commitments; default conservative scan intervals |
| Engine-level metadata-view RBAC gaps force broader grants | Medium | High | Document patterns per engine; offer direct-metadata-read in v3 for strict customers |
| RisingWave accelerates Nimtable into our space | Medium | Medium | Differentiate on FactorHouse integration, enterprise polish, security posture |
| Cloud-native tools (AWS Glue, Snowflake) absorb the category | Medium | High | Cross-catalog and streaming-correlation moats; no single cloud vendor offers this |
| Iceberg spec velocity (v3 features) outpaces our coverage | High | Low | Lean on Iceberg Java library; spec evolution lands in library before our integration |
| RBAC spec proposal stalls or fails | Medium | Low | v1 doesn't depend on it; product works regardless |
| Customer base for full v1 is smaller than expected | Low | High | Validate via customer discovery in first 30 days post-hire |

## Open questions

- Naming. "**LakeView**" is a placeholder. FactorHouse naming should be consistent with the Kpow/Flex pattern. Options: short noun, possibly geological/lake-themed, four characters preferred.  
- ~~Apache Spark vs Trino-first vs Athena-first for query connector~~ **Resolved: Trino-first**, per the components section, the risk-table mitigation, and the CLAUDE.md vertical-slice policy. Adapter order for v1: Trino (reference) -> Athena -> Snowflake -> Spark. Re-validate sequencing against design-partner customer overlap before each adapter slice.  
- Build order: v1 then v2 then v3, or interleave reporter SDK earlier for security-conscious design partners?  
- Reuse vs fork of Kpow's auth/RBAC code: is there a shared library?

## 11.1 Appendix: existing tools quick reference

| Tool | License | Stack | Primary capability | Fit as foundation |
| :---- | :---- | :---- | :---- | :---- |
| Nimtable | Apache 2.0 | TS/React \+ JVM | Catalog UI, browsing, ad-hoc SQL | No — stack mismatch |
| Apache Amoro | Apache 2.0 | Java | Automated maintenance | Optional backend in the maintenance-execution phase |
| OLake | Apache 2.0 | Go | Ingestion / CDC | Adjacent, not foundational |
| Sifflet | Commercial | SaaS | Generic data observability with Iceberg awareness | Competitor |
| Monte Carlo | Commercial | SaaS | Generic data observability | Competitor |
| Acceldata | Commercial | SaaS/hybrid | Generic data observability | Competitor |
| AWS Glue auto-optimize | Cloud-native | AWS | Glue-only Iceberg maintenance | Single-cloud limitation |
| Snowflake managed Iceberg | Cloud-native | Snowflake | Snowflake-only Iceberg ops | Single-vendor limitation |

