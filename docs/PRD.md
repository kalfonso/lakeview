## Product Requirements Document (v1)

### Mission

Give platform engineering teams operational visibility into their Iceberg lakehouse, integrated with Kpow and Flex for end-to-end streaming-to-lake awareness.

### In scope (v1)

- Catalog discovery and registration: REST (Glue, Polaris, Nessie, generic), AWS Glue, Unity Catalog (Databricks-hosted and OSS).  
- Direct metadata read via the Iceberg Java SDK (DESIGN.md option 1) is the v1 data path. No customer query engine is required. Optional engine-polling adapters (Trino, Athena, Snowflake, Apache Spark) are deferred to v2+ for customers who prefer not to grant LakeView storage-prefix access. (Pre-#90 the design pinned Option 2 polling Trino; that path was removed in May 2026 -- see DESIGN.md for the why.)  
- Five operational views (see [The five views](#the-five-views) below).  
- Streaming correlation: when Kpow and Flex are present in the same network, enrich Iceberg table views with upstream Kafka topic and Flink job context.  
- REST API matching Kpow conventions.  
- RBAC and multi-tenancy per Kpow patterns.  
- Self-hosted container deployment, AWS Marketplace listing.  
- Reference IAM/grant scripts for each catalog and engine combination.

### The five views

1. **Table health.** Current snapshot file count, size distribution (5-bucket histogram), small-file ratio, delete file burden, manifest bloat. Per-axis **findings** (`:ok` / `:watch` / `:act`) each with a concrete headline and the metric that produced it. Issue #94 dropped the 0-100 composite score -- a single number obscured which axis was driving the rating, and on small tables it read as "your table is 60% broken" when the real signal was "1 file under 32 MiB". Time-series trends remain (small-files, total-files, snapshots, total-bytes).  
2. **Change timeline.** Snapshot history per table with operation type, deltas, engine info, schema id transitions. The "what happened over the weekend" view.  
3. **Storage size inventory.** Current snapshot bytes vs total referenced bytes (time-travel retention bytes), per-partition size attribution, file format breakdown. Compression-codec breakdown and dollar-cost attribution are deferred to v2+.  
4. **Maintenance debt prioritization.** Cross-table ranked list of tables most needing attention by small-file accumulation, snapshot bloat, delete file ratio, statistics staleness.  
5. **Schema evolution.** Per-table schema timeline with column additions, drops, renames (tracked via stable IDs), type changes. Foundation for v3+ contracts module.

### Out of scope (v1)

- Maintenance execution (compaction, expiry, orphan cleanup).  
- Orphan file detection.  
- Deep Puffin/statistics forensics.  
- Data contracts enforcement.  
- AI/ML insights.  
- Row-level data quality checks.  
- Dollar-cost attribution for storage (per-partition or per-table). Storage view 3 surfaces bytes only; pricing/storage-class/billing-API integration is deferred to v2+.  
- File compression-codec breakdown. The Iceberg metadata views expose `file_format` (PARQUET/ORC/AVRO) but not the codec; codec detection requires file-footer reads, deferred to v2+.

### Non-functional requirements (v1)

Numbers are design targets, not contract SLAs. They define the envelope
v1 is built and tested against; customers that exceed them get a
sizing conversation, not a degraded product.

**Scale.** A single LakeView deployment supports up to 50 catalogs,
500 namespaces, 5,000 tables, 10,000 retained snapshots per table,
and 100,000 partitions per table without horizontal scaling. Beyond
those numbers the metadata store and scan scheduler need profiling
work scoped per deployment.

**Performance.** Time-to-first-scan after table registration: under
60 seconds. Scan cadence per table: floor 1 minute, default 5 minutes,
ceiling 24 hours, configurable per table and overridable per catalog.
Per-table metadata-view query budget: p95 under 10 seconds against
the customer query engine (engine-side cost; LakeView times out at 60s).
API read latency for cached metric responses: p95 under 200 ms.

**Iceberg spec versions.** v1 tables: read-only support, file and
partition queries work, delete-burden component reports zero.
v2 tables: full support including positional and equality delete
file accounting. v3 tables: read works (Iceberg Java library handles
parsing), but health components for v3-specific features (deletion
vectors, row lineage) land in LakeView v3.

**Time-series retention.** Derived health metrics: 90-day default,
tunable to 365 days. Snapshot history rows: 365-day default. Audit
log (see Security): 365-day floor regardless of metrics retention,
to meet typical SOC2 / ISO 27001 evidence windows.

**Security baseline.** TLS 1.2+ on all external traffic (REST API,
catalog, engine, object-storage clients in v3). Catalog and engine
credentials encrypted at rest in the metadata store via
column-level encryption keyed off a deployment-supplied master key.
Audit log records every view read with user, timestamp, catalog,
namespace, and table scope, mirroring Kpow's audit conventions.
Targeted certifications: SOC2 Type II within 6 months of GA,
ISO 27001 alignment as a follow-on. AWS Marketplace listing ships
before the SOC2 audit completes; customers requiring an attestation
letter wait for the post-GA cycle.

**Multi-region and HA.** Active/active LakeView replicas behind a
customer load balancer. Cross-replica scan coordination via
PostgreSQL `pg_try_advisory_lock` (no external coordinator).
Single-region deployment in v1; cross-region Postgres replication is
a v2+ topic. RPO/RTO are not committed in v1 - the self-hosted model
puts Postgres backup/restore on the customer.

**Deployment minimums.** OpenJDK 21+ (LTS). PostgreSQL 14+ (advisory
locks, JSONB). LakeView container floor: 2 vCPU / 2 GiB RAM. Postgres
floor for the first-100-tables tier: 2 vCPU / 4 GiB RAM, 50 GiB SSD.
Container image targets `linux/amd64` and `linux/arm64`.

**Data sovereignty.** All persistent state (Postgres metadata store,
encrypted credentials, audit log) lives in customer-controlled
infrastructure. LakeView never stores Iceberg data files; only
computed metrics and parsed metadata snapshots. Region pinning is
the customer's choice via where they deploy Postgres. AWS Marketplace
images are published per-region; v1 GA targets `us-east-1`,
`us-west-2`, and `eu-west-1`.

### Glossary

- **Small file.** A data file under the configured threshold (LakeView default 32 MiB / 33,554,432 bytes). High small-file ratios degrade scan planning and read throughput.
- **Manifest bloat.** A table whose manifest list contains many small or under-utilised manifests, raising planning cost. Surfaced via `avg_files_per_manifest` against a target.
- **Delete file burden.** Ratio of position/equality delete files (Iceberg v2 merge-on-read) to data files. High ratios indicate compaction is overdue.
- **Snapshot bloat.** Excess retained snapshots beyond the table's expire policy, inflating storage and metadata-tree size.
- **Statistics staleness.** Puffin / column-stats files older than the latest data commit, causing the planner to fall back to file-level stats.
- **Time-travel retention bytes.** Bytes referenced by historical snapshots beyond the current one. Visible as the gap between current-snapshot bytes and all-referenced bytes. v1 surfaces bytes only; dollar-cost attribution is deferred to v2+.
- **Catalog vs storage drift.** Metadata files referenced by the catalog that are missing in object storage, or files in the table's storage prefix not referenced by any live snapshot. v1 surfaces the former; orphan detection (the latter) is v2+.
