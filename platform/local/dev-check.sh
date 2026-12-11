#!/usr/bin/env bash
# Reports every local service as green or red (make dev-check). Exit code 1 if any is red.
set -uo pipefail
cd "$(dirname "$0")"
COMPOSE=(docker compose -f docker-compose.yml)
red=0
row() { printf '  %-18s %-6s %s\n' "$1" "$2" "$3"; [ "$2" = green ] || red=1; }

# One-shot jobs must have exited 0; long-running services must be healthy (or running when the
# image has no shell for a health check, in which case an HTTP probe below decides).
ps_json=$("${COMPOSE[@]}" ps -a --format json 2>/dev/null) || { echo "stack is not running: make dev"; exit 1; }
echo "Local stack"
while IFS=$'\t' read -r name state health code; do
  case "$name" in
    dev-secrets|ysql-init|kafka-topics|seed)
      [ "$state" = exited ] && [ "$code" = 0 ] && row "$name" green "done" || row "$name" red "$state (exit $code)";;
    *)
      if [ "$health" = healthy ] || { [ -z "$health" ] && [ "$state" = running ]; }; then
        row "$name" green "${health:-running}"
      else
        row "$name" red "$state ${health}"
      fi;;
  esac
done < <(python3 -c '
import json, sys
raw = sys.stdin.read().strip()
items = json.loads(raw) if raw.startswith("[") else [json.loads(l) for l in raw.splitlines() if l]
for s in items:
    print(s["Service"], s["State"], s.get("Health", ""), s.get("ExitCode", 0), sep="\t")
' <<<"$ps_json")

probe() { curl -sf -o /dev/null --max-time 3 "$2" && row "$1" green "$2" || row "$1" red "$2 unreachable"; }
echo "Endpoints"
probe otel-collector http://localhost:13133/
probe tempo http://localhost:3200/ready
probe grafana http://localhost:3000/api/health
probe schema-registry http://localhost:8081/subjects
# Simulators and services report here once they exist (stages I to L).
# Simulators answer on their API port (health is on an unpublished management port).
probe bank-sim "http://localhost:8091/v1/accounts/PS35SBKA000000000000000000001" 
probe iburaq-sim "http://localhost:8092/v1/reconciliation/2026-01-01"
# The risk model server (stage S) and, when it runs, the risk engine's readiness (db and Redis).
probe risk-model "http://localhost:8101/v2/health/ready"

[ $red = 0 ] && echo "All green." || echo "Something is red: docker compose -f platform/local/docker-compose.yml logs <service>"
exit $red
