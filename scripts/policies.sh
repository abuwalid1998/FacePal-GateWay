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
    # The CLI (1.13) exits 0 even when a result differs from the expected one; it says so only
    # in the detailed table ("Want fail, got pass"), so the check reads that. It also passes a
    # result for a rule that never ran ("Excluded", e.g. a misspelt rule name).
    report=$(kyverno test "$P/tests" --detailed-results 2>&1) || { echo "$report"; exit 1; }
    echo "$report" | grep -a "Test Summary"
    if echo "$report" | grep -aqE "Want |Excluded"; then
      echo "$report" | grep -aE "Want |Excluded"; echo "A Kyverno test result differs from the expected one, or its rule never ran"; exit 1
    fi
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
      # Every service as deployed (deploy/ into a cell, the token service into pci, the router
      # into the edge), against the same policies and workload identity (ADR-0052).
      checked=0
      for v in services/*/deploy/values.yaml services/token-service/deploy-pci/values.yaml \
        services/cell-router/deploy-edge/values.yaml; do
        case "$v" in
          */deploy-pci/*) ns=pci; extra=() ;;
          */deploy-edge/*) ns=edge; extra=() ;;
          *) ns=cell-01; extra=(--set cell=cell-01) ;;
        esac
        # helm template leaves metadata.namespace out; the policies' namespace selectors need it.
        helm template ci platform/charts/facepal-service -f "$v" "${extra[@]}" --namespace "$ns" \
          | sed "/^metadata:\$/a\\  namespace: $ns" > "$out/svc.yaml"
        # As a cluster runs it: with the containers Vault's injector adds (ADR-0092).
        python3 "$P/tests/with_vault_agent.py" "$ns" < "$out/svc.yaml" > "$out/svc-agent.yaml"
        kyverno apply "$P/policies/disallow-privileged.yaml" "$P/policies/require-limits.yaml" \
          "$P/policies/require-image-digest.yaml" "$P/policies/require-workload-identity.yaml" \
          --resource "$out/svc-agent.yaml" --values-file "$P/tests/values.yaml" > "$out/svc-report.txt" 2>&1 || true
        grep -q "pass: [1-9][0-9]*, fail: 0, warn: 0, error: 0" "$out/svc-report.txt" || {
          cat "$out/svc-report.txt"; echo "$v: the deployed service violates a policy"; exit 1; }
        # The workload-identity rules (SVID present, Envoy's account not used) must both have judged
        # every workload the policy names, so a passing total cannot come from the other policies.
        name=$(awk '/^kind: Deployment/{d=1} d&&/app.kubernetes.io\/name:/{print $2; exit}' "$out/svc.yaml")
        if grep -A2 'operator: AnyIn' "$P/policies/require-workload-identity.yaml" | grep -Eq "[[ ]${name}[],]"; then
          kyverno apply "$P/policies/require-workload-identity.yaml" --resource "$out/svc.yaml" \
            --values-file "$P/tests/values.yaml" > "$out/wid.txt" 2>&1 || true
          grep -q "pass: 2, fail: 0, warn: 0, error: 0" "$out/wid.txt" || {
            cat "$out/wid.txt"; echo "$v: the workload-identity rule did not pass $name"; exit 1; }
          checked=$((checked + 1))
        fi
      done
      # And it refuses a named service rendered without its SVID.
      helm template ci platform/charts/facepal-service -f services/trust-engine/deploy/values.yaml \
        --set cell=cell-01 --set workloadTLS.enabled=false --namespace cell-01 \
        | sed "/^metadata:\$/a\\  namespace: cell-01" > "$out/nosvid.yaml"
      kyverno apply "$P/policies/require-workload-identity.yaml" --resource "$out/nosvid.yaml" \
        --values-file "$P/tests/values.yaml" > "$out/nosvid.txt" 2>&1 || true
      grep -q "pass: 1, fail: 1," "$out/nosvid.txt" || {
        cat "$out/nosvid.txt"; echo "A service without its SVID was admitted"; exit 1; }
      echo "Every service's deployment passes every admission policy; workload identity checked on $checked named workloads, and refused without an SVID."
      # The risk models: the pods KServe makes of the chart's InferenceServices (ADR-0091). Five
      # rules judge each of the three: digest, privileges (2), limits and the proxy.
      helm template ci platform/charts/risk-model -f platform/charts/risk-model/ci/canary-values.yaml \
        | python3 "$P/tests/predictor_pods.py" > "$out/ml.yaml"
      kyverno apply "$P/policies/disallow-privileged.yaml" "$P/policies/require-limits.yaml" \
        "$P/policies/require-image-digest.yaml" "$P/policies/require-workload-identity.yaml" \
        --resource "$out/ml.yaml" --values-file "$P/tests/values.yaml" > "$out/ml-report.txt" 2>&1 || true
      grep -q "pass: 15, fail: 0, warn: 0, error: 0" "$out/ml-report.txt" || {
        cat "$out/ml-report.txt"; echo "The risk models' pods violate a policy, or a rule never judged them"; exit 1; }
      echo "The risk models' pods pass every admission policy."
      helm template ci platform/charts/dashboard-bff -f platform/charts/dashboard-bff/ci/test-values.yaml \
        --namespace dashboard-sbka | python3 "$P/tests/with_vault_agent.py" dashboard-sbka > "$out/dashboard.yaml"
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
