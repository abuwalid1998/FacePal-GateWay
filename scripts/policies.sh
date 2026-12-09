#!/usr/bin/env bash
# Policy tests (stage F): Kyverno CLI tests under platform/security/kyverno/tests.
set -euo pipefail
cd "$(dirname "$0")/.."
if ! command -v kyverno >/dev/null 2>&1; then
  echo "kyverno CLI not installed: skipping policy tests (CI installs it)"
  exit 0
fi
kyverno test platform/security/kyverno/tests
