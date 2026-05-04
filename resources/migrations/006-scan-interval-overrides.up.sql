-- 006 scan-interval-overrides
-- Per-table and per-catalog scan cadence overrides.
--
-- PRD::Performance: "Scan cadence per table: floor 1 minute, default 5
-- minutes, ceiling 24 hours, configurable per table and overridable
-- per catalog." Slice 1's scanner takes a single global interval; the
-- multi-table scheduler that lands with slice 3+ needs per-row
-- precedence (table > catalog > deployment default).
--
-- Filed pre-emptively (audit #60 LOW) so the migration does not have
-- to retrofit through populated tables. Both columns are nullable;
-- NULL means "inherit". Range bounds are enforced in SQL so any code
-- path that bypasses `lakeview.cadence/clamp` still cannot persist a
-- value outside the PRD envelope.

ALTER TABLE tables
    ADD COLUMN scan_interval_ms BIGINT,
    ADD CONSTRAINT tables_scan_interval_range
        CHECK (scan_interval_ms IS NULL
               OR (scan_interval_ms BETWEEN 60000 AND 86400000));
--;;

COMMENT ON COLUMN tables.scan_interval_ms IS
    'Per-table scan cadence override in milliseconds. NULL means '
    'inherit from catalogs.scan_interval_ms_override (then the '
    'deployment default). Bounded by [60_000, 86_400_000] = '
    '[1 min, 24 h] per PRD Performance NFR.';
--;;

ALTER TABLE catalogs
    ADD COLUMN scan_interval_ms_override BIGINT,
    ADD CONSTRAINT catalogs_scan_interval_range
        CHECK (scan_interval_ms_override IS NULL
               OR (scan_interval_ms_override BETWEEN 60000 AND 86400000));
--;;

COMMENT ON COLUMN catalogs.scan_interval_ms_override IS
    'Per-catalog default scan cadence override in milliseconds. NULL '
    'means inherit the deployment default. Per-table overrides on '
    'tables.scan_interval_ms take precedence. Bounded by '
    '[60_000, 86_400_000] = [1 min, 24 h] per PRD Performance NFR.';
--;;
