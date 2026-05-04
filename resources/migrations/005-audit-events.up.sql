-- 005 audit-events
-- Append-only audit log of API view-reads, per PRD Security baseline:
-- "Audit log records every view read with user, timestamp, catalog,
--  namespace, and table scope, mirroring Kpow's audit conventions."
-- Retention floor 365 days regardless of metrics retention (SOC2 / ISO
-- 27001 evidence window).
--
-- Wired in by `lakeview.audit/wrap-audit-log`. The middleware is
-- defined and tested in this commit but is intentionally NOT yet
-- attached to the `/api/v1` route stack -- that hot file (api.clj) is
-- in flight on multiple PRs. The wire-up lands in a follow-up to keep
-- this migration reviewable in isolation.

CREATE TABLE audit_events (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    tenant_id       UUID,
    user_id         TEXT,
    request_id      TEXT        NOT NULL,
    action          TEXT        NOT NULL,
    method          TEXT        NOT NULL,
    path            TEXT        NOT NULL,
    catalog_id      BIGINT      REFERENCES catalogs(id)   ON DELETE SET NULL,
    namespace_id    BIGINT      REFERENCES namespaces(id) ON DELETE SET NULL,
    table_id        BIGINT      REFERENCES tables(id)     ON DELETE SET NULL,
    http_status     SMALLINT    NOT NULL,
    duration_ms     INTEGER,
    remote_addr     TEXT,
    CONSTRAINT audit_events_method_check CHECK (
        method IN ('GET','POST','PUT','PATCH','DELETE','HEAD','OPTIONS')
    ),
    CONSTRAINT audit_events_status_range CHECK (
        http_status >= 100 AND http_status < 600
    )
);
--;;

COMMENT ON TABLE  audit_events IS
    'Append-only API audit log. One row per /api/v1/* request after the '
    'response has been produced. Retention: 365 days minimum (SOC2 / '
    'ISO 27001 evidence window) -- not pruned by the metrics retention '
    'job.';
--;;
COMMENT ON COLUMN audit_events.tenant_id IS
    'Tenant the request was scoped to. NULL until tenant scoping lands '
    '(see audit issue #60). Stored separately from `user_id` so a token '
    'rotation does not break tenancy attribution on historical rows.';
--;;
COMMENT ON COLUMN audit_events.user_id IS
    'Caller identity. NULL until OIDC lands. Slice 1 stub records the '
    'bearer-token fingerprint (first 8 chars of SHA-256) so concurrent '
    'token rotation can be reconstructed without storing the token.';
--;;
COMMENT ON COLUMN audit_events.request_id IS
    'Request correlation id. Echoed by the middleware as the '
    '`x-request-id` response header; if the client supplies one the '
    'middleware honours it, otherwise a UUID is generated.';
--;;
COMMENT ON COLUMN audit_events.action IS
    'Logical action name derived from the matched route (e.g. '
    '"catalogs.list", "table.health.read"). Decoupled from the URL '
    'shape so URL-grammar changes (audit #60 Low / #57) do not '
    'invalidate audit-trail analytics.';
--;;

CREATE INDEX audit_events_tenant_occurred_idx
    ON audit_events (tenant_id, occurred_at DESC) WHERE tenant_id IS NOT NULL;
--;;
CREATE INDEX audit_events_table_occurred_idx
    ON audit_events (table_id, occurred_at DESC) WHERE table_id IS NOT NULL;
--;;
CREATE INDEX audit_events_catalog_occurred_idx
    ON audit_events (catalog_id, occurred_at DESC) WHERE catalog_id IS NOT NULL;
--;;
CREATE INDEX audit_events_request_id_idx
    ON audit_events (request_id);
--;;
CREATE INDEX audit_events_occurred_idx
    ON audit_events (occurred_at DESC);
--;;
