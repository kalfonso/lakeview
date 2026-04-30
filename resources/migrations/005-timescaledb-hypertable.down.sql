-- TimescaleDB does not provide a clean "demote hypertable to regular table"
-- operation. This down migration only removes the retention policy; the
-- hypertable structure remains until migration 003's down drops the
-- metrics table entirely. Rolling back past 005 (but not 003) leaves a
-- hypertable without a retention policy - acceptable transient state.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'timescaledb')
       AND EXISTS (
           SELECT 1 FROM timescaledb_information.hypertables
           WHERE hypertable_name = 'metrics'
       )
    THEN
        PERFORM remove_retention_policy('metrics', if_exists => TRUE);
    END IF;
END
$$;
