#!/usr/bin/env bash
# Run by tests/e2e/run.sh (E2E_STACK_CMD) once the stack is up, with its addresses in STACK_*:
# k6 tests/load/payments.js, then the ledger check, then the risk engine's own latency figures.
# Exits non-zero if a k6 threshold or the ledger check fails.
set -uo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT=${OUT:?}
mkdir -p "$OUT"
MERCHANT_IBAN=PS87SBKA000000000000000900001 # mer_001 at Sandbox Bank A (sim/seed/data)
SINK_PORT=18990

(cd "$ROOT" && go build -o "$STACK_WORK/bin/ledger" ./tests/load/ledger) || exit 1
LEDGER="$STACK_WORK/bin/ledger"
"$LEDGER" sink -addr 127.0.0.1:$SINK_PORT >"$STACK_WORK/log/webhook-sink.log" 2>&1 &
echo $! >"$STACK_WORK/run/webhook-sink.pid"
# The edge's certificate is from the run's CA: k6 (Go) trusts it through SSL_CERT_FILE.
load() { # <rate> <duration> <first customer offset> <customers> [k6 args...]
  local rate=$1 duration=$2 offset=$3 customers=$4
  shift 4
  SSL_CERT_FILE="$STACK_PKI/ca.crt" k6 run --quiet --no-usage-report "$@" \
    -e RATE="$rate" -e DURATION="$duration" -e MIX="$MIX" -e VUS_PER_RATE="${VUS_PER_RATE:-15}" -e LOAD_CUSTOMERS="$customers" -e CUSTOMER_OFFSET="$offset" \
    -e PHONE_URL="$STACK_PHONE_URL" -e ENROL_URL="$STACK_ENROL_URL" -e POS_URL="$STACK_POS_URL" \
    -e ENGINE_URL="$STACK_ENGINE_URL" -e MERCHANT_URL="$STACK_MERCHANT_URL" \
    -e WEBHOOK_URL="http://127.0.0.1:$SINK_PORT/hooks" "$ROOT/tests/load/payments.js"
}
# A warm-up (JIT, connection pools, caches) on the last WARMUP_PHONES load customers; its
# payments end before the measured run starts and are not counted.
WARMUP_PHONES=${WARMUP_PHONES:-1000}
MEASURED=$((LOAD_CUSTOMERS - WARMUP_PHONES))
if [[ "${WARMUP:-30s}" != "0" ]]; then
  echo "== warm-up: ${WARMUP_RATE:-4}/s for ${WARMUP:-30s}"
  load "${WARMUP_RATE:-4}" "${WARMUP:-30s}" "$MEASURED" "$WARMUP_PHONES" --no-thresholds >"$OUT/warmup.txt" 2>&1 || true
  sleep 10
fi
BEFORE=$("$LEDGER" balance -bank "$STACK_BANK_URL" -iban $MERCHANT_IBAN) || exit 1
SINCE=$(date -u +%Y-%m-%dT%H:%M:%SZ)
sleep 1

echo "== measured: $RATE/s for $DURATION"
# The machine's CPU every 5 s: every service and k6 share it, so a busy CPU explains slow answers.
(
  read -r _ u n s i w q sq st _ </proc/stat
  while sleep 5; do
    read -r _ u2 n2 s2 i2 w2 q2 sq2 st2 _ </proc/stat
    busy=$(((u2 + n2 + s2 + q2 + sq2 + st2) - (u + n + s + q + sq + st)))
    idle=$(((i2 + w2) - (i + w)))
    echo "$(date -u +%H:%M:%S) cpu_busy_pct=$((100 * busy / (busy + idle))) load1=$(cut -d' ' -f1 /proc/loadavg)"
    u=$u2 n=$n2 s=$s2 i=$i2 w=$w2 q=$q2 sq=$sq2 st=$st2
  done
) >"$OUT/cpu.txt" &
CPU_SAMPLER=$!
load "$RATE" "$DURATION" 0 "$MEASURED" --summary-export "$OUT/k6-summary.json" 2>&1 | tee "$OUT/k6.txt"
K6=${PIPESTATUS[0]}
kill "$CPU_SAMPLER" 2>/dev/null || true
# k6 puts setup()'s data in the summary: the phones' private keys, FPIDs and device IDs. They are
# test keys made for this run and are never kept (CLAUDE.md): only the metrics stay.
python3 - "$OUT/k6-summary.json" <<'PY'
import json, sys
p = sys.argv[1]
d = json.load(open(p))
json.dump({"metrics": d.get("metrics", {})}, open(p, "w"), indent=1, sort_keys=True)
PY

"$LEDGER" check -root "$ROOT" -db "$STACK_PG/transaction_engine?sslmode=disable" -bank "$STACK_BANK_URL" \
  -first 1 -customers "$MEASURED" -merchant-iban $MERCHANT_IBAN -merchant-before "$BEFORE" -since "$SINCE" \
  -k6 "$OUT/k6-summary.json" -out "$OUT/ledger.json"
LEDGER_EXIT=$?

# The risk engine's own view of its decisions (4.12: p95 under 100 ms).
curl -fsS "$STACK_RISK_MANAGEMENT_URL/actuator/prometheus" | grep -E '^facepal_risk_assessment' >"$OUT/risk-engine-metrics.txt" || true
{
  echo "rate=$RATE duration=$DURATION mix=$MIX started=$SINCE"
  echo "worker_parallelism=${WORKER_PARALLELISM:-8} vus_per_rate=${VUS_PER_RATE:-15}"
  echo "cpus=$(nproc) memory_gb=$(awk '/MemTotal/ {printf "%d", $2/1048576}' /proc/meminfo)"
  echo "k6_exit=$K6 ledger_exit=$LEDGER_EXIT"
} >"$OUT/run.txt"
echo "k6 exit $K6, ledger exit $LEDGER_EXIT; results in $OUT"
[[ $K6 -eq 0 && $LEDGER_EXIT -eq 0 ]]
