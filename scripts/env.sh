#!/usr/bin/env bash
# The environment make targets (docs/design/techstack.md, "Setting up an environment"):
#   site   ENV SITE   build the site with Terraform (Terragrunt run-all)
#   gitops ENV SITE   install Argo CD and hand it the cluster
#   vault  ENV SITE   wait for Vault, initialise it with HSM auto-unseal, load policies
#   cell   ENV CELL   add a cell file; Argo CD then deploys every service into it
#   smoke  ENV CELL   a test payment from a simulated phone to the iBURAQ simulator
set -euo pipefail
cd "$(dirname "$0")/.."
cmd=${1:?usage: env.sh site|gitops|vault|cell|smoke ENV SITE_OR_CELL}
env=${2:?environment}
target=${3:?site or cell}

need() { for t in "$@"; do command -v "$t" >/dev/null || { echo "missing tool: $t" >&2; exit 2; }; done; }

# Production is changed by a person, never by a script or an agent (stage Y, go-live checklist):
# a terminal must be attached, and Terragrunt asks before it applies.
person_only() {
  if [ "$env" = production ] && ! [ -t 0 ]; then
    echo "production $cmd needs a person at a terminal (docs/golive/checklist.md); refusing" >&2
    exit 1
  fi
}

case "$cmd" in
  site)
    person_only
    need terragrunt terraform
    dir="infra/live/$env/$target"
    [ -d "$dir" ] || { echo "no settings in $dir" >&2; exit 1; }
    if [ "$env" = production ]; then
      # Plan first; the person reads it, and Terragrunt asks again before each stack applies.
      terragrunt run-all plan --terragrunt-working-dir "$dir"
      terragrunt run-all apply --terragrunt-working-dir "$dir"
    else
      terragrunt run-all apply --terragrunt-working-dir "$dir" --terragrunt-non-interactive
    fi
    ;;
  gitops)
    person_only
    need kubectl
    # CHAOS=allowed lets the stage W failure tests run here (platform/chaos); never in production.
    chaos_label=""
    if [ "${CHAOS:-}" = allowed ]; then
      [ "$env" = production ] && { echo "chaos is never allowed in production" >&2; exit 1; }
      chaos_label='    facepal.io/chaos: allowed'
    fi
    # LAKEHOUSE=yes makes this the shared data zone's cluster (ADR-0038). API_CIDR is where its
    # Kubernetes API answers: the VPC's range in infra/live/<env>/<site>/network.
    zone_label="" annotations=""
    if [ "${LAKEHOUSE:-}" = yes ]; then
      [[ "${API_CIDR:-}" =~ ^[0-9.]+/[0-9]+$ ]] || { echo "LAKEHOUSE=yes needs API_CIDR, such as 10.20.0.0/16" >&2; exit 1; }
      zone_label='    facepal.io/zone: data'
      annotations="  annotations: { facepal.io/api-cidr: \"$API_CIDR\" }"
    fi
    kubectl apply -k platform/bootstrap --server-side
    kubectl -n argocd rollout status deploy/argocd-repo-server --timeout=5m
    # Register the cluster itself with its site label so the platform ApplicationSet picks it up.
    kubectl -n argocd apply -f - <<YAML
apiVersion: v1
kind: Secret
metadata:
  name: in-cluster
  labels:
    argocd.argoproj.io/secret-type: cluster
    facepal.io/site: "$target"
    facepal.io/env: "$env"
$chaos_label
$zone_label
$annotations
stringData:
  name: "$env-$target"
  server: https://kubernetes.default.svc
YAML
    echo "Argo CD installed; add-ons sync from platform/*/apps."
    ;;
  vault)
    person_only
    # HSM auto-unseal: only recovery shares exist, each encrypted to one key officer's PGP key.
    # Vault returns them once, at init: they are written to VAULT_INIT_OUT (the ceremony's
    # encrypted removable media, docs/golive/key-ceremony.md), never printed, never in the repository.
    : "${VAULT_RECOVERY_PGP_KEYS:?comma-separated keybase:/path PGP keys of the key officers}"
    : "${VAULT_INIT_OUT:?where the encrypted recovery shares are written, on the ceremony media}"
    out_dir=$(cd "$(dirname "$VAULT_INIT_OUT")" 2>/dev/null && pwd -P) || { echo "VAULT_INIT_OUT: no such directory" >&2; exit 1; }
    case "$out_dir/" in "$(pwd -P)/"*) echo "VAULT_INIT_OUT must be outside the repository" >&2; exit 1 ;; esac
    [ -e "$VAULT_INIT_OUT" ] && { echo "$VAULT_INIT_OUT exists; refusing to overwrite recovery shares" >&2; exit 1; }
    need kubectl
    kubectl -n vault rollout status statefulset/vault --timeout=10m
    if kubectl -n vault exec vault-0 -- vault status -format=json | grep -q '"initialized": false'; then
      (umask 077 && kubectl -n vault exec vault-0 -- vault operator init -recovery-shares=2 -recovery-threshold=2 \
        -recovery-pgp-keys="$VAULT_RECOVERY_PGP_KEYS" -format=json > "$VAULT_INIT_OUT")
      echo "Vault initialised; the encrypted recovery shares are in $VAULT_INIT_OUT for the key officers."
    fi
    echo "Next, by the operator: platform/data/databases.sh, then platform/security/vault/configure.sh."
    ;;
  cell)
    file="platform/cells/$target.yaml"
    [ -e "$file" ] && { echo "$file exists" >&2; exit 1; }
    [[ "$target" =~ ^cell-[0-9]{2}$ ]] || { echo "cell names look like cell-03" >&2; exit 1; }
    cluster="${CLUSTER:-$env-site-b}"
    sed -e "s/CELL_NAME/$target/" -e "s/CLUSTER_NAME/$cluster/" -e "s/SITE_NAME/${SITE:-site-b}/" \
      platform/cells/cell.yaml.tmpl > "$file"
    echo "Created $file. Add the node group to infra/live/$env/*/k8s, commit both; Argo CD deploys."
    ;;
  smoke)
    if [ "$env" = production ]; then
      echo "the production smoke payment is made by people with staff accounts and phones: docs/golive/smoke-payment.md" >&2
      exit 1
    fi
    BASE_URL="${BASE_URL:-https://api.$env.facepal.test}" CELL="$target" ./tests/e2e/run.sh
    ;;
  *) echo "unknown command $cmd" >&2; exit 1 ;;
esac
