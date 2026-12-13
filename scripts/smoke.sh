#!/usr/bin/env bash
set -euo pipefail

BASE="${BASE:-http://127.0.0.1:18080}"
SECRET="${AGENT_SECRET:-agent-secret}"

echo "== healthz =="
curl -fsS "$BASE/healthz"

echo
echo "== report =="
curl -fsS -X POST "$BASE/api/v1/report" \
  -H "Content-Type: application/json" \
  -H "X-Agent-Secret: $SECRET" \
  --data-binary @src/test/resources/fixtures/report-minimal.json

echo
echo "== nodes =="
curl -fsS "$BASE/api/v1/nodes"

echo
echo "== query range =="
NOW=$(date +%s%3N)
curl -fsS "$BASE/api/v1/query/range?metric=cpu_usage&node=test-host&start=$((NOW - 3600000))&end=$NOW"
