.PHONY: test repl clean \
        fixture-up fixture-down fixture-clean fixture-deploy fixture-generate \
        fixture-status fixture-verify fixture-trino \
        ui-dev ui-release ui-test

test:
	clojure -X:test

repl:
	clojure -M:test -r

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

FIXTURE := test-fixture
COMPOSE := docker compose -f $(FIXTURE)/docker-compose.yml

fixture-up:
	$(COMPOSE) up -d --build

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

fixture-status:
	$(COMPOSE) ps

fixture-verify:
	@$(COMPOSE) ps
	@echo
	@curl -fsS http://localhost:8083/connectors || echo "(kafka-connect not ready)"
	@echo
	@docker exec trino trino --execute "SELECT 'customers', COUNT(*) FROM iceberg.demo.customers UNION ALL SELECT 'orders', COUNT(*) FROM iceberg.demo.orders UNION ALL SELECT 'shipments', COUNT(*) FROM iceberg.demo.shipments" 2>/dev/null || echo "(trino not ready or tables empty)"

fixture-trino:
	docker exec -it trino trino
