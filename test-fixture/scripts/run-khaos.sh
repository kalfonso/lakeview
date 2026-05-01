#!/usr/bin/env bash
# Generate test data into the demo Kafka cluster using khaos-cli.
#
# Installs khaos into a local venv if missing, then runs the lakehouse-demo
# scenario against the docker-compose Kafka + Schema Registry.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FIXTURE_DIR="$(dirname "$SCRIPT_DIR")"

BOOTSTRAP_SERVERS=${BOOTSTRAP_SERVERS:-localhost:9094}
SCHEMA_REGISTRY_URL=${SCHEMA_REGISTRY_URL:-http://localhost:8081}
DURATION=${DURATION:-300}

VENV="$FIXTURE_DIR/.venv"
if [ ! -x "$VENV/bin/khaos" ]; then
  if [ ! -d "$VENV" ]; then
    python3 -m venv "$VENV"
    "$VENV/bin/pip" install --quiet --upgrade pip
  fi
  "$VENV/bin/pip" install --quiet khaos-cli
fi

echo "Khaos: bootstrap=$BOOTSTRAP_SERVERS schema-registry=$SCHEMA_REGISTRY_URL duration=${DURATION}s"
"$VENV/bin/khaos" simulate "$FIXTURE_DIR/khaos/lakehouse-demo.yaml" \
  --bootstrap-servers "$BOOTSTRAP_SERVERS" \
  --schema-registry-url "$SCHEMA_REGISTRY_URL" \
  --duration "$DURATION"
