#!/usr/bin/env bash
# The local chaos drill (stage W, W.2, ADR-0051): payments under load while tests/load/chaos-local.sh
# kills and restarts the engine, payment requests, the risk engine, Redis, Bank B's connector,
# PostgreSQL and the FPID vault, one after another. Every 10th payer's first payment is made to
# go UNKNOWN at iBURAQ (drop-accept), so status inquiries run through the failures too.
#
#   tests/load/run-chaos.sh                  RATE=5 for 6 minutes, results in docs/evidence/W/chaos-local
#
# It passes when chaos-local.sh brought every process back, the ledger check finds no payment lost
# or doubled and nothing held, and 99% of unknown statuses were resolved within 60 s. k6's own
# thresholds are reported but not applied: requests in flight when a process dies fail.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export RATE=${RATE:-5} DURATION=${DURATION:-6m}
export OUT=${OUT:-$ROOT/docs/evidence/W/chaos-local}
export DURING="$ROOT/tests/load/chaos-local.sh" ARM_EVERY=${ARM_EVERY:-10} LOAD_THRESHOLDS=0 LEDGER_GRACE=${LEDGER_GRACE:-4m}
export LOAD_CUSTOMERS=${LOAD_CUSTOMERS:-3000}
export E2E_STACK_CMD="$ROOT/tests/load/in-stack-payments.sh"
exec "$ROOT/tests/load/run-payments.sh"
