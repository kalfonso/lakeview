-- 002 snapshots-schemas-manifests
-- Iceberg structural artifacts observed per table: snapshots, the
-- versioned table-schemas they reference, the partition specs in force,
-- and the underlying manifest files (populated only when the v2
-- direct-metadata-read acquisition path is enabled - DESIGN.md §6).

CREATE TABLE snapshots (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    table_id            BIGINT      NOT NULL REFERENCES tables(id) ON DELETE CASCADE,
    snapshot_id         BIGINT      NOT NULL,
    parent_snapshot_id  BIGINT,
    sequence_number     BIGINT,
    committed_at        TIMESTAMPTZ NOT NULL,
    operation           TEXT,
    schema_id           INTEGER,
    spec_id             INTEGER,
    manifest_list       TEXT,
    summary             JSONB       NOT NULL DEFAULT '{}'::jsonb,
    engine_name         TEXT,
    engine_version      TEXT,
    observed_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT snapshots_operation_check CHECK (
        operation IS NULL OR operation IN ('append', 'overwrite', 'delete', 'replace')
    ),
    CONSTRAINT snapshots_table_snapshot_unique UNIQUE (table_id, snapshot_id)
);
--;;

COMMENT ON TABLE  snapshots IS
    'Iceberg snapshots observed for a table. snapshot_id is the '
    'Iceberg-assigned BIGINT (signed); we keep the full summary JSONB '
    'and break out frequently-filtered fields like engine_name.';
--;;
COMMENT ON COLUMN snapshots.engine_name IS
    'Extracted from summary["engine-name"] for fast filtering. The '
    'authoritative source remains the summary JSONB.';
--;;

CREATE INDEX snapshots_table_committed_idx ON snapshots (table_id, committed_at DESC);
--;;
CREATE INDEX snapshots_committed_idx       ON snapshots (committed_at DESC);
--;;


CREATE TABLE table_schemas (
    id                      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    table_id                BIGINT      NOT NULL REFERENCES tables(id) ON DELETE CASCADE,
    schema_id               INTEGER     NOT NULL,
    fields                  JSONB       NOT NULL,
    identifier_field_ids    INTEGER[],
    observed_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT table_schemas_table_schema_unique UNIQUE (table_id, schema_id)
);
--;;

COMMENT ON TABLE  table_schemas IS
    'Versioned column-list snapshots per table. Iceberg field IDs are '
    'stable across renames - keep them in `fields` JSONB so schema-diff '
    'can detect renames vs drop+add.';
--;;
COMMENT ON COLUMN table_schemas.fields IS
    'Array of {id, name, type, required, doc} maps. Field IDs are the '
    'stable identity used by lakeview.schema-diff.';
--;;


CREATE TABLE partition_specs (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    table_id        BIGINT      NOT NULL REFERENCES tables(id) ON DELETE CASCADE,
    spec_id         INTEGER     NOT NULL,
    fields          JSONB       NOT NULL,
    observed_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT partition_specs_table_spec_unique UNIQUE (table_id, spec_id)
);
--;;

COMMENT ON TABLE  partition_specs IS
    'Versioned partition spec definitions. fields is an array of '
    '{source-id, field-id, name, transform} maps; transform is the '
    'Iceberg expression e.g. "bucket[16]", "day", "identity".';
--;;


CREATE TABLE manifests (
    id                      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    snapshot_pk             BIGINT      NOT NULL REFERENCES snapshots(id) ON DELETE CASCADE,
    path                    TEXT        NOT NULL,
    length_bytes            BIGINT,
    partition_spec_id       INTEGER,
    added_data_files        INTEGER,
    existing_data_files     INTEGER,
    deleted_data_files      INTEGER,
    added_rows              BIGINT,
    existing_rows           BIGINT,
    deleted_rows            BIGINT,
    observed_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT manifests_snapshot_path_unique UNIQUE (snapshot_pk, path)
);
--;;

COMMENT ON TABLE  manifests IS
    'Per-snapshot manifest entries. Populated only when the v2 '
    'direct-metadata-read acquisition path is enabled. v1 '
    '(query-engine polling) leaves this table empty - aggregates '
    'come from $manifests metadata views instead.';
--;;
