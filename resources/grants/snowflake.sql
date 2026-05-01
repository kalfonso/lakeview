-- Snowflake grants for LakeView observer role.
--
-- For Snowflake-managed Iceberg tables, snapshot/file information is
-- exposed via:
--   * SYSTEM$ICEBERG_TABLE_INFORMATION(<table>)
--   * SYSTEM$ICEBERG_TABLE_FILES(<table>)
--   * INFORMATION_SCHEMA.ICEBERG_TABLES
--   * INFORMATION_SCHEMA.ICEBERG_TABLE_HISTORY
--
-- Snowflake does not provide a native "metadata-only" privilege. The
-- ICEBERG_TABLE_FILES / ICEBERG_TABLE_INFORMATION functions require the
-- caller to hold SELECT on the table itself. So this script grants
-- table-level SELECT and accepts the trade-off, with a row-access
-- policy option below for orgs that need to forbid actual data reads.
--
-- Replace LAKEVIEW_DB / LAKEVIEW_WH with names matching your env.

USE ROLE SECURITYADMIN;

-- 1. Dedicated role + service user.
CREATE ROLE IF NOT EXISTS LAKEVIEW_OBSERVER
  COMMENT = 'Read-only role used by LakeView to poll Iceberg metadata.';

CREATE USER IF NOT EXISTS LAKEVIEW_SVC
  PASSWORD = 'change-me-via-rotation-job'
  DEFAULT_ROLE = LAKEVIEW_OBSERVER
  DEFAULT_WAREHOUSE = LAKEVIEW_WH
  MUST_CHANGE_PASSWORD = FALSE
  COMMENT = 'LakeView service account.';

GRANT ROLE LAKEVIEW_OBSERVER TO USER LAKEVIEW_SVC;

-- 2. Warehouse usage (LakeView issues SELECT, so it needs compute).
USE ROLE ACCOUNTADMIN;
CREATE WAREHOUSE IF NOT EXISTS LAKEVIEW_WH
  WITH WAREHOUSE_SIZE = 'XSMALL'
       AUTO_SUSPEND = 60
       AUTO_RESUME = TRUE
       INITIALLY_SUSPENDED = TRUE
       COMMENT = 'Warehouse used by LakeView. Right-size based on scan cadence.';

GRANT USAGE ON WAREHOUSE LAKEVIEW_WH TO ROLE LAKEVIEW_OBSERVER;

-- 3. Database / schema visibility on every catalog LakeView observes.
GRANT USAGE ON DATABASE ANALYTICS TO ROLE LAKEVIEW_OBSERVER;
GRANT USAGE ON ALL SCHEMAS IN DATABASE ANALYTICS TO ROLE LAKEVIEW_OBSERVER;
GRANT USAGE ON FUTURE SCHEMAS IN DATABASE ANALYTICS TO ROLE LAKEVIEW_OBSERVER;

-- 4. Table-level SELECT.
-- WIDENS: this grants SELECT on row data, not just metadata. See the
-- row-access policy below to lock the role to metadata reads.
GRANT SELECT ON ALL ICEBERG TABLES IN DATABASE ANALYTICS TO ROLE LAKEVIEW_OBSERVER;
GRANT SELECT ON FUTURE ICEBERG TABLES IN DATABASE ANALYTICS TO ROLE LAKEVIEW_OBSERVER;

-- 5. Optional: row-access policy that forces an empty result set when
-- LAKEVIEW_OBSERVER queries Iceberg tables, while leaving the metadata
-- functions (which use the snapshot manifest, not the row data) intact.
USE ROLE SECURITYADMIN;
CREATE OR REPLACE ROW ACCESS POLICY LAKEVIEW_DENY_ROWS AS
  (placeholder VARIANT) RETURNS BOOLEAN ->
  CASE
    WHEN CURRENT_ROLE() = 'LAKEVIEW_OBSERVER' THEN FALSE
    ELSE TRUE
  END;

-- Apply the policy to each Iceberg table. Operationalize with a stored
-- procedure or Terraform; a single-table example:
--   ALTER ICEBERG TABLE ANALYTICS.PUBLIC.ORDERS
--     ADD ROW ACCESS POLICY LAKEVIEW_DENY_ROWS ON (object_construct(*));
