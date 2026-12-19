#!/usr/bin/env bash
# Stage W's security checks against the local stack (W.4, ADR-0051): starts the end-to-end stack
# (tests/e2e/run.sh), runs tests/security (build tag security) against every production service
# and the connector's TLS port, and keeps the results in OUT
# (docs/evidence/W/security-local/ by default). Each test is named after the ASVS 4.0.3
# requirement it proves; docs/security/asvs.yaml points back to it.
#
#   tests/security/run.sh
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
export OUT=${OUT:-$ROOT/docs/evidence/W/security-local}
mkdir -p "$OUT"
export E2E_STACK_CMD="cd '$ROOT' && go test -tags security -count=1 -v ./tests/security/ 2>&1 | tee '$OUT/go-test.txt'; exit \${PIPESTATUS[0]}"
exec "$ROOT/tests/e2e/run.sh"
