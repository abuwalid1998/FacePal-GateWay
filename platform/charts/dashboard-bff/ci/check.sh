#!/usr/bin/env bash
# Render checks for the dashboard BFF chart (ADR-0032), run by scripts/infra.sh: the pods log in
# with the runtime database role and never migrate; only the PreSync job gets the migrate role;
# the chart refuses to render without a tenant, a client or image digests.
set -euo pipefail
cd "$(dirname "$0")/.."
fail() { echo "dashboard-bff chart: $*" >&2; exit 1; }
render() { helm template ci . -f ci/test-values.yaml --namespace dashboard-sbka "$@"; }

dep=$(render --show-only templates/deployment.yaml)
job=$(render --show-only templates/migrate-job.yaml)
grep -q 'vault.hashicorp.com/role: dashboard-bff-sbka$' <<<"$dep" || fail "pods must use Vault role dashboard-bff-sbka"
grep -q 'migrate' <<<"$(grep -v '# ' <<<"$dep")" && fail "the pods must never get the migrate role or mode"
grep -q 'SPRING_FLYWAY_ENABLED, value: "false"' <<<"$dep" || fail "the pods must run with Flyway off"
grep -q 'DB_APP_ROLE, value: "dashboard_bff_sbka_app"' <<<"$dep" || fail "the pods' app role must be the bank's own"
grep -q 'vault.hashicorp.com/role: dashboard-bff-sbka-migrate$' <<<"$job" || fail "the job must use the migrate role"
grep -q 'argocd.argoproj.io/hook: PreSync' <<<"$job" || fail "the job must run before every sync"
grep -q 'FACEPAL_MIGRATE_ONLY, value: "true"' <<<"$job" || fail "the job must run in migration-only mode"
render --show-only templates/networkpolicy.yaml | grep -q 'cidr: "10.50.0.0/24"' || fail "SIEM egress missing"
render --show-only templates/networkpolicy.yaml | grep -q 'cidr: "10.50.1.0/24"' || fail "notification relay egress missing"
grep -q 'RELAY_CA_FILE, value: /vault/secrets/relay-ca.pem' <<<"$dep" || fail "the relay's CA comes from Vault"

refuses() { local why=$1; shift; if render "$@" >/dev/null 2>&1; then fail "rendered without $why"; fi; }
refuses "a tenant" --set tenant=
refuses "a valid tenant ID" --set 'tenant=sbka;drop'
refuses "a client" --set clientId=
refuses "an image digest" --set image.digest=
refuses "a policy image digest" --set policyImage.digest=
for t in ../../../tenants/*.yaml; do
  id=$(basename "$t" .yaml)
  helm template ci . -f ../../../services/dashboard-bff/deploy-bank/values.yaml \
    $( [ -e "../../../services/dashboard-bff/deploy-bank/$id.yaml" ] && echo "-f ../../../services/dashboard-bff/deploy-bank/$id.yaml" ) \
    --set tenant="$id" --set clientId="$id-dashboard" --namespace "dashboard-$id" > /dev/null
  echo "renders: dashboard-$id"
done
echo "dashboard-bff chart checks passed."
