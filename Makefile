.PHONY: test repl clean run \
        fixture-up fixture-up-glue fixture-down fixture-clean fixture-deploy fixture-generate \
        fixture-evolve-schema \
        fixture-status fixture-verify \
        ui-dev ui-release ui-test \
        ui-up ui-up-wait ui-down

test:
	clojure -X:test

repl:
	clojure -M:test -r

# Boot the slice 1 system (REST API + UI) against the docker fixture.
# Requires Postgres on localhost:5433 (lakeview/lakeview/lakeview) and
# the iceberg-rest container from `make fixture-up`. Post-#90 Trino
# is no longer wired -- every metric comes off the Iceberg Java SDK
# via the catalog adapter.
# LAKEVIEW_PROFILE=dev unlocks the fixture default for LAKEVIEW_PG_URL.
run:
	LAKEVIEW_PROFILE=dev clojure -M -e "(require 'lakeview.main) (lakeview.main/-main)"

clean:
	rm -rf target .cpcache .shadow-cljs resources/public/js

# ---------- ClojureScript UI (slice 1 Health tab; issue #40) ----------
# `make ui-dev`     - hot-reload watch + dev http on :8280, paired
#                     with the REST backend from #39.
# `make ui-release` - production-style minified bundle into
#                     resources/public/js (served by the backend).
# `make ui-test`    - one-shot node-test run for the panel renderer.

ui-dev:
	npx shadow-cljs watch app

ui-release:
	npx shadow-cljs release app

ui-test:
	npx shadow-cljs compile test

# ---------- Test fixture (docker-compose Iceberg lakehouse) ----------
# See test-fixture/README.md for what runs and how the slices use it.
#
# CONTAINER_CMD selects the OCI runtime CLI. Auto-detected: podman if
# available on PATH, docker otherwise. Override explicitly if needed:
#   make fixture-up CONTAINER_CMD=docker
# Both `<cmd> compose` and `<cmd> exec` paths honour the override.

FIXTURE := test-fixture
CONTAINER_CMD ?= $(shell command -v podman > /dev/null 2>&1 && echo podman || echo docker)
COMPOSE := $(CONTAINER_CMD) compose -f $(FIXTURE)/docker-compose.yml

fixture-up:
	$(COMPOSE) up -d --build

# Brings up the optional moto Glue endpoint (port 4567) used by
# `lakeview.catalog.glue-integration-test`. Skipped by default because
# Glue is not part of the core ingest path.
fixture-up-glue:
	$(COMPOSE) --profile glue up -d moto-glue moto-glue-setup

fixture-down:
	$(COMPOSE) down

fixture-clean:
	$(COMPOSE) down -v
	rm -rf $(FIXTURE)/.venv

fixture-deploy:
	$(FIXTURE)/scripts/deploy-connectors.sh

# Override duration with: make fixture-generate DURATION=60
DURATION ?= 300
fixture-generate:
	DURATION=$(DURATION) $(FIXTURE)/scripts/run-khaos.sh

# Evolve the demo `customers` table to populate the Schema-evolution
# tab (#97) with add / type-change / rename rows. Idempotent: rerunning
# converges to the same schema. Reuses the PyIceberg venv that
# fixture-deploy created; if it's missing the script prints the
# remediation step.
fixture-evolve-schema:
	@if [ ! -x "$(FIXTURE)/.venv/bin/python" ]; then \
		echo "PyIceberg venv missing; run 'make fixture-deploy' first."; \
		exit 1; \
	fi
	$(FIXTURE)/.venv/bin/python $(FIXTURE)/scripts/evolve_demo_schema.py

fixture-status:
	$(COMPOSE) ps

fixture-verify:
	@$(COMPOSE) ps
	@echo
	@curl -fsS http://localhost:8083/connectors || echo "(kafka-connect not ready)"
	@echo
	@curl -fsS http://localhost:8181/v1/namespaces/demo/tables || echo "(iceberg-rest not ready)"

# ---------- LakeView UI end-to-end via docker-compose (issue #67) ----------
# Brings up the FULL test fixture (Kafka, Schema Registry, ministack,
# Iceberg REST, Trino, kafka-connect, lakeview-pg) plus the LakeView
# container itself, then deploys the demo connectors so the Health,
# Storage, and Schema tabs have something to render.
#
#   make ui-up                                    # full stack + UI
#   make ui-up CONTAINER_CMD=podman               # under podman
#
# The `lakeview` service registers the iceberg-rest catalog with
# demo.{customers,orders,shipments} via LAKEVIEW_BOOTSTRAP_PROFILE=fixture-rest.
# Wait for /healthz, then seed snapshots so the Health tab has data.
ui-up:
	$(COMPOSE) up -d --build
	$(MAKE) ui-up-wait
	$(FIXTURE)/scripts/deploy-connectors.sh
	@echo
	@echo "LakeView UI is at http://localhost:8090/"
	@echo "Seed snapshots with: make fixture-generate DURATION=60 CONTAINER_CMD=$(CONTAINER_CMD)"

ui-up-wait:
	@echo "waiting for lakeview /healthz ..."
	@for i in $$(seq 1 60); do \
	  curl -fsS -o /dev/null http://localhost:8090/healthz && echo " ok" && exit 0; \
	  sleep 2; \
	done; \
	echo " timed out"; exit 1

# Symmetric: tear down everything `ui-up` brought up. Volumes are kept
# (`make fixture-clean` is the destructive variant for a clean slate).
ui-down:
	$(COMPOSE) down
