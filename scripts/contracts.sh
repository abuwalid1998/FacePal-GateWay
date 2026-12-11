#!/usr/bin/env bash
# Contract checks (stage C).
#   lint      Spectral with contracts/.spectral.yaml
#   test      every schema parses, every example validates (Go tests in contracts/)
#   breaking  oasdiff against a base ref; fails on any breaking change
#   mock-check  start Prism for every spec and call every operation
#   mock        Prism mock server for one spec
set -euo pipefail
cd "$(dirname "$0")/.."
cmd="${1:-test}"
case "$cmd" in
  lint)
    npx --yes @stoplight/spectral-cli@6.14.2 lint --fail-severity=warn \
      --ruleset contracts/.spectral.yaml contracts/openapi/*.yaml contracts/connector/*.yaml contracts/pci/*.yaml
    ;;
  test)
    go test ./contracts/...
    ;;
  breaking)
    base="${2:-origin/main}"
    work="$(mktemp -d)"
    for f in contracts/openapi/*.yaml contracts/connector/*.yaml contracts/pci/*.yaml; do
      if git cat-file -e "$base:$f" 2>/dev/null; then
        git show "$base:$f" > "$work/$(basename "$f")"
        oasdiff breaking --fail-on ERR "$work/$(basename "$f")" "$f"
      else
        echo "new contract $f: nothing to compare"
      fi
    done
    ;;
  mock-check)
    python3 scripts/mock_check.py
    ;;
  mock)
    spec="${2:-contracts/openapi/payment-v1.yaml}"
    npx --yes @stoplight/prism-cli@5.12.0 mock -h 0.0.0.0 -p "${PORT:-4010}" "$spec"
    ;;
  *) echo "usage: $0 lint|test|breaking [base-ref]|mock-check|mock [spec]" >&2; exit 2 ;;
esac
