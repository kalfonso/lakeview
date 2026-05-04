# Iceberg REST catalog -- LakeView access reference

Applies to any Iceberg REST catalog (Polaris, Nessie, Snowflake-managed,
Tabular, the open-source `apache/iceberg-rest-fixture`). The REST spec
itself is engine-agnostic; the access model below is the LakeView-side
contract. Follow your catalog vendor's own RBAC docs for how to attach
the LakeView principal to a role with the privileges below.

## What LakeView calls

Slice-1 (this PR) only invokes these REST verbs:

| Verb + path                                                 | Used by              |
|-------------------------------------------------------------|----------------------|
| `GET /v1/config`                                            | catalog probe        |
| `GET /v1/{prefix}/namespaces`                               | `list-namespaces`    |
| `GET /v1/{prefix}/namespaces/{namespace}/tables`            | `list-tables`        |
| `GET /v1/{prefix}/namespaces/{namespace}/tables/{table}`    | `current-snapshot`, `load-table-metadata` |

No write verbs (`POST`/`PUT`/`DELETE`) and no `metadata-location` updates
are issued by LakeView v1. Granting a write-capable token is unnecessary
and should be refused on review.

## Recommended scope

Issue LakeView a token that satisfies all three:

1. **Read-only**. The token's role grants `LIST` and `READ` on the
   namespaces and tables it should observe, and is denied write,
   commit, and DDL verbs.
2. **Scoped by namespace prefix** where the catalog supports it
   (Polaris's `CATALOG_ROLE` granted on a parent namespace covers
   children). Slice-1 does not write nested namespaces, but reads do
   recurse one level today.
3. **Time-boxed**. Rotate at the cadence you already use for service
   tokens. LakeView re-reads `:token` from config on system start; it
   does not currently refresh mid-session.

## Storage credentials

If your catalog returns vended S3 credentials (Polaris, Tabular, vended
Glue), LakeView v1 does not exercise them -- the REST adapter only
reads catalog responses, never the metadata.json or manifest files
themselves. v3 ("direct metadata read", DESIGN.md option 1) is the
phase that needs storage-prefix IAM. Skip that grant in v1 unless you
plan to opt in to v3.

If your catalog does not vend credentials, LakeView still does not need
S3 credentials for slice-1 reads. The `:s3-endpoint` / `:s3-region` /
`:s3-access-key` adapter knobs are passthrough so future slices
(metadata-read mode) can reuse the same config without a rewrite.

## Reference: Polaris

```sql
-- Create a service principal for LakeView and grant catalog-scoped read.
CREATE PRINCIPAL lakeview_reader;
CREATE PRINCIPAL_ROLE lakeview_reader_role;
GRANT PRINCIPAL_ROLE lakeview_reader_role TO PRINCIPAL lakeview_reader;

-- Catalog-level read-only role.
CREATE CATALOG_ROLE lakeview_catalog_reader IN CATALOG <catalog_name>;
GRANT CATALOG_PRIVILEGE TABLE_LIST   ON CATALOG <catalog_name> TO CATALOG_ROLE lakeview_catalog_reader;
GRANT CATALOG_PRIVILEGE TABLE_READ   ON CATALOG <catalog_name> TO CATALOG_ROLE lakeview_catalog_reader;
GRANT CATALOG_PRIVILEGE NAMESPACE_LIST ON CATALOG <catalog_name> TO CATALOG_ROLE lakeview_catalog_reader;
GRANT CATALOG_ROLE lakeview_catalog_reader IN CATALOG <catalog_name>
  TO PRINCIPAL_ROLE lakeview_reader_role;
```

Then issue an OAuth client_credentials token to `lakeview_reader` and
hand it to LakeView via `:token` (or use `:credential` for
client_id:client_secret bootstrap).

## Reference: Nessie

Nessie's privilege model centers on reference (branch/tag) access:

- Grant `READ_ENTITY` and `LIST_REFERENCE` to the role LakeView uses.
- Deny `COMMIT`, `CREATE_REFERENCE`, `DELETE_REFERENCE`, `MERGE`.
- Use a server-issued token via your IDP integration; LakeView accepts
  it through `:token`.

## Reference: open-source `iceberg-rest-fixture` (test only)

The fixture image ships without auth. LakeView's adapter therefore needs
no token. Pass only `:uri`, `:warehouse`, and the S3-fixture knobs
(`:s3-endpoint`, `:s3-access-key`, `:s3-secret-key`,
`:s3-path-style-access? true`).

## Verifying the grant

After granting, exercise it with `curl` before pointing LakeView at it:

```bash
TOKEN="..."
BASE="https://catalog.example/v1"

curl -fsS -H "Authorization: Bearer $TOKEN" "$BASE/config"
curl -fsS -H "Authorization: Bearer $TOKEN" "$BASE/namespaces"
curl -fsS -H "Authorization: Bearer $TOKEN" "$BASE/namespaces/<ns>/tables"
curl -fsS -H "Authorization: Bearer $TOKEN" "$BASE/namespaces/<ns>/tables/<t>"
```

All four should return `2xx`. If the last returns `403`, your role has
`LIST` but not `READ` -- LakeView needs both.
