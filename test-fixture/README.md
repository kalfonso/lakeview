# Test fixture: local Iceberg lakehouse

A docker-compose stack that produces a real Iceberg lakehouse on local
disk, used as the integration-test target for LakeView's slices. Mirrors
[`kalfonso/open-lakehouse-presentation`](https://github.com/kalfonso/open-lakehouse-presentation)
trimmed to the services LakeView needs.

## What runs

| Service | Port | Role |
|---|---|---|
| `kafka` (KRaft) | 9094 | Broker for `khaos` -> Iceberg sink |
| `schema-registry` | 8081 | Avro schemas for produced topics |
| `ministack` | 4566 | S3 emulator (warehouse bucket) |
| `iceberg-rest` | 8181 | `apache/iceberg-rest-fixture` REST catalog |
| `kafka-connect` | 8083 | Hosts `iceberg-kafka-connect` sinks |
| `trino` | 8080 | Reference engine; also LakeView's own query engine target |
| `lakeview-pg` | 5432 | Postgres 16 -- LakeView's metadata store (catalogs/tables/scan-runs/metrics) |
| `lakeview` | 8090 | LakeView REST API + Health UI, bootstrapped against the iceberg-rest catalog |
| `moto-glue` | 4567 | Glue API emulator via [moto](https://github.com/getmoto/moto) (opt-in: `make fixture-up-glue`) |

`khaos` is invoked from the host (via the bundled `scripts/run-khaos.sh`
into a local venv) and writes Avro records to the cluster.

Excluded from the upstream demo, per issue #32 comment: `nimtable`,
`risingwave`, `datahub`. LakeView is the observability tool; nimtable's
slot in the demo is intentionally left for it.

## Quick start

From repo root:

```bash
make fixture-up                       # start all services (builds kafka-connect)
make fixture-deploy                   # create Iceberg tables + deploy sink connectors
make fixture-generate DURATION=60     # produce 60s of avro records
make fixture-verify                   # ps + connector list + row counts
```

### LakeView UI end-to-end (issue #67)

To bring up the full lakehouse + LakeView (REST API + Health UI) and
have everything pre-wired against the iceberg-rest catalog, use:

```bash
make ui-up CONTAINER_CMD=podman           # builds the lakeview image and starts pg + iceberg-rest + trino + lakeview
make fixture-generate DURATION=60         # seed snapshots so the Health tab has something to render
open http://localhost:8090/               # Health UI auto-loads `iceberg-rest.demo.customers`
```

`make ui-up` waits for `/healthz` before returning. The `lakeview`
container registers `iceberg-rest` (catalog), `demo` (namespace), and
the three demo tables on first start via
`LAKEVIEW_BOOTSTRAP_PROFILE=fixture-rest`. Re-runs are idempotent.

Tear the LakeView pair down without touching the rest of the stack:

```bash
make ui-down CONTAINER_CMD=podman
```

Optional Glue endpoint (only if you want to run the Glue catalog
integration test):

```bash
make fixture-up-glue                  # starts moto-glue on :4567 (S3 + Glue)
LAKEVIEW_GLUE_ENDPOINT=http://localhost:4567 \
LAKEVIEW_S3_ENDPOINT=http://localhost:4567 \
  make test
```

Moto's port 5000 is mapped to host 4567; Moto serves both Glue v2 and
S3 from the same endpoint, so both env vars point at the same URL.

Tear down:

```bash
make fixture-down        # stop containers, keep volumes
make fixture-clean       # stop, remove volumes, drop the .venv
```

Open a Trino shell against the live tables:

```bash
make fixture-trino
trino> SHOW SCHEMAS FROM iceberg;
trino> SELECT * FROM iceberg.demo.customers$snapshots;
```

Run the stack under podman instead of docker by setting `CONTAINER_CMD`
on any fixture target:

```bash
make fixture-up CONTAINER_CMD=podman
make fixture-verify CONTAINER_CMD=podman
make fixture-trino  CONTAINER_CMD=podman
```

The default is `docker`; both `<cmd> compose` and `<cmd> exec` paths in
the Makefile honour the override. The integration tests themselves only
talk to the fixture over HTTP, so the CLI choice is invisible to them.

## Topology and data

`khaos/lakehouse-demo.yaml` produces three correlated topics:

- `customers` (10 keys, slow rate)
- `orders` (1000 keys, faster rate, references `customer_id`)
- `shipments` (500 keys, references `order_id`)

`scripts/create_iceberg_tables.py` pre-creates `demo.customers`,
`demo.orders`, `demo.shipments` partitioned by `kafka_metadata.timestamp`
(day) -- struct partitioning is unsupported by Trino DDL, so we drive
table creation through PyIceberg.

The Iceberg sink connectors under `connectors/` write into those three
tables with `iceberg.tables.evolve-schema-enabled=true`, so each run
adds new snapshots and (over time) schema-evolution history.

## Custom Kafka Connect plugin

`kafka-connect/connector-build` is a Maven module that produces a
fat-jar plus runtime dependencies for the `confluentinc/cp-kafka-connect`
image. It includes:

- `org.apache.iceberg.iceberg-kafka-connect` (1.10.1)
- `iceberg-kafka-connect-transforms` (`KafkaMetadataTransform`)
- `iceberg-aws-bundle` (S3FileIO + AWS SDK)
- Two custom classes mirrored verbatim from the upstream demo:
  - `com.openlakehouse.kafka.connect.converters.IcebergConverter`
    -- AvroConverter that also emits raw `value_bytes` and
    `ce_schemaid` headers.
  - `com.openlakehouse.kafka.connect.transforms.ArchivalMetadataTransform`
    -- adds an `archival_metadata.received_at` column.

The custom classes are not load-bearing for LakeView's metadata-views
queries; they exist to keep parity with the source demo. If we later
prune the fixture they can drop without affecting any of the five
PRD views.

## How LakeView slices use this

Per `CLAUDE.md`, integration tests for each slice hit a real Iceberg
table fixture through the full LakeView stack. This compose file IS
that fixture. Slice 1 (Table health) runs:

```
catalog: iceberg-rest @ http://localhost:8181
engine:  trino @ http://localhost:8080  (catalog: iceberg)
table:   demo.customers (or demo.orders / demo.shipments)
```

Subsequent slices reuse the same stack -- the snapshot history grows
naturally as `khaos` keeps producing, which is what view 2 (Change
timeline) and view 4 (Maintenance debt) need.

## Endpoints cheat-sheet

```bash
# REST catalog
curl http://localhost:8181/v1/config
curl http://localhost:8181/v1/namespaces

# Kafka Connect
curl http://localhost:8083/connectors
curl http://localhost:8083/connectors/iceberg-sink-customers/status

# Trino metadata views
docker exec trino trino --execute \
  "SELECT * FROM iceberg.demo.customers\$snapshots ORDER BY committed_at DESC LIMIT 5"

# S3 warehouse
AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test \
  aws --endpoint-url=http://localhost:4566 s3 ls s3://warehouse/ --recursive
```

## Versions

Pinned to match the upstream demo so the maven build stays reproducible:

- Kafka / Connect / Schema Registry: `confluentinc/cp-* 7.7.8`
- Iceberg: 1.10.1 (REST fixture: latest)
- Trino: 468
- ministack: latest
