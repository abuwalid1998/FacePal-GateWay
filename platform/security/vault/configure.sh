#!/usr/bin/env bash
# Configures Vault for FacePal (make vault, after the key ceremony). Idempotent.
# Needs: VAULT_ADDR, VAULT_TOKEN (an operator token from the ceremony, never stored),
#        DB_HOST, DB_PORT, DB_ADMIN_USER, DB_ADMIN_PASSWORD (rotated by Vault straight away).
# Optional: SERVICES (space separated), DB_DEFAULT_TTL, DB_MAX_TTL, SKIP_K8S=1 for local tests.
set -euo pipefail
cd "$(dirname "$0")"
: "${VAULT_ADDR:?}" "${VAULT_TOKEN:?}" "${DB_HOST:?}" "${DB_ADMIN_USER:?}" "${DB_ADMIN_PASSWORD:?}"
DB_PORT=${DB_PORT:-5433}
# Default: every service whose deploy values ask Vault for database credentials (deploy/ for
# the cells, deploy-pci/ for the token service).
if [ -z "${SERVICES:-}" ]; then
  SERVICES=$(grep -l 'database/creds/' ../../../services/*/deploy/values.yaml ../../../services/*/deploy-*/values.yaml 2>/dev/null \
    | sed -E 's|.*/services/([^/]+)/deploy[^/]*/values.yaml|\1|' | sort -u | tr '\n' ' ')
fi
[ -n "${SERVICES// /}" ] || { echo "no services need database credentials" >&2; exit 1; }
DB_DEFAULT_TTL=${DB_DEFAULT_TTL:-1h}
DB_MAX_TTL=${DB_MAX_TTL:-24h}

enable() { vault secrets list -format=json | grep -q "\"$1/\"" || vault secrets enable -path="$1" "$2"; }
enable_auth() { vault auth list -format=json | grep -q "\"$1/\"" || vault auth enable -path="$1" "$2"; }

# Dynamic database credentials: one role per service, owned by that service's database.
enable database database
vault write database/config/yugabytedb \
  plugin_name=postgresql-database-plugin \
  connection_url="postgresql://{{username}}:{{password}}@${DB_HOST}:${DB_PORT}/postgres?sslmode=${DB_SSLMODE:-require}" \
  username="$DB_ADMIN_USER" password="$DB_ADMIN_PASSWORD" \
  password_authentication=scram-sha-256 \
  allowed_roles="*" >/dev/null
if [ "${ROTATE_ROOT:-1}" = 1 ]; then
  # From here on nobody knows the admin password; only Vault does.
  vault write -force database/rotate-root/yugabytedb >/dev/null
fi

for svc in $SERVICES; do
  db=${svc//-/_}
  vault write "database/roles/$svc" db_name=yugabytedb \
    default_ttl="$DB_DEFAULT_TTL" max_ttl="$DB_MAX_TTL" \
    creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE ${db}_owner;" \
    revocation_statements="REASSIGN OWNED BY \"{{name}}\" TO ${db}_owner; DROP OWNED BY \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";" >/dev/null
  sed "s/SERVICE/$svc/g" policies/service.hcl.tmpl | vault policy write "$svc" - >/dev/null
done

# Workload login: a pod's service account in a cell namespace maps to its service policy; the
# token service's only from the pci namespace (stage T, ADR-0025).
if [ "${SKIP_K8S:-0}" != 1 ]; then
  enable_auth kubernetes kubernetes
  vault write auth/kubernetes/config kubernetes_host="https://kubernetes.default.svc" >/dev/null
  for svc in $SERVICES; do
    ns="cell-*"
    [ "$svc" = token-service ] && ns=pci
    vault write "auth/kubernetes/role/$svc" \
      bound_service_account_names="$svc" bound_service_account_namespaces="$ns" \
      policies="$svc" token_ttl=1h token_max_ttl=4h >/dev/null
  done
  vault policy write cert-manager policies/cert-manager.hcl >/dev/null
  vault write auth/kubernetes/role/cert-manager bound_service_account_names=cert-manager \
    bound_service_account_namespaces=cert-manager policies=cert-manager token_ttl=10m >/dev/null
fi

# Internal PKI for cert-manager; the root lives offline/in the HSM, this is the intermediate.
enable pki_int pki
vault secrets tune -max-lease-ttl=8760h pki_int >/dev/null
vault write pki_int/roles/facepal-internal allowed_domains="svc,svc.cluster.local,facepal.internal" \
  allow_subdomains=true max_ttl=720h key_type=ec key_bits=256 >/dev/null

# Transit for application-level encryption (FPID vault fields, stage K, ADR-0015; webhook
# secrets and push tokens in the notification service, stage N, ADR-0018; the schemes' token
# references in the token service, stage T, ADR-0025).
# Derived keys: every ciphertext is bound to a context (tenant/FPID), so it cannot be moved to
# another customer's row. Keys are not exportable; in the sites Transit is backed by the HSM.
enable transit transit
for k in fpid-vault transaction-engine notifications token-service; do
  vault read "transit/keys/$k" >/dev/null 2>&1 || \
    vault write -f "transit/keys/$k" derived=true exportable=false allow_plaintext_backup=false >/dev/null
done
echo "Vault configured for: $SERVICES"
