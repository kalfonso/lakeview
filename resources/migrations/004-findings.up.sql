-- 004 findings
-- Surfaced operational issues per table, produced by analytics modules
-- (debt ranker, schema-diff, catalog-storage drift detection in v2).
-- Findings are kept after resolution for audit; new occurrences create
-- new rows rather than mutating old ones.

CREATE TABLE findings (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id           UUID        NOT NULL,
    table_id            BIGINT      REFERENCES tables(id)    ON DELETE CASCADE,
    scan_run_id         BIGINT      REFERENCES scan_runs(id) ON DELETE SET NULL,
    kind                TEXT        NOT NULL,
    severity            TEXT        NOT NULL,
    title               TEXT        NOT NULL,
    description         TEXT,
    evidence            JSONB       NOT NULL DEFAULT '{}'::jsonb,
    recommendation      TEXT,
    detected_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at         TIMESTAMPTZ,
    acknowledged_by     TEXT,
    acknowledged_at     TIMESTAMPTZ,
    CONSTRAINT findings_severity_check CHECK (
        severity IN ('info', 'warn', 'critical')
    ),
    CONSTRAINT findings_resolved_after_detected CHECK (
        resolved_at IS NULL OR resolved_at >= detected_at
    ),
    CONSTRAINT findings_acknowledged_after_detected CHECK (
        acknowledged_at IS NULL OR acknowledged_at >= detected_at
    )
);

COMMENT ON TABLE  findings IS
    'Operational issues surfaced per table by analytics modules. ' ||
    'Resolved findings are retained for audit; recurrence creates a ' ||
    'new row rather than reopening an old one.';
COMMENT ON COLUMN findings.kind IS
    'Stable identifier of the detector that produced this finding, e.g. ' ||
    '"small-file-accumulation", "manifest-bloat", "snapshot-bloat", ' ||
    '"delete-burden", "schema-drift", "catalog-storage-drift".';
COMMENT ON COLUMN findings.evidence IS
    'Structured payload backing the finding: metric values, thresholds ' ||
    'crossed, sample table_refs. Drives the UI explainer panel.';

CREATE INDEX findings_table_kind_open_idx
    ON findings (table_id, kind, detected_at DESC) WHERE resolved_at IS NULL;
CREATE INDEX findings_tenant_severity_open_idx
    ON findings (tenant_id, severity, detected_at DESC) WHERE resolved_at IS NULL;
CREATE INDEX findings_scan_run_idx
    ON findings (scan_run_id) WHERE scan_run_id IS NOT NULL;
