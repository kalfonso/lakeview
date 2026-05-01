# LakeView reference grants

Reference scripts for granting LakeView the minimum privileges it needs to
poll Iceberg metadata views in v1 (Option 2 in `docs/DESIGN.md` §6).

These are templates. Treat them as starting points and fold them into your
existing IAM/grant tooling (Terraform, Pulumi, Ranger, OPA, Unity, etc.).
Test them against a non-production catalog before applying broadly.

## What LakeView actually queries

LakeView v1 reads metadata via SQL against the standard Iceberg metadata
views exposed by the query engine:

| View                 | What it tells us                                |
|----------------------|-------------------------------------------------|
| `$files`             | Per-file size, record count, partition         |
| `$snapshots`         | Snapshot timeline, operation type, summary     |
| `$manifests`         | Manifest count and size                        |
| `$partitions`        | Partition layout and per-partition stats       |
| `$history`           | Snapshot ancestry                              |
| `$refs`              | Branches and tags                              |
| `$metadata_log_entries` | Pointer history (for catalog/storage drift) |
| `$all_data_files`    | Files referenced across all retained snapshots |

The exact view names and dialect vary per engine. See the per-engine
files in this directory.

## The metadata-vs-data privilege gap

Most engines do not natively distinguish "SELECT on metadata views" from
"SELECT on the base table". Where the distinction is unsupported, you
have three options:

1. **Grant base-table SELECT** to the LakeView role. Broadest access. Easiest
   to deploy. Document the trade-off in your security review.
2. **Use a policy engine** (Apache Ranger, OPA, Unity Catalog row filters)
   to allow metadata views and deny base SELECT. Strongest separation.
   Works where supported.
3. **Wait for v2 direct-metadata mode**, in which LakeView reads metadata
   files directly from object storage and never touches the engine. See
   `docs/DESIGN.md` §6.1 (Option 1) and §7.

The per-engine files below note which strategy applies.

## Files

| File                        | Engine / Catalog                              |
|-----------------------------|-----------------------------------------------|
| `trino.sql`                 | Trino (works for any catalog Trino mounts)    |
| `trino-ranger-policy.json`  | Trino + Apache Ranger metadata-only policy    |
| `trino-opa.rego`            | Trino + OPA metadata-only policy              |
| `snowflake.sql`             | Snowflake-managed Iceberg                     |
| `databricks.sql`            | Databricks SQL with Unity Catalog             |
| `athena-iam-policy.json`    | Athena + AWS Glue catalog (IAM policy)        |
| `athena-lakeformation.sql`  | Athena + Lake Formation grants                |
| `spark.sql`                 | Apache Spark (Glue/Hive/Unity)                |
| `glue-iam-policy.json`      | AWS Glue catalog (read-only)                  |
| `unity-rest-policy.md`      | Unity Catalog OSS REST endpoint               |

## Conventions

- Role / user / principal name: `lakeview_observer`. Rename to fit your
  org's naming.
- All grants are read-only. LakeView v1 never writes to your warehouse.
- Where a script grants beyond metadata views (i.e. base-table SELECT),
  it is called out in a `-- WIDENS:` comment so it is grep-able.

## Verifying

After applying grants, validate with the smoke tests in `verify.sql`. The
script runs each metadata view query LakeView depends on; if any returns
a permission error, the grant is incomplete.

## Notes on the AWS IAM JSON files

`athena-iam-policy.json` and `glue-iam-policy.json` are valid AWS IAM
documents. They contain placeholders (`ACCOUNT_ID`, `REGION`,
`METADATA_BUCKET`, `RESULTS_BUCKET`) that must be substituted before the
policy can be attached.

S3 scope rationale:

- The `IcebergMetadataReadOnly` statement grants S3 read on
  `METADATA_BUCKET/*/metadata/*` only. Athena's Iceberg connector
  answers `$files`, `$snapshots`, `$manifests`, `$partitions`, and
  `$history` by reading the manifest and metadata Avro/JSON files in
  the table's `metadata/` prefix. It does not need to read the data
  parquet files for any of LakeView's v1 queries.
- If your Iceberg layout does not use the `metadata/` prefix
  convention (older tables, custom layouts), widen the prefix and note
  the trade-off in your security review.
- The `glue-iam-policy.json` file additionally enforces an explicit
  `Deny` on `data/*`, which is appropriate for v2 direct-metadata-read
  mode where LakeView reads metadata files itself.
