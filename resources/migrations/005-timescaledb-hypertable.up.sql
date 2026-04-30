-- 005 timescaledb-hypertable
-- Convert `metrics` into a TimescaleDB hypertable when the extension is
-- available. Plain Postgres deployments skip the conversion silently
-- and treat `metrics` as an ordinary table; queries are unchanged.
--
-- Run this AFTER 003 has populated the table definition. The DO block
-- guards on pg_extension so the migration is safe to run on either
-- Postgres flavour.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'timescaledb') THEN
        PERFORM create_hypertable(
            'metrics',
            'observed_at',
            chunk_time_interval => INTERVAL '7 days',
            if_not_exists       => TRUE,
            migrate_data        => TRUE
        );

        -- Retention policy: drop chunks older than the configured
        -- retention horizon. The default mirrors a 90-day operational
        -- window; tune per deployment.
        PERFORM add_retention_policy(
            'metrics',
            INTERVAL '90 days',
            if_not_exists => TRUE
        );
    END IF;
END
$$;
