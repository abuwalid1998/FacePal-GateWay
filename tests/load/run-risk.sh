#!/usr/bin/env bash
# Runs the risk engine's k6 latency test against local processes: PostgreSQL, Redis, the model
# server (synthetic baseline) and the risk engine, as one cell's worth on one machine. The stage
# gate (1,000 payments per second per cell, p95 under 100 ms) is measured in a cell; on a laptop
# or a CI runner set RATE lower. Needs: java 21, PostgreSQL binaries, redis-server, k6, python3.
#
#   RATE=300 DURATION=1m tests/load/run-risk.sh
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=$(mktemp -d)
mkdir -p "$WORK/log" "$WORK/run"
cleanup() {
  for f in "$WORK"/run/*.pid; do [[ -f "$f" ]] && kill "$(cat "$f")" 2>/dev/null || true; done
  [[ -d "$WORK/pg" ]] && $AS_PG "$PG_BIN/pg_ctl" -D "$WORK/pg" -m immediate stop >/dev/null 2>&1 || true
  [[ -n "${KEEP_WORK:-}" ]] || rm -rf "$WORK"
}
AS_PG=""
trap cleanup EXIT
need() { command -v "$1" >/dev/null 2>&1 || { echo "missing: $1 ($2)"; exit 2; }; }
need java "JDK 21"; need redis-server "apt install redis-server"; need k6 "https://k6.io"; need python3 "Python 3.11+"
PG_BIN=${PG_BIN:-$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V | tail -1 || true)}
[[ -x "$PG_BIN/pg_ctl" ]] || { echo "missing: PostgreSQL binaries (set PG_BIN)"; exit 2; }
PG_PORT=56432 REDIS_PORT=56380 RISK_PORT=8100 MODEL_PORT=8101

(cd "$ROOT" && ./gradlew -q :services:risk-engine:bootJar)
if [[ -z "${RISK_PYTHON:-}" ]]; then
  python3 -m venv "$WORK/venv" && "$WORK/venv/bin/pip" install -q -r "$ROOT/ml/risk/requirements.txt"
  RISK_PYTHON="$WORK/venv/bin/python"
fi
(cd "$ROOT/ml/risk" && "$RISK_PYTHON" -m facepal_risk train --out "$WORK/model" --version lgbm-load >"$WORK/log/train.log" 2>&1)

if [[ $(id -u) -eq 0 ]]; then AS_PG="runuser -u nobody --"; chown nobody "$WORK"; fi
$AS_PG mkdir -p "$WORK/pg"
$AS_PG "$PG_BIN/initdb" -D "$WORK/pg" -U facepal --auth=trust -E UTF8 --no-sync >/dev/null
$AS_PG "$PG_BIN/pg_ctl" -D "$WORK/pg" -w -l "$WORK/pg/log" start \
  -o "-p $PG_PORT -k $WORK/pg -c listen_addresses=127.0.0.1 -c fsync=off -c max_connections=200" >/dev/null
"$PG_BIN/psql" -q -h 127.0.0.1 -p $PG_PORT -U facepal -d postgres -c "CREATE DATABASE risk_engine"
redis-server --port $REDIS_PORT --bind 127.0.0.1 --save '' --appendonly no >"$WORK/log/redis.log" 2>&1 &
echo $! >"$WORK/run/redis.pid"
(cd "$ROOT/ml/risk" && exec "$RISK_PYTHON" -m facepal_risk serve --model "$WORK/model" --port $MODEL_PORT) >"$WORK/log/model.log" 2>&1 &
echo $! >"$WORK/run/model.pid"
DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/risk_engine DB_USERNAME=facepal DB_PASSWORD= REDIS_HOST=127.0.0.1 REDIS_PORT=$REDIS_PORT \
  RISK_MODEL_URL=http://127.0.0.1:$MODEL_PORT RISK_FEATURES_FILE="$ROOT/ml/features/features.yaml" FACEPAL_TENANTS_DIR="$ROOT/tenants" \
  MANAGEMENT_TRACING_ENABLED=false PORT=$RISK_PORT MANAGEMENT_PORT=9100 SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=40 \
  java -jar "$ROOT/services/risk-engine/build/libs/app.jar" >"$WORK/log/risk-engine.log" 2>&1 &
echo $! >"$WORK/run/risk-engine.pid"
for _ in $(seq 1 120); do curl -fsS -o /dev/null http://127.0.0.1:9100/actuator/health/readiness 2>/dev/null && break; sleep 0.5; done
curl -fsS -o /dev/null http://127.0.0.1:9100/actuator/health/readiness || { tail -30 "$WORK/log/risk-engine.log"; exit 1; }

# A short warm-up (JIT, connection pools, the model's metadata), then the measured run.
k6 run -q --no-usage-report -e RISK_ENGINE_URL=http://127.0.0.1:$RISK_PORT -e RATE=50 -e DURATION=20s -e P95_MS=1000 \
  "$ROOT/tests/load/risk-engine.js" >/dev/null || true
k6 run --no-usage-report -e RISK_ENGINE_URL=http://127.0.0.1:$RISK_PORT -e RATE="${RATE:-1000}" -e DURATION="${DURATION:-2m}" \
  ${K6_SUMMARY:+--summary-export "$K6_SUMMARY"} "$ROOT/tests/load/risk-engine.js"
# The risk engine's own view: assessment latency percentiles and decisions per band.
curl -fsS http://127.0.0.1:9100/actuator/prometheus | grep -E '^facepal_risk_(assessment|decisions)' | head -20 || true
