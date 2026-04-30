-- TimescaleDB does not provide a clean "demote hypertable to regular table"
-- operation. Reverting this migration drops and recreates the table,
-- discarding metric history. That is an explicit choice: keeping a
-- partial-state hypertable around is worse than a clean rebuild.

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
