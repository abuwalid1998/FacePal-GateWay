#!/usr/bin/env bash
# Configures Vault for FacePal (make vault, after the key ceremony). Idempotent.
# Needs: VAULT_ADDR, VAULT_TOKEN (an operator token from the ceremony, never stored),
#        DB_HOST, DB_PORT, DB_ADMIN_USER, DB_ADMIN_PASSWORD (rotated by Vault straight away).
# Optional: SERVICES and OUTBOX_SERVICES (space separated), DASHBOARD_TENANTS (default: every tenants/*.yaml id),
#           DB_DEFAULT_TTL, DB_MAX_TTL, SKIP_K8S=1 for local tests.
# Each service's database has a NOLOGIN owner role <db>_owner, and one that publishes events a
# NOLOGIN role <db>_cdc for its outbox connector; platform/data/databases.sh makes them, first,
# with the same admin login. Each bank's dashboard BFF has its
# own database dashboard_bff_<tenant> with two NOLOGIN roles, created with the database:
# dashboard_bff_<tenant>_owner (the migration job) and dashboard_bff_<tenant>_app (the pods,
# which cannot change the audit log). See ADR-0031.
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
SERVICES=$(echo " $SERVICES " | sed 's/ dashboard-bff / /g') # per bank, below
# Every service whose deploy values turn the outbox connector on.
if [ -z "${OUTBOX_SERVICES+set}" ]; then
  OUTBOX_SERVICES=$(for f in ../../../services/*/deploy/values.yaml; do
    grep -A1 '^outbox:' "$f" | grep -q 'enabled: true' && echo "$f" | sed -E 's|.*/services/([^/]+)/.*|\1|'
  done | tr '\n' ' ')
