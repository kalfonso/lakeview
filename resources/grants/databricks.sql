-- Databricks SQL grants for LakeView observer (Unity Catalog).
--
-- Unity Catalog has the cleanest metadata-only story of the engines
-- LakeView supports: the BROWSE privilege exposes table metadata
-- (schema, snapshots via DESCRIBE HISTORY, file lists via the
-- system.iceberg_metadata_log_entries-style views) without granting
-- SELECT on the underlying rows.
--
-- DESCRIBE HISTORY <table> and DESCRIBE EXTENDED <table> work with BROWSE.
-- Querying `system.information_schema.tables` works with USE on the schema.
--
-- Replace `lakeview_observer`, the catalog name, and the SP application
-- ID with names matching your env.

-- 1. Service principal that LakeView authenticates as.
-- (Service principals are managed via the account console / API; the
-- SQL below assumes the principal already exists with display name
-- "lakeview-svc".)

-- 2. Group and role.
CREATE GROUP IF NOT EXISTS lakeview_observer;
ALTER GROUP lakeview_observer ADD USER `lakeview-svc`;

-- 3. Catalog + schema visibility for every catalog LakeView observes.
GRANT USE CATALOG ON CATALOG analytics TO `lakeview_observer`;
GRANT USE SCHEMA ON ALL SCHEMAS IN CATALOG analytics TO `lakeview_observer`;

-- 4. BROWSE on the catalog: exposes metadata (DESCRIBE, history, file
-- counts) without granting SELECT.
GRANT BROWSE ON CATALOG analytics TO `lakeview_observer`;

-- 5. SELECT on Unity's system tables that LakeView reads for inventory
-- and lineage. system.information_schema is read-only.
GRANT USE CATALOG ON CATALOG system TO `lakeview_observer`;
GRANT USE SCHEMA ON SCHEMA system.information_schema TO `lakeview_observer`;
GRANT SELECT ON SCHEMA system.information_schema TO `lakeview_observer`;

-- 6. (Optional) Lineage / access-history. Useful for the "which jobs
-- write to this table" view in v1+.
GRANT USE SCHEMA ON SCHEMA system.access TO `lakeview_observer`;
GRANT SELECT ON TABLE system.access.audit TO `lakeview_observer`;
GRANT SELECT ON TABLE system.access.table_lineage TO `lakeview_observer`;

-- LakeView does NOT need:
--   GRANT SELECT ON TABLE <any_iceberg_table>
-- because BROWSE + DESCRIBE HISTORY satisfies the metadata-view queries.
-- If you grant SELECT, the role widens beyond LakeView's needs.
