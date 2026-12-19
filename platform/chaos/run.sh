#!/usr/bin/env bash
# Runs one stage W failure experiment on the current kubectl context and keeps its verdict
# (ADR-0051). Start the load first (tests/load/README.md, "In staging") and run the ledger check
# after: the experiment's probes judge the targets while it runs, the ledger judges the money.
#
#   platform/chaos/run.sh pod|node|cell|site [OUT]     OUT defaults to docs/evidence/W/chaos-staging-<failure>
set -euo pipefail
cd "$(dirname "$0")/../.."
failure=${1:?usage: run.sh pod|node|cell|site [OUT]}
file="platform/chaos/experiments/$failure-loss.yaml"
[ -f "$file" ] || { echo "no experiment $file" >&2; exit 2; }
out=${2:-docs/evidence/W/chaos-staging-$failure}
command -v kubectl >/dev/null || { echo "missing tool: kubectl" >&2; exit 2; }

# Litmus and its account exist only where Argo CD put them: clusters that allow chaos, never
# production (platform/bootstrap/applicationsets/chaos.yaml).
kubectl -n litmus get serviceaccount litmus-admin >/dev/null 2>&1 ||
  { echo "this cluster does not allow chaos (no litmus-admin in litmus)" >&2; exit 1; }

engine=$(kubectl create --dry-run=client -o jsonpath='{.metadata.name}' -f "$file")
experiment=$(kubectl create --dry-run=client -o jsonpath='{.spec.experiments[0].name}' -f "$file")
mkdir -p "$out"
kubectl -n litmus delete chaosengine "$engine" --ignore-not-found >/dev/null
started=$(date -u +%Y-%m-%dT%H:%M:%SZ)
kubectl apply -f "$file"
echo "started $engine at $started"

# Wait for the verdict: the experiment's duration plus its probes' end-of-test checks.
result="$engine-$experiment"
for _ in $(seq 1 180); do
  phase=$(kubectl -n litmus get chaosresult "$result" -o jsonpath='{.status.experimentStatus.phase}' 2>/dev/null || true)
  [ "$phase" = Completed ] || [ "$phase" = Error ] && break
  sleep 10
done
kubectl -n litmus get chaosresult "$result" -o yaml >"$out/chaosresult.yaml"
verdict=$(kubectl -n litmus get chaosresult "$result" -o jsonpath='{.status.experimentStatus.verdict}')
{
  echo "failure=$failure engine=$engine started=$started ended=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "context=$(kubectl config current-context) verdict=$verdict"
} >"$out/run.txt"
kubectl -n litmus patch chaosengine "$engine" --type merge -p '{"spec":{"engineState":"stop"}}' >/dev/null
echo "verdict: $verdict (kept in $out); now run the ledger check against the cell (tests/load/README.md)"
[ "$verdict" = Pass ]
