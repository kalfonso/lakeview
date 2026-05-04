-- 001 catalogs-and-tables
-- Foundation entities: registered catalogs, the namespaces (multi-part
-- Iceberg schemas) inside them, and the tables observed within those
-- namespaces. Everything else in the metadata store hangs off `tables`.
--
-- DESIGN.md §7.1 lists "catalogs, namespaces, tables" as the first three
-- entities of the metadata store. This migration creates them.

CREATE TABLE catalogs (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   UUID        NOT NULL,
    name        TEXT        NOT NULL,
    type        TEXT        NOT NULL,
    config      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at  TIMESTAMPTZ,
    CONSTRAINT catalogs_type_check CHECK (
        type IN ('rest', 'glue', 'polaris', 'nessie',
                 'unity-databricks', 'unity-oss', 'generic')
    )
);
--;;

COMMENT ON TABLE  catalogs IS
    'Iceberg catalogs registered with LakeView. One row per catalog instance '
    '(a Glue account+region, a REST endpoint, a Unity workspace, etc.).';
--;;
COMMENT ON COLUMN catalogs.config IS
    'Connection metadata: endpoint, region, warehouse path, auth profile '
    'reference. NEVER store plaintext credentials here.';
--;;

-- Partial unique index instead of a table-level UNIQUE so a soft-deleted
-- catalog can be re-registered with the same (tenant_id, name).
CREATE UNIQUE INDEX catalogs_tenant_name_active_unique
    ON catalogs (tenant_id, name) WHERE deleted_at IS NULL;
--;;
CREATE INDEX catalogs_tenant_active_idx
    ON catalogs (tenant_id) WHERE deleted_at IS NULL;
--;;


CREATE TABLE namespaces (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    catalog_id      BIGINT      NOT NULL REFERENCES catalogs(id) ON DELETE CASCADE,
    parts           TEXT[]      NOT NULL,
    first_seen_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT namespaces_parts_nonempty CHECK (cardinality(parts) > 0),
    CONSTRAINT namespaces_catalog_parts_unique UNIQUE (catalog_id, parts)
);
--;;

COMMENT ON TABLE  namespaces IS
    'Iceberg namespaces (schemas). Stored as TEXT[] to preserve nested '
    'hierarchy; e.g. {"prod","analytics","events"}.';
--;;


CREATE TABLE tables (
    id                          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    catalog_id                  BIGINT      NOT NULL REFERENCES catalogs(id)   ON DELETE CASCADE,
    namespace_id                BIGINT      NOT NULL REFERENCES namespaces(id) ON DELETE CASCADE,
    name                        TEXT        NOT NULL,
    table_ref                   TEXT        NOT NULL,
    uuid                        UUID,
    location                    TEXT,
    current_snapshot_id         BIGINT,
    current_metadata_location   TEXT,
    format_version              SMALLINT,
    first_seen_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at                TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at                  TIMESTAMPTZ
);
--;;

COMMENT ON TABLE  tables IS
    'Iceberg tables observed by LakeView. The natural key is '
    '(catalog_id, namespace_id, name); table_ref is the canonical '
    '"catalog.ns.name" string used by query engines.';
--;;
COMMENT ON COLUMN tables.uuid IS
    'Iceberg table UUID from metadata.json. Stable across renames; the '
    'natural key is not. Use this when joining across catalog moves.';
--;;

-- Partial unique index so a dropped-and-recreated Iceberg table can be
-- recorded as a new row while the soft-deleted prior occurrence is kept
-- for history. Joining on `uuid` is the cross-incarnation path.
CREATE UNIQUE INDEX tables_natural_key_active_unique
    ON tables (catalog_id, namespace_id, name) WHERE deleted_at IS NULL;
--;;
CREATE INDEX tables_table_ref_idx ON tables (table_ref) WHERE deleted_at IS NULL;
--;;
CREATE INDEX tables_uuid_idx      ON tables (uuid)      WHERE uuid IS NOT NULL;
--;;
CREATE INDEX tables_catalog_idx   ON tables (catalog_id) WHERE deleted_at IS NULL;
--;;
