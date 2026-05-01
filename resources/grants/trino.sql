-- Trino grants for LakeView observer role.
--
-- Trino exposes Iceberg metadata via pseudo-tables ($files, $snapshots,
-- $manifests, $partitions, $history, $refs, $metadata_log_entries,
-- $all_data_files). These pseudo-tables share the privileges of their
-- base table: there is no built-in way to GRANT SELECT on `tbl$files`
-- without also granting SELECT on `tbl`.
--
-- This script implements the "broad SELECT" path. For metadata-only
-- separation, use trino-ranger-policy.json or trino-opa.rego instead
-- and skip the SELECT grants below.
--
-- Rename `lakeview_observer` and the catalog/schema names to your env.

-- 1. Create the dedicated role.
CREATE ROLE lakeview_observer;

-- 2. Allow the role to see the catalog and schemas it will scan.
-- Trino has no DCL form for "all schemas in catalog"; iterate per schema:
GRANT SELECT ON SCHEMA "iceberg"."analytics" TO ROLE lakeview_observer;
-- Repeat for every schema LakeView observes. (`SELECT ON SCHEMA` here is
-- Trino's catalog/schema-level visibility primitive; it does NOT grant
-- table-level SELECT - that's the next statement.)

-- 3. Grant SELECT on every table the role should observe.
-- WIDENS: this also exposes row-level data through SELECT *. Use
-- Ranger/OPA (see trino-ranger-policy.json / trino-opa.rego) to scope
-- the role to metadata pseudo-tables only.
GRANT SELECT ON ALL TABLES IN SCHEMA "iceberg"."analytics" TO ROLE lakeview_observer;

-- 4. Bind the role to the LakeView service user.
CREATE USER lakeview_svc WITH PASSWORD 'changeme';
GRANT ROLE lakeview_observer TO USER lakeview_svc;

-- 5. (Optional) Tag the role with a comment so audit logs are readable.
COMMENT ON ROLE lakeview_observer IS
  'Read-only role used by LakeView (https://factorhouse.io/lakeview) to poll Iceberg metadata views.';
