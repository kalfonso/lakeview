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
| `metrics`         | Time-series of derived per-table metrics                     | analytics    |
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

## Operator runbook

The same uberjar that runs the LakeView server can be invoked with a
subcommand for one-shot migration ops. None of these boot the HTTP
server; they exit when the operation completes.

```bash
# Inspect state before applying anything.
java -jar lakeview-uber.jar pending          # unapplied migrations
java -jar lakeview-uber.jar state            # applied migrations

# Apply pending.
java -jar lakeview-uber.jar migrate

# Roll back the most recent migration only.
java -jar lakeview-uber.jar rollback

# Roll back EVERY migration with id > 2 (newest first). Use 0 to
# unwind the whole stack.
java -jar lakeview-uber.jar rollback --to 2
```

All subcommands honour `LAKEVIEW_PG_URL`. They do NOT need a running
engine, scanner, or HTTP port.

### Auto-migrate on startup

The server runs `migrate!` at boot by default. Set
`LAKEVIEW_AUTO_MIGRATE=false` (or `0` / `no` / `off`) to make startup
skip that call. Use this in production where migrations are applied
out of band by CI ahead of the deploy:

```bash
# CI step before rolling out the new image.
LAKEVIEW_PG_URL=... java -jar lakeview-uber.jar migrate

# Then the long-lived server boot only consumes already-applied DDL.
LAKEVIEW_AUTO_MIGRATE=false java -jar lakeview-uber.jar
```

If migrations are pending and `LAKEVIEW_AUTO_MIGRATE=false`, the
server still starts -- the schema may be ahead of or behind the code.
Run `pending` before deploy.

### Recovery scenarios

**Migration N failed mid-deploy** -- read the logs for which DDL
threw, decide whether the partial state is recoverable. Typically
either re-apply by hand and `INSERT` into `schema_migrations` to mark
it complete, or `rollback --to (N-1)` to clear the partial state, fix
the migration SQL, redeploy.

**Bad release** -- the new image's migrations applied cleanly but the
new code has a bug. Roll back the deployment to the prior image.
Migration is forward-compatible as long as the prior image's code
only reads columns it knew about. If the new migration ADDED a
`NOT NULL` column the old code does not write to, run
`rollback --to <id>` to the last id the old code understands and
redeploy the old image. (CI should have caught this; the rollback
path is break-glass.)

**Schema drift across replicas** -- check `state` against every
replica's PG. The migratus tracking table (`schema_migrations`)
authoritatively records which ids ran. A replica that disagrees with
the others has a manual fix-up needed.

### Down-migrations preserve no data

`down.sql` files DROP the tables they created. Reverting 003 drops
and recreates `scan_runs` and `metrics`, discarding the time-series
history. If you need to preserve scan history through a rollback,
take a Postgres backup (`pg_dump`) before running `rollback`.

## Linting

Run `bin/migrations-lint.sh` from the repo root to check the directory
for naming, pairing, and content invariants. The script needs no Clojure
or database; it works on a fresh checkout.
