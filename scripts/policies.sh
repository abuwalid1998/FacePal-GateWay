#!/usr/bin/env bash
# Policy checks (stage F).
#   test   Kyverno CLI tests (platform/security/kyverno/tests), and the base Helm chart's output
#          checked against the same policies, so every service passes admission by construction.
#          Then the OPA (Rego) policies: every policy/ folder under services/ (ADR-0026), with
#          `opa check --strict` and `opa test`. OPA_BIN overrides the opa on PATH.
#   demo   An unsigned image is refused by verify-image-signatures. Needs registry and Sigstore
#          access, so it runs in CI; it only passes when the refusal is about the signature.
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-test}
OPA_BIN=${OPA_BIN:-opa}
if [ "$mode" = test ]; then
  if command -v "$OPA_BIN" >/dev/null 2>&1; then
    for dir in services/*/policy; do
      [ -d "$dir" ] || continue
      fmt=$("$OPA_BIN" fmt -l "$dir")
      [ -z "$fmt" ] || { echo "Rego not formatted (run opa fmt -w): $fmt"; exit 1; }
      "$OPA_BIN" check --strict "$dir"
      "$OPA_BIN" test "$dir"
    done
  else
    echo "opa not installed: skipping Rego policy tests (CI installs it)"
  fi
fi
if ! command -v kyverno >/dev/null 2>&1; then
  echo "kyverno CLI not installed: skipping policy checks (CI installs it)"
  exit 0
fi
P=platform/security/kyverno
case "$mode" in
  test)
    kyverno test "$P/tests"
    if command -v helm >/dev/null 2>&1; then
      out=$(mktemp -d)
      helm template ci platform/charts/facepal-service -f platform/charts/facepal-service/ci/test-values.yaml \
        --namespace cell-01 > "$out/chart.yaml"
      kyverno apply "$P/policies/disallow-privileged.yaml" "$P/policies/require-limits.yaml" \
        "$P/policies/require-image-digest.yaml" --resource "$out/chart.yaml" \
        --values-file "$P/tests/values.yaml" > "$out/report.txt" 2>&1 || true
      grep -q "fail: 0, warn: 0, error: 0" "$out/report.txt" || {
        cat "$out/report.txt"; echo "The base chart's output violates a policy"; exit 1; }
      echo "Base chart output passes every admission policy."
      helm template ci platform/charts/dashboard-bff -f platform/charts/dashboard-bff/ci/test-values.yaml \
        --namespace dashboard-sbka > "$out/dashboard.yaml"
      kyverno apply "$P/policies/disallow-privileged.yaml" "$P/policies/require-limits.yaml" \
        "$P/policies/require-image-digest.yaml" --resource "$out/dashboard.yaml" \
        --values-file "$P/tests/values.yaml" > "$out/dashboard-report.txt" 2>&1 || true
      grep -q "fail: 0, warn: 0, error: 0" "$out/dashboard-report.txt" || {
        cat "$out/dashboard-report.txt"; echo "The dashboard chart's output violates a policy"; exit 1; }
      echo "Dashboard chart output passes every admission policy."
    fi
    platform/security/vault/test-dynamic-creds.sh
    ;;
  demo)
    out=$(kyverno apply "$P/policies/verify-image-signatures.yaml" --resource "$P/demo/unsigned-pod.yaml" \
      --values-file "$P/tests/values.yaml" 2>&1 || true)
    echo "$out"
    if echo "$out" | grep -Eqi "no signatures found|no matching signatures|signature not found"; then
      echo "Demo passed: the unsigned image was refused for having no valid signature."
    else
      echo "Demo inconclusive: the refusal was not about the signature (network?)"; exit 1
    fi
    ;;
  *) echo "usage: policies.sh test|demo" >&2; exit 1 ;;
esac
