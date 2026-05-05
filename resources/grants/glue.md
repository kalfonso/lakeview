# AWS Glue catalog -- LakeView access reference

Applies to AWS Glue used as an Iceberg catalog (the most common
AWS-native Iceberg deployment). Companion to `iceberg-rest.md` for
the REST catalog story; both adapters return identical shapes to
LakeView's `CatalogAdapter` protocol.

The full IAM policy referenced below lives in
[`glue-iam-policy.json`](./glue-iam-policy.json) -- attach it to the
LakeView principal as the starting point and tighten the resource
ARNs / S3 bucket name to your environment.

## What LakeView calls

Slice-1 only invokes these Glue API actions:

| Action               | Used by                            |
|----------------------|------------------------------------|
| `glue:GetDatabases`  | `list-namespaces`                  |
| `glue:GetDatabase`   | `list-tables` (namespace metadata) |
| `glue:GetTables`     | `list-tables`                      |
| `glue:GetTable`      | `current-snapshot`, `load-table-metadata` |

`glue:GetTableVersion` / `glue:GetTableVersions` are listed in the
reference policy because the Iceberg `GlueCatalog` reads table version
history when refreshing a stale handle. They are read-only.

`glue:SearchTables` is included for forward-compatibility with the
schema-evolution slice (PRD view 5) and can be dropped today.

No write actions (`glue:Create*`, `glue:Update*`, `glue:Delete*`,
`glue:Batch*`) are issued by LakeView v1. The reference policy includes
an explicit `Deny` to make this contractual against IAM permission
drift.

## S3 access

LakeView v1 does not read S3 metadata files directly through the Glue
adapter -- the engine layer (`lakeview.engine.trino`) does the heavy
lifting via metadata-view SQL. The reference policy still grants
read-only access to the metadata prefix (`*/metadata/*`) so that the
`load-table-metadata` call can resolve `metadata-location` for the
schema-evolution slice without a fresh permission request.

The reference policy also includes an explicit `Deny` on the data
prefix (`*/data/*`). This is the slice-1 contract: LakeView never
reads data files. Direct-metadata-read mode (DESIGN.md option 1, v3)
will widen the metadata grant only -- the data deny stays.

## Recommended scope

Issue LakeView a role / principal that satisfies all four:

1. **Read-only Glue.** `Get*` only on databases and tables; explicit
   `Deny` on every write verb. The reference policy's `DenyAllWrites`
   statement makes this enforceable.
2. **Scoped to one Glue catalog id.** If you run multiple Glue catalogs
   in the same account (rare; usually only the default account-id
   catalog), restrict the resource ARN to the catalog id you want
   LakeView to observe.
3. **Scoped to one warehouse bucket.** `s3://<bucket>` only; the
   `Resource` ARNs in the policy are placeholders -- replace
   `METADATA_BUCKET` with your actual bucket name.
4. **Time-boxed credentials.** Use IAM role chains (EKS IRSA,
   EC2 instance profile) over static keys. If you must use static
   keys (LocalStack, dev), rotate at the cadence you already use
   for service users.

## Reference: production AWS

```bash
# Create the LakeView IAM role (trust policy targets your compute identity)
aws iam create-role \
  --role-name LakeViewGlueReader \
  --assume-role-policy-document file://lakeview-trust.json

# Attach the read-only policy (adjust ARNs in the JSON first)
aws iam put-role-policy \
  --role-name LakeViewGlueReader \
  --policy-name LakeViewGlueRead \
  --policy-document file://resources/grants/glue-iam-policy.json
```

Then point LakeView at it via the AWS SDK default chain (env, profile,
EKS IRSA, instance profile). The Glue adapter does not accept role
ARNs in config today -- assume-role chains are a v1+ follow-up.

## Reference: LocalStack (LakeView's integration-test target)

LocalStack speaks Glue v2 with no auth. The integration test
(`test/lakeview/catalog/glue_integration_test.clj`) drives this path.
Adapter config:

```clojure
{:id                    "glue-localstack"
 :warehouse             "s3://warehouse/"
 :region                "us-east-1"
 :glue-endpoint         "http://localhost:4566"
 :s3-endpoint           "http://localhost:4566"
 :access-key            "test"
 :secret-key            "test"
 :s3-path-style-access? true
 :glue-skip-archive?    true}
```

The Glue client itself reads credentials from the AWS SDK chain --
export `AWS_ACCESS_KEY_ID=test` and `AWS_SECRET_ACCESS_KEY=test`
before launching the JVM, or set the equivalent system properties
(`aws.accessKeyId`, `aws.secretKey`).

## Verifying the grant

After granting, exercise the policy with the AWS CLI before pointing
LakeView at it:

```bash
PROFILE=lakeview-reader   # or unset, to use the default chain
REGION=us-east-1

aws --profile $PROFILE --region $REGION glue get-databases | head
aws --profile $PROFILE --region $REGION glue get-tables --database-name <db> | head
```

If `get-databases` returns `AccessDeniedException`, the role is missing
`glue:GetDatabases`. If `get-tables` succeeds but `current-snapshot`
fails inside LakeView, the role is missing `glue:GetTable` (singular)
or `s3:GetObject` on the metadata prefix.

## Cross-account note

Cross-account Glue access (LakeView in account A, Glue catalog in
account B) requires either:

- A Glue resource policy on the source account permitting the
  LakeView role, OR
- An assume-role chain that LakeView walks through `sts:AssumeRole`.

v1 supports neither natively. The recommended workaround for v1 is
to deploy LakeView in the same account as the Glue catalog. Cross-
account is on the slice-2+ roadmap.
