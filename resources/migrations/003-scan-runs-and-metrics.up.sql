-- 003 scan-runs-and-metrics
-- Operational telemetry: an append-only audit of every scan attempt
-- (scan_runs) and the time-series of derived per-table metrics (metrics).
-- The metrics table is converted to a TimescaleDB hypertable in
-- migration 005 when the extension is available.

CREATE TABLE scan_runs (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id           UUID        NOT NULL,
    table_id            BIGINT      REFERENCES tables(id)   ON DELETE SET NULL,
    catalog_id          BIGINT      REFERENCES catalogs(id) ON DELETE SET NULL,
    scan_kind           TEXT        NOT NULL,
    acquisition_mode    TEXT        NOT NULL,
    engine_id           TEXT,
    status              TEXT        NOT NULL DEFAULT 'pending',
    started_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at         TIMESTAMPTZ,
    duration_ms         BIGINT,
    error               JSONB,
    rows_scanned        BIGINT,
    bytes_scanned       BIGINT,
    CONSTRAINT scan_runs_kind_check CHECK (
        scan_kind IN ('catalog-discovery', 'table-health', 'timeline',
                      'storage', 'debt', 'schema')
    ),
    CONSTRAINT scan_runs_mode_check CHECK (
        acquisition_mode IN ('query-engine', 'direct-metadata', 'metrics-reporter')
    ),
    CONSTRAINT scan_runs_status_check CHECK (
        status IN ('pending', 'running', 'completed', 'failed', 'cancelled')
    ),
    CONSTRAINT scan_runs_finished_after_started CHECK (
        finished_at IS NULL OR finished_at >= started_at
    )
);

COMMENT ON TABLE  scan_runs IS
    'Append-only audit of scan attempts. One row per ' ||
    '(table_id, scan_kind, started_at). Status flows ' ||
    'pending -> running -> completed | failed | cancelled.';
COMMENT ON COLUMN scan_runs.acquisition_mode IS
    'Which acquisition path produced this scan: query-engine (v1), ' ||
    'direct-metadata (v2), or metrics-reporter (v3). Tracks per-row ' ||
    'so analytics can attribute coverage to the path that produced it.';

CREATE INDEX scan_runs_table_started_idx     ON scan_runs (table_id, started_at DESC);
CREATE INDEX scan_runs_tenant_started_idx    ON scan_runs (tenant_id, started_at DESC);
CREATE INDEX scan_runs_status_running_idx    ON scan_runs (status, started_at)
    WHERE status IN ('pending', 'running');


CREATE TABLE metrics (
    observed_at     TIMESTAMPTZ      NOT NULL,
    table_id        BIGINT           NOT NULL REFERENCES tables(id) ON DELETE CASCADE,
    metric_name     TEXT             NOT NULL,
    scan_run_id     BIGINT           REFERENCES scan_runs(id) ON DELETE SET NULL,
    value_num       DOUBLE PRECISION,
    value_text      TEXT,
    labels          JSONB            NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY (table_id, metric_name, observed_at)
);

COMMENT ON TABLE  metrics IS
    'Time-series of derived per-table metrics: file counts, byte sizes, ' ||
    'health-score components, debt-axis values. One row per ' ||
    '(table_id, metric_name, observed_at). Becomes a TimescaleDB ' ||
    'hypertable in migration 005 if the extension is present.';
COMMENT ON COLUMN metrics.metric_name IS
    'Stable identifier such as "small_file_ratio", "manifest_count", ' ||
    '"health.score", "debt.small-files". Treat the dot-namespaced form ' ||
    'as the canonical convention.';
COMMENT ON COLUMN metrics.labels IS
    'Descriptive context for the metric value (partition, file-format, ' ||
    'content-type). The PK (table_id, metric_name, observed_at) means at ' ||
    'most one row per metric per timestamp - encode dimensional cardinality ' ||
    'into metric_name (e.g. "partition.bytes.dt=2026-04-30") rather than ' ||
    'relying on labels to differentiate rows.';

CREATE INDEX metrics_metric_observed_idx
    ON metrics (metric_name, observed_at DESC);
CREATE INDEX metrics_table_observed_idx
    ON metrics (table_id, observed_at DESC);
CREATE INDEX metrics_scan_run_idx
    ON metrics (scan_run_id) WHERE scan_run_id IS NOT NULL;
