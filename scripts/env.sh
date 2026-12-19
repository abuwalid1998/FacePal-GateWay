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

case "$cmd" in
  site)
    need terragrunt terraform
    dir="infra/live/$env/$target"
    [ -d "$dir" ] || { echo "no settings in $dir" >&2; exit 1; }
    terragrunt run-all apply --terragrunt-working-dir "$dir" --terragrunt-non-interactive
    ;;
  gitops)
    need kubectl
    # CHAOS=allowed lets the stage W failure tests run here (platform/chaos); never in production.
    chaos_label=""
    if [ "${CHAOS:-}" = allowed ]; then
      [ "$env" = production ] && { echo "chaos is never allowed in production" >&2; exit 1; }
      chaos_label='    facepal.io/chaos: allowed'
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
stringData:
  name: "$env-$target"
  server: https://kubernetes.default.svc
YAML
    echo "Argo CD installed; add-ons sync from platform/*/apps."
    ;;
  vault)
    need kubectl
    kubectl -n vault rollout status statefulset/vault --timeout=10m
    if kubectl -n vault exec vault-0 -- vault status -format=json | grep -q '"initialized": false'; then
      # HSM auto-unseal: only recovery shares exist, and they go straight to the two key
      # officers' PGP keys. Nothing is printed or stored by this script.
      : "${VAULT_RECOVERY_PGP_KEYS:?comma-separated keybase:/path PGP keys of the key officers}"
      kubectl -n vault exec vault-0 -- vault operator init -recovery-shares=2 -recovery-threshold=2 \
        -recovery-pgp-keys="$VAULT_RECOVERY_PGP_KEYS" -format=json > /dev/null
      echo "Vault initialised; recovery shares are encrypted to the key officers."
    fi
    echo "Policies and roles are loaded by the vault-config Argo CD job (platform/security/vault)."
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
    BASE_URL="${BASE_URL:-https://api.$env.facepal.test}" CELL="$target" ./tests/e2e/run.sh
    ;;
  *) echo "unknown command $cmd" >&2; exit 1 ;;
esac
