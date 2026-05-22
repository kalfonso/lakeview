#!/usr/bin/env bash
# Deploy Iceberg sink connectors to Kafka Connect.
#
# Prereqs: docker compose stack from test-fixture/docker-compose.yml is up.
# The demo namespace and tables are created by the iceberg-demo-setup compose
# service before kafka-connect starts; this script only deploys the connectors.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FIXTURE_DIR="$(dirname "$SCRIPT_DIR")"
CONNECTORS_DIR="$FIXTURE_DIR/connectors"

CONNECT_URL=${CONNECT_URL:-http://localhost:8083}
CATALOG_URL=${CATALOG_URL:-http://localhost:8181}

echo "Waiting for Kafka Connect at $CONNECT_URL..."
until curl -fs "$CONNECT_URL/connectors" > /dev/null 2>&1; do
  sleep 5
done

echo "Waiting for Iceberg REST catalog at $CATALOG_URL..."
until curl -fs "$CATALOG_URL/v1/config" > /dev/null 2>&1; do
  sleep 5
done

echo "Deploying Iceberg sink connectors..."
for f in "$CONNECTORS_DIR"/*.json; do
  name=$(python3 -c "import json,sys;print(json.load(open(sys.argv[1]))['name'])" "$f")
  http_code=$(curl -s -o /dev/null -w "%{http_code}" "$CONNECT_URL/connectors/$name")
  if [ "$http_code" = "200" ]; then
    echo "  updating $name"
    python3 -c "import json,sys;print(json.dumps(json.load(open(sys.argv[1]))['config']))" "$f" \
      | curl -fsS -X PUT "$CONNECT_URL/connectors/$name/config" \
          -H "Content-Type: application/json" --data-binary @- > /dev/null
  else
    echo "  creating $name"
    curl -fsS -X POST "$CONNECT_URL/connectors" \
      -H "Content-Type: application/json" --data-binary @"$f" > /dev/null
  fi
done

echo "Connectors deployed:"
curl -fsS "$CONNECT_URL/connectors"
echo
