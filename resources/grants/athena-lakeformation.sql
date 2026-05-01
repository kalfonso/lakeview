-- AWS Lake Formation grants for the LakeView service principal when
-- Lake Formation governs the Glue catalog Athena queries.
--
-- Lake Formation distinguishes DESCRIBE (metadata) from SELECT (data).
-- That distinction maps cleanly to LakeView's needs.
--
-- Run as a Lake Formation data lake admin. Replace lakeview_role_arn
-- with the IAM role LakeView assumes; see athena-iam-policy.json for
-- the IAM half.

-- 1. Register LakeView's IAM role as a Lake Formation principal.
-- (Done via the AWS console or `aws lakeformation grant-permissions`;
-- shown here as DCL for clarity.)

-- 2. Database-level visibility on every database LakeView observes.
GRANT DESCRIBE ON DATABASE analytics TO `arn:aws:iam::ACCOUNT_ID:role/lakeview-svc-role`;

-- 3. Table-level DESCRIBE on every Iceberg table. This is enough for
-- the metadata-view queries Athena issues against $files, $snapshots,
-- $manifests, etc.
GRANT DESCRIBE ON TABLE analytics."*" TO `arn:aws:iam::ACCOUNT_ID:role/lakeview-svc-role`;

-- 4. (Optional) SELECT ON COLUMN if you want LakeView to surface column-
-- level metadata via INFORMATION_SCHEMA. Skip this if columns are
-- considered sensitive in your org.
-- WIDENS: column-level select implies data SELECT. Use only when the
-- threat model permits it.
-- GRANT SELECT ON TABLE analytics."*" TO `arn:aws:iam::ACCOUNT_ID:role/lakeview-svc-role`;

-- LakeView does NOT need:
--   GRANT ALTER, DROP, INSERT, DELETE, ...
-- All write privileges should remain unallocated to lakeview-svc-role.

-- Verify with:
--   SELECT * FROM information_schema.tables WHERE table_schema = 'analytics';
-- as the LakeView role; should list tables but SELECT * on any base
-- table should fail with AccessDenied.
