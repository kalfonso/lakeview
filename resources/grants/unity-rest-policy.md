# Unity Catalog OSS REST endpoint - LakeView access pattern

Unity Catalog can run as an OSS REST catalog endpoint outside Databricks
(https://github.com/unitycatalog/unitycatalog). When LakeView talks to
that endpoint instead of Databricks SQL, the `databricks.sql` script
does not apply: there is no SQL DCL surface and no `BROWSE` privilege.

Instead, Unity OSS exposes its own grant model over REST. The intent
below maps cleanly to LakeView's needs.

## Required principal

Create a service principal in Unity (POST `/api/2.1/unity-catalog/principals`):

```json
{
  "name": "lakeview-svc",
  "display_name": "LakeView observer",
  "description": "Read-only principal for the LakeView product. Reads catalog and table metadata; does not read row data."
}
```

Capture the resulting credential (token or OAuth client) and store it
in your secrets manager. LakeView reads it from the configured
`unity.token` property.

## Grants

Unity OSS uses the same privilege names as the Databricks-managed
service. Grant via REST (`PUT /api/2.1/unity-catalog/permissions/...`)
or via the `unity` CLI:

```bash
unity permission grant --securable_type catalog \
  --full_name analytics \
  --principal lakeview-svc \
  --privileges USE_CATALOG,BROWSE

unity permission grant --securable_type schema \
  --full_name "analytics.*" \
  --principal lakeview-svc \
  --privileges USE_SCHEMA,BROWSE
```

`BROWSE` is the load-bearing grant: it exposes table existence, schema,
properties, snapshot count, and file count without granting `SELECT`.

## What LakeView does NOT need

- `SELECT` on any table (LakeView never reads row data via Unity OSS).
- `MODIFY`, `CREATE TABLE`, `MANAGE` on any securable.
- `ALL_PRIVILEGES` (avoid even when convenient; the explicit list above
  is the smallest set that lets LakeView function).

## Verifying

After granting, smoke-test as the lakeview-svc principal:

```bash
curl -H "Authorization: Bearer $LAKEVIEW_SVC_TOKEN" \
  "$UNITY_HOST/api/2.1/unity-catalog/tables?catalog_name=analytics&schema_name=public"
```

Should list tables with their metadata. Reading row data
(`/api/2.1/unity-catalog/temporary-table-credentials`) should fail with
`PERMISSION_DENIED`.
