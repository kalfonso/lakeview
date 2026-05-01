-- Smoke tests for LakeView grants. Run as the LakeView observer
-- (lakeview_observer / LAKEVIEW_OBSERVER / lakeview-svc) against a
-- table the role is supposed to see. Each query mirrors a metadata-view
-- read LakeView issues during a scan; if any returns a permission
-- error, the grant is incomplete.
--
-- Replace `analytics.events` with a real catalog.schema.table from your
-- env. The dialect is Trino; equivalents for other engines are noted
-- in comments.

-- ---- Visibility -------------------------------------------------------
SHOW SCHEMAS FROM iceberg;
SHOW TABLES FROM iceberg.analytics;

-- ---- $files: per-file size + record count + partition (health view).
SELECT count(*) AS files,
       sum(file_size_in_bytes) AS bytes
FROM "iceberg"."analytics"."events$files";

-- ---- $snapshots: timeline view.
SELECT snapshot_id, committed_at, operation
FROM "iceberg"."analytics"."events$snapshots"
ORDER BY committed_at DESC
LIMIT 5;

-- ---- $manifests: manifest health.
SELECT count(*) AS manifest_count,
       sum(length) AS total_manifest_bytes
FROM "iceberg"."analytics"."events$manifests";

-- ---- $partitions: per-partition size.
SELECT partition, file_count
FROM "iceberg"."analytics"."events$partitions"
LIMIT 5;

-- ---- $history: ancestry.
SELECT made_current_at, snapshot_id, parent_id
FROM "iceberg"."analytics"."events$history"
ORDER BY made_current_at DESC
LIMIT 5;

-- ---- $refs: branches and tags.
SELECT * FROM "iceberg"."analytics"."events$refs";

-- ---- $metadata_log_entries: pointer history (catalog/storage drift).
SELECT timestamp, file
FROM "iceberg"."analytics"."events$metadata_log_entries"
ORDER BY timestamp DESC
LIMIT 5;

-- ---- $all_data_files: storage size across retained snapshots.
SELECT count(*) AS all_files,
       sum(file_size_in_bytes) AS all_bytes
FROM "iceberg"."analytics"."events$all_data_files";

-- ---- Negative test: base-table SELECT.
-- If the metadata-only Ranger/OPA policy is in place, the next query
-- should fail with "Access Denied". If it succeeds, the role has
-- broader access than LakeView needs and the trade-off in trino.sql /
-- snowflake.sql / spark.sql applies.
-- SELECT * FROM "iceberg"."analytics"."events" LIMIT 1;
