## Product Requirements Document (v1)

### Mission

Give platform engineering teams operational visibility into their Iceberg lakehouse, integrated with Kpow and Flex for end-to-end streaming-to-lake awareness.

### In scope (v1)

- Catalog discovery and registration: REST (Glue, Polaris, Nessie, generic), AWS Glue, Unity Catalog (Databricks-hosted and OSS).  
- Query engine connectors: Trino (reference dialect), Athena, Snowflake, Apache Spark. Databricks SQL deferred to v2 alongside direct-metadata-read mode (Unity Catalog interaction and metadata-vs-data DCL parity); DuckDB deferred pending metadata-view exposure (see `docs/connector-duckdb-review.md`).  
- Five operational views (see §6.3).  
- Streaming correlation: when Kpow and Flex are present in the same network, enrich Iceberg table views with upstream Kafka topic and Flink job context.  
- REST API matching Kpow conventions.  
- RBAC and multi-tenancy per Kpow patterns.  
- Self-hosted container deployment, AWS Marketplace listing.  
- Reference IAM/grant scripts for each catalog and engine combination.

### The five views

1. **Table health.** Current snapshot file count, size distribution, small-file ratio, delete file burden, manifest bloat. Single health score with transparent component breakdown. Time-series trends.  
2. **Change timeline.** Snapshot history per table with operation type, deltas, engine info, schema id transitions. The "what happened over the weekend" view.  
3. **Storage cost inventory.** Current snapshot bytes vs total referenced bytes (time-travel retention cost), per-partition cost attribution, file format and compression breakdown.  
4. **Maintenance debt prioritization.** Cross-table ranked list of tables most needing attention by small-file accumulation, snapshot bloat, delete file ratio, statistics staleness.  
5. **Schema evolution.** Per-table schema timeline with column additions, drops, renames (tracked via stable IDs), type changes. Foundation for v3+ contracts module.

### Out of scope (v1)

- Maintenance execution (compaction, expiry, orphan cleanup).  
- Orphan file detection.  
- Deep Puffin/statistics forensics.  
- Data contracts enforcement.  
- AI/ML insights.  
- Row-level data quality checks.

### Success criteria

- Three paying design-partner customers using v1 on production Iceberg tables within 9 months.  
- Native Kpow and Flex integration shipped concurrently.  
- AWS Marketplace listing live.  
- Customer NPS or equivalent indicating willingness to recommend to peers running similar stacks.
