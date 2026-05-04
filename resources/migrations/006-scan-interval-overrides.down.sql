ALTER TABLE catalogs
    DROP CONSTRAINT IF EXISTS catalogs_scan_interval_range,
    DROP COLUMN IF EXISTS scan_interval_ms_override;
--;;

ALTER TABLE tables
    DROP CONSTRAINT IF EXISTS tables_scan_interval_range,
    DROP COLUMN IF EXISTS scan_interval_ms;
--;;
