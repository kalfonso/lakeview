# DuckDB connector review (v1 fitness assessment)

Status: review finding, 2026-05-01
Scope: Whether DuckDB satisfies the v1 query-engine polling design (DESIGN.md
section 7) for Iceberg metadata acquisition.

## Verdict

DuckDB cannot satisfy v1 as designed. It exposes neither Trino/Spark-style
`<table>$<view>` metadata namespaces nor the columns the reference SQL
depends on. Recommendation: drop DuckDB from the v1 connector list.

## What lakeview's queries depend on

Reference dialect is Trino (DESIGN.md section 7.3). The Clojure templates in
`src/lakeview/sql/trino.clj` (branch `koan/bootstrap-trino-core`) bind these
metadata views and columns:

| View                  | Columns referenced                                                                 |
|-----------------------|------------------------------------------------------------------------------------|
| `<t>$files`           | `file_size_in_bytes`, `partition`, `record_count`, `content`                       |
| `<t>$snapshots`       | `snapshot_id`, `parent_id`, `committed_at`, `operation`, `summary` (map), `schema_id` |
| `<t>$manifests`       | `length`, `added_data_files_count`, `existing_data_files_count`                    |
| `<t>$all_data_files`  | `file_size_in_bytes`, `snapshot_id`                                                |

Reference SQL also uses `APPROX_PERCENTILE`, `INTERVAL 'N' DAY` arithmetic,
and map-element bracket access `summary['added-data-files']`.

## What DuckDB exposes

Per the official DuckDB iceberg-extension docs (overview, REST catalog) and
the November 2025 "Iceberg writes in DuckDB" announcement, DuckDB does not
ship Trino-style `$files` / `$snapshots` / `$manifests` / `$partitions` /
`$history` / `$refs` / `$all_data_files` / `$metadata_log_entries` views.
Metadata access is exclusively via three table-valued functions plus three
property functions:

| TVF                              | Columns                                                                                                       |
|----------------------------------|---------------------------------------------------------------------------------------------------------------|
| `iceberg_scan(t)`                | data rows (not metadata)                                                                                       |
| `iceberg_metadata(t)`            | `manifest_path`, `manifest_sequence_number`, `manifest_content`, `status`, `content`, `file_path`, `file_format`, `record_count` |
| `iceberg_snapshots(t)`           | `sequence_number`, `snapshot_id`, `timestamp_ms`, `manifest_list`                                              |
| `iceberg_table_properties(t)`    | property key/values                                                                                            |

`ATTACH` against a REST catalog only exposes base tables for DML; it does
not surface `$`-suffixed metadata namespaces.

Sources:
- https://duckdb.org/docs/current/core_extensions/iceberg/overview.html
- https://duckdb.org/docs/current/core_extensions/iceberg/iceberg_rest_catalogs.html
- https://duckdb.org/2025/11/28/iceberg-writes-in-duckdb.html

## Coverage matrix

Per the five v1 views (PRD section "The five views"):

| v1 view                 | Required source(s)                | DuckDB equivalent                                                                                          | Coverage |
|-------------------------|-----------------------------------|------------------------------------------------------------------------------------------------------------|----------|
| Table health            | `$files` (size, content, partition) | `iceberg_metadata()` lacks `file_size_in_bytes` and partition tuple. Joining `parquet_metadata(file_path)` per data file is possible but slow and fragile. | None     |
| Change timeline         | `$snapshots` (operation, summary, parent_id, schema_id) | `iceberg_snapshots()` returns only `sequence_number`, `snapshot_id`, `timestamp_ms`, `manifest_list`.       | None     |
| Storage cost inventory  | `$files` + `$all_data_files`        | No file-size column; no all-snapshots view.                                                                 | None     |
| Maintenance debt        | `$files` + `$manifests`             | No manifest `length` / `added_data_files_count`. Manifest count derivable as `COUNT(DISTINCT manifest_path)` but file size still missing. | Minimal  |
| Schema evolution        | `$snapshots.schema_id`              | `schema_id` not exposed in `iceberg_snapshots()`.                                                           | None     |

## Function/operator gaps

| Trino/Spark used         | DuckDB                                                                                  |
|--------------------------|-----------------------------------------------------------------------------------------|
| `APPROX_PERCENTILE(c,p)` | Renamed `approx_quantile(c, p)`. Trivial adapter rewrite.                                |
| `INTERVAL 'N' DAY`       | Supported (`INTERVAL N DAY` and `INTERVAL '1 month'` forms). No blocker.                 |
| `summary['key']`         | `MAP(K,V)` bracket access supported. No blocker, if a `summary` MAP existed (it doesn't). |

The function gaps are cosmetic; the structural gap is the missing metadata
schema.

## Options

1. Drop DuckDB from v1 connector list. Trino, Athena, Snowflake, Spark, and
   Databricks SQL all expose Spark-style metadata namespaces and cover the
   five v1 views with the existing reference SQL. **Recommended.**
2. Keep DuckDB as a v1 target but route metadata acquisition through the
   Iceberg Java library (Option 1 in DESIGN.md section "Design"). This
   advances the Option 1 work that DESIGN.md schedules for v2 and increases
   v1 security-review scope (storage credentials per tenant).
3. Ship a DuckDB-specific adapter that combines `iceberg_metadata()` with
   per-file `parquet_metadata(file_path)` lookups. Heavy, slow at scale,
   fragile across spec versions, partition decoding still missing. Not
   recommended.

## Recommendation

Adopt option 1 for v1. Revisit DuckDB after upstream adds metadata views;
no such proposal is announced as of the May 2026 doc snapshot.

Concrete edits implied by this finding:
- `docs/PRD.md`: remove `DuckDB` from the v1 query-engine connector list.
- `docs/DESIGN.md`: note the DuckDB limitation alongside the metadata view
  query reference.
- `docs/API.md`: drop `duckdb` from the engine-kind enum.
- `koan/bootstrap-trino-core` SQL templates: no change required;
  Trino-dialect templates are already engine-portable for the engines that
  expose `$`-suffixed namespaces.

## Iceberg spec angle (already in DESIGN.md section 8.1)

The `READ_METADATA` privilege proposal in DESIGN.md section 8.1 does not
help here because the DuckDB gap is about the metadata schema, not access
control. A separate engine-level item -- "expose Iceberg metadata views in
DuckDB" -- would benefit the wider ecosystem and unblock a v2+ DuckDB
adapter. Out of scope for this review.
