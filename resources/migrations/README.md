# LakeView metadata-store migrations

PostgreSQL DDL for the LakeView metadata store (DESIGN.md §7.1).
This directory is the source of truth for the durable schema; analytics
modules under `src/lakeview/` produce data that ultimately lands here.

## File layout

```
resources/migrations/
  001-catalogs-and-tables.up.sql
  001-catalogs-and-tables.down.sql
  002-snapshots-schemas-manifests.up.sql
  002-snapshots-schemas-manifests.down.sql
  003-scan-runs-and-metrics.up.sql
  003-scan-runs-and-metrics.down.sql
  004-findings.up.sql
  004-findings.down.sql
  005-timescaledb-hypertable.up.sql
  005-timescaledb-hypertable.down.sql
```

Naming convention: `NNN-kebab-name.{up,down}.sql`. The numeric prefix is
zero-padded to three digits and dense (no gaps). Each `up` ships with a
matching `down`.

This convention is compatible with [Migratus](https://github.com/yogthos/migratus)
out of the box. Other tools (Flyway, Liquibase) work with light renaming;
the SQL itself is portable.

## Schema overview

| Table             | Purpose                                                      | Populated by |
|-------------------|--------------------------------------------------------------|--------------|
| `catalogs`        | Registered Iceberg catalogs (REST/Glue/Polaris/Nessie/Unity) | onboarding   |
| `namespaces`      | Multi-part Iceberg namespaces inside a catalog               | discovery    |
| `tables`          | Iceberg tables observed by LakeView                          | discovery    |
| `snapshots`       | Iceberg snapshots seen for a table                           | timeline scan |
| `table_schemas`   | Versioned column-list snapshots per table                    | schema scan  |
| `partition_specs` | Versioned partition spec definitions                         | schema scan  |
| `manifests`       | Per-snapshot manifest entries (v2 direct-metadata only)      | direct-metadata path |
| `scan_runs`       | Append-only audit of every scan attempt                      | scheduler    |
| `metrics`         | Time-series of derived per-table metrics (TimescaleDB)       | analytics    |
| `findings`        | Surfaced operational issues per table                        | analytics    |

## Acquisition path coverage

The schema covers all three acquisition paths from DESIGN.md §6:

- **v1 query-engine polling** populates `catalogs`, `namespaces`,
  `tables`, `snapshots`, `table_schemas`, `partition_specs`, `scan_runs`,
  `metrics`, `findings`. Manifest aggregates land in `metrics`; the
  per-manifest `manifests` rows stay empty.
- **v2 direct-metadata read** additionally populates `manifests` with
  per-file rows from the Iceberg Java library walks. `scan_runs.acquisition_mode`
  marks the rows produced by this path.
- **v3 metrics-reporter** appends to `snapshots` (new commits arrive as
  events) and `metrics` (event-derived counters). `scan_runs` records
  the reporter ingest sessions for parity with polling/scan audit.

## Conventions

- **Identifiers.** Surrogate `id BIGINT GENERATED ALWAYS AS IDENTITY`
  primary keys throughout. Natural keys (e.g. `(catalog_id, namespace_id, name)`
  on `tables`) are enforced via partial `UNIQUE` indexes scoped to
  `WHERE deleted_at IS NULL` so a dropped-and-recreated Iceberg table
  can be recorded as a new row alongside the soft-deleted history.
- **Timestamps.** All timestamps are `TIMESTAMPTZ`, defaulting to `now()`
  where appropriate. Time-series tables use `observed_at`; audit tables
  use `started_at`/`finished_at`/`detected_at`.
- **Soft delete.** `catalogs` and `tables` use `deleted_at` for
  soft-delete; partial indexes filter out deleted rows for both natural-key
  uniqueness and active-row lookups. Other entities cascade on hard delete;
  child rows of a soft-deleted catalog stay in place and applications must
  filter through `catalogs.deleted_at IS NULL`.
- **Multi-tenancy.** `tenant_id UUID` is non-null on the entities that
  carry tenancy directly (`catalogs`, `scan_runs`, `findings`). Other
  entities inherit tenancy through `catalog_id`.
- **JSONB.** Used for open-ended payloads (`config`, `summary`,
  `evidence`, `labels`, `fields`). Frequently filtered fields are
  broken out as columns alongside the JSONB.
- **Constraints.** Enum-style fields (`type`, `status`, `severity`,
  `operation`, `acquisition_mode`, `scan_kind`) use `CHECK` constraints.
  Add new values via a migration that drops and recreates the check.

## TimescaleDB

`metrics` is converted to a TimescaleDB hypertable in migration `005`
with a 7-day chunk interval and a 90-day retention policy. The
conversion is gated on `pg_extension` so plain PostgreSQL deployments
skip it transparently and queries against `metrics` work unchanged.

To enable TimescaleDB before running migrations:

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
```

If TimescaleDB is enabled later, re-running migration 005 is safe:
`create_hypertable(..., if_not_exists => TRUE, migrate_data => TRUE)`
will pick up existing rows.

## Reverting

`down.sql` files exist for every migration. Migration 005's down does
**not** demote the hypertable back to a plain table - TimescaleDB
provides no clean inverse. Reverting 005 only removes the retention
policy; reverting 003 drops and recreates `metrics`, discarding history.

## Linting

Run `bin/migrations-lint.sh` from the repo root to check the directory
for naming, pairing, and content invariants. The script needs no Clojure
or database; it works on a fresh checkout.
