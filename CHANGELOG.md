# Changelog

## Status
Issue #67 -- local execution of LakeView UI end-to-end via docker-compose.

## Completed
- `lakeview.bootstrap/bootstrap!` registers a catalog + namespace + tables
  idempotently and emits scanner targets.
- `lakeview.system/start!` accepts `:bootstrap` and `:scanners` config and
  runs one scanner-loop per target. Engine slot accepts a pre-built
  `QueryEngine` (test injection) or a config map (Trino).
- `LAKEVIEW_BOOTSTRAP_PROFILE=fixture-rest` env var wires the
  iceberg-rest fixture catalog with demo.{customers,orders,shipments}.
- tools.build alias `:build` produces `target/lakeview-uber.jar` via
  `clojure -T:build uber`.
- Multi-stage `Dockerfile` builds the CLJS UI bundle + uberjar and
  ships a non-root JRE runtime image on `:8090`.
- `test-fixture/docker-compose.yml` adds `lakeview-pg` (Postgres 16)
  and `lakeview` services, both gated by `service_healthy` deps.
- `make ui-up` orchestrates the full stack + waits for `/healthz`.

## Failed approaches
- (none)

## Next up
- Manual smoke test: `make ui-up CONTAINER_CMD=podman` then open
  http://localhost:8090/ and verify Health tab loads against demo
  tables.
