#!/usr/bin/env bash
# The database drills (stage W, W.3, ADR-0051) on the local stack: latency between database
# locations, a point-in-time restore under load, and a failover to a synchronous standby under
# load, each followed by the ledger check (tests/load/db-drills.sh). About 20 minutes.
#
#   tests/load/run-db-drills.sh                    results in docs/evidence/W/db-drills-local
#   DRILLS="restore failover" tests/load/run-db-drills.sh   only these drills
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export OUT=${OUT:-$ROOT/docs/evidence/W/db-drills-local}
export RATE=5 LOAD_CUSTOMERS=${LOAD_CUSTOMERS:-6000} E2E_DB_DRILLS=1
export E2E_STACK_CMD="$ROOT/tests/load/db-drills.sh"
exec "$ROOT/tests/load/run-payments.sh"