fi
[ -n "${SERVICES// /}" ] || { echo "no services need database credentials" >&2; exit 1; }
if [ -z "${DASHBOARD_TENANTS:-}" ]; then
  DASHBOARD_TENANTS=$(sed -n 's/^id: *\([a-z0-9]*\).*/\1/p' ../../../tenants/*.yaml | sort -u | tr '\n' ' ')
fi
DB_DEFAULT_TTL=${DB_DEFAULT_TTL:-1h}
DB_MAX_TTL=${DB_MAX_TTL:-24h}

enable() { vault secrets list -format=json | grep -q "\"$1/\"" || vault secrets enable -path="$1" "$2"; }
enable_auth() { vault auth list -format=json | grep -q "\"$1/\"" || vault auth enable -path="$1" "$2"; }

# Static secrets (banks' client secrets, scheme keys, the platform's own): versioned.
vault secrets list -format=json | grep -q '"kv/"' || vault secrets enable -path=kv -version=2 kv
vault policy write platform-secrets policies/platform-secrets.hcl >/dev/null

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

# A login that owns: every session runs SET ROLE <db>_owner, so the tables it creates belong to
# the owner role, not to a login Vault drops at the end of the lease.
owner_role() { # name, db
  vault write "database/roles/$1" db_name=yugabytedb \
    default_ttl="$DB_DEFAULT_TTL" max_ttl="$DB_MAX_TTL" \
    creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE ${2}_owner; ALTER ROLE \"{{name}}\" SET role = '${2}_owner';" \
    revocation_statements="REASSIGN OWNED BY \"{{name}}\" TO ${2}_owner; DROP OWNED BY \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";" >/dev/null
}

# The outbox connectors' logins (ADR-0084): they may stream changes and read the outbox table,
# through the NOLOGIN role <db>_cdc, and nothing else in the database. A connector signs in again
# only when it restarts, so the lease is a day.
for svc in $OUTBOX_SERVICES; do
  vault write "database/roles/$svc-cdc" db_name=yugabytedb \
    default_ttl="${DB_CDC_TTL:-24h}" max_ttl="${DB_CDC_TTL:-24h}" \
    creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN REPLICATION PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE ${svc//-/_}_cdc;" \
    revocation_statements="DROP ROLE IF EXISTS \"{{name}}\";" >/dev/null
done
for svc in $OUTBOX_SERVICES; do
  echo "path \"database/creds/$svc-cdc\" { capabilities = [\"read\"] }"
done | vault policy write facepal-connect - >/dev/null

for svc in $SERVICES; do
  db=${svc//-/_}
  owner_role "$svc" "$db"
  sed "s/SERVICE/$svc/g" policies/service.hcl.tmpl | vault policy write "$svc" - >/dev/null
done

# One dashboard BFF per bank (ADR-0026, ADR-0031): its own database, logins, policy and signing
# key, so one bank's BFF can neither read another's tables nor sign another's actor headers.
for t in $DASHBOARD_TENANTS; do
  db=dashboard_bff_$t
  # The pods: only what the migrations grant to <db>_app; no ownership, so no trigger switching.
  vault write "database/roles/dashboard-bff-$t" db_name=yugabytedb \
    default_ttl="$DB_DEFAULT_TTL" max_ttl="$DB_MAX_TTL" \
    creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE ${db}_app;" \
    revocation_statements="DROP ROLE IF EXISTS \"{{name}}\";" >/dev/null
  # The migration job (Flyway, an Argo CD pre-sync hook) owns the schema.
  owner_role "dashboard-bff-$t-migrate" "$db"
  sed "s/TENANT/$t/g" policies/dashboard-bff.hcl.tmpl | vault policy write "dashboard-bff-$t" - >/dev/null
  echo "path \"database/creds/dashboard-bff-$t-migrate\" { capabilities = [\"read\"] }" |
    vault policy write "dashboard-bff-$t-migrate" - >/dev/null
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
  # Each bank's BFF runs in its own namespace, dashboard-<tenant>, outside the cells.
  for t in $DASHBOARD_TENANTS; do
    vault write "auth/kubernetes/role/dashboard-bff-$t" \
      bound_service_account_names=dashboard-bff bound_service_account_namespaces="dashboard-$t" \
      policies="dashboard-bff-$t" token_ttl=1h token_max_ttl=4h >/dev/null
    vault write "auth/kubernetes/role/dashboard-bff-$t-migrate" \
      bound_service_account_names=dashboard-bff-migrate bound_service_account_namespaces="dashboard-$t" \
      policies="dashboard-bff-$t-migrate" token_ttl=15m token_max_ttl=30m >/dev/null
  done
  # A cell's reconciliation service reads its own cell's Trino password, never another's (ADR-0086).
  accessor=$(vault auth list -format=json | sed -n '/"kubernetes\/"/,/}/s/.*"accessor": *"\([^"]*\)".*/\1/p')
  sed "s/ACCESSOR/$accessor/" policies/lakehouse-cell.hcl.tmpl | vault policy write lakehouse-cell - >/dev/null
  vault write auth/kubernetes/role/reconciliation policies=reconciliation,lakehouse-cell >/dev/null
  # Kafka Connect runs every service's outbox connector (ADR-0084, ADR-0085).
  vault write auth/kubernetes/role/facepal-connect bound_service_account_names=facepal-connect-connect \
    bound_service_account_namespaces=kafka policies=facepal-connect token_ttl=1h token_max_ttl=24h >/dev/null
  vault policy write cert-manager policies/cert-manager.hcl >/dev/null
  vault write auth/kubernetes/role/cert-manager bound_service_account_names=cert-manager \
    bound_service_account_namespaces=cert-manager policies=cert-manager token_ttl=10m >/dev/null
  vault write auth/kubernetes/role/platform-secrets bound_service_account_names=platform-secrets \
    bound_service_account_namespaces=observability policies=platform-secrets token_ttl=10m >/dev/null
  # The reports' daily build reads dbt's Trino password (ADR-0039); one build lasts under 30 minutes.
  vault policy write reports-build policies/reports-build.hcl >/dev/null
  vault write auth/kubernetes/role/reports-build bound_service_account_names=reports-build \
    bound_service_account_namespaces=data policies=reports-build token_ttl=30m token_max_ttl=1h >/dev/null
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
# Signing: each bank's dashboard BFF signs its actor headers (ES256, ADR-0026) with its own key.
# The public halves go into the bank's tenant file with libs/go/actor/cmd/actor-keys (ADR-0031).
for t in $DASHBOARD_TENANTS; do
  vault read "transit/keys/dashboard-bff-$t" >/dev/null 2>&1 || \
    vault write "transit/keys/dashboard-bff-$t" type=ecdsa-p256 exportable=false allow_plaintext_backup=false >/dev/null
done
echo "Vault configured for: $SERVICES; dashboards: $DASHBOARD_TENANTS"
