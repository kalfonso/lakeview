-- Apache Spark grants for LakeView observer.
--
-- Spark itself does not enforce ACLs; access control is enforced by
-- the underlying catalog (Hive Metastore, AWS Glue, Unity Catalog,
-- Polaris, Nessie). This file shows the grant pattern when the
-- catalog is Hive Metastore with SQL-standard authorization. For
-- Glue, see athena-iam-policy.json (same IAM perms apply to a Spark
-- driver assuming the LakeView role). For Unity, see databricks.sql.
--
-- Spark exposes Iceberg metadata as namespace tables:
--   <catalog>.<db>.<table>.files
--   <catalog>.<db>.<table>.snapshots
--   <catalog>.<db>.<table>.manifests
--   <catalog>.<db>.<table>.partitions
--   <catalog>.<db>.<table>.history
--   <catalog>.<db>.<table>.refs
--   <catalog>.<db>.<table>.metadata_log_entries
--   <catalog>.<db>.<table>.all_data_files
-- Privileges on `<table>` propagate to its `.<metadata>` siblings.

-- ---- Hive Metastore with SQL standard authorization --------------------

CREATE ROLE lakeview_observer;

GRANT USE ON DATABASE analytics TO ROLE lakeview_observer;

-- WIDENS: Hive does not split metadata SELECT from data SELECT.
GRANT SELECT ON DATABASE analytics TO ROLE lakeview_observer;

-- Bind the role to the Spark service user.
GRANT ROLE lakeview_observer TO USER lakeview_svc;

-- ---- Verifying via spark-sql ------------------------------------------
--   spark-sql --conf spark.sql.catalogImplementation=hive \
--             --user lakeview_svc \
--             -e "SELECT count(*) FROM analytics.events.files;"
-- Should return a count. SELECT * FROM analytics.events; should also
-- succeed with the Hive grants above (hence the WIDENS).
--
-- For metadata-only separation on Spark, your only practical options
-- in v1 are:
--   (a) Polaris/Nessie REST catalog with a metadata-scoped credential,
--   (b) Lake Formation (when Glue is the catalog) with DESCRIBE only,
--   (c) Unity Catalog with BROWSE only (see databricks.sql),
--   (d) wait for v2 direct-metadata-read mode.
