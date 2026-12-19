#!/usr/bin/env bash
# Payments under load against every service as a local process (stage W, W.1, ADR-0051): starts
# the end-to-end stack (tests/e2e/run.sh) with the bank simulator's load payers and full JIT, runs
# tests/load/payments.js (in-store, online, refunds) and then the ledger check, and stops the
# stack. Results go to OUT (docs/evidence/W/load-local-r<RATE> by default). Needs what run.sh
# needs, and k6.
#
#   RATE=10 DURATION=2m tests/load/run-payments.sh
#
# The 4.12 targets are for a cell on its own hardware (1,000 a second) and four cells (2,000 a
# second); one machine running all ~25 processes shows what the code does at a lower rate.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
command -v k6 >/dev/null 2>&1 || { echo "missing: k6 (https://github.com/grafana/k6/releases)"; exit 2; }
export RATE=${RATE:-10} DURATION=${DURATION:-2m} MIX=${MIX:-70,25,5}
export OUT=${OUT:-$ROOT/docs/evidence/W/load-local-r$RATE}
# Payers for the bank simulator (sim/seed LoadPopulation); k6 refuses to start with too few.
export LOAD_CUSTOMERS=${LOAD_CUSTOMERS:-20000}
# The e2e run trades peak speed for start-up time (C1 only); a load run wants the full JIT.
export E2E_JAVA_FLAGS=${E2E_JAVA_FLAGS-}
# The sandbox banks allow 50 requests a second at the cell router; a payment makes two or three.
export E2E_TENANT_RATE=${E2E_TENANT_RATE:-$(( (${RATE%.*} + 1) * 4 + 100 ))}
export E2E_STACK_CMD="${E2E_STACK_CMD:-$ROOT/tests/load/in-stack-payments.sh}"
exec "$ROOT/tests/e2e/run.sh"
