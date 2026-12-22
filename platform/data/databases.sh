#!/usr/bin/env bash
# Makes every service's database and its NOLOGIN roles (ADR-0085), once per site after YugabyteDB is
# up and before platform/security/vault/configure.sh, with the same admin login (Vault changes its
# password straight afterwards). Running it again changes nothing.
#   <db>_owner   owns the database and its tables; the service's own logins act as it
#   <db>_cdc     may read the outbox, for services that publish events (ADR-0084)
#   <db>_app     a bank's dashboard BFF: only what its migrations grant (ADR-0031)
# Needs: psql, DB_HOST, DB_ADMIN_USER, DB_ADMIN_PASSWORD. Optional: DB_PORT, DB_SSLMODE, SERVICES,
#        OUTBOX_SERVICES, DASHBOARD_TENANTS (as configure.sh).
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${DB_HOST:?}" "${DB_ADMIN_USER:?}" "${DB_ADMIN_PASSWORD:?}"
if [ -z "${SERVICES:-}" ]; then
  SERVICES=$(grep -l 'database/creds/' services/*/deploy/values.yaml services/*/deploy-*/values.yaml |
    sed -E 's|services/([^/]+)/.*|\1|' | sort -u | grep -v '^dashboard-bff$' | tr '\n' ' ')
fi
if [ -z "${OUTBOX_SERVICES+set}" ]; then
  OUTBOX_SERVICES=$(for f in services/*/deploy/values.yaml; do
    grep -A1 '^outbox:' "$f" | grep -q 'enabled: true' && echo "$f" | sed -E 's|services/([^/]+)/.*|\1|'
  done | tr '\n' ' ')
fi
if [ -z "${DASHBOARD_TENANTS:-}" ]; then
  DASHBOARD_TENANTS=$(sed -n 's/^id: *\([a-z0-9]*\).*/\1/p' tenants/*.yaml | sort -u | tr '\n' ' ')
fi
sql() {
  PGPASSWORD=$DB_ADMIN_PASSWORD PGSSLMODE=${DB_SSLMODE:-require} \
    psql -h "$DB_HOST" -p "${DB_PORT:-5433}" -U "$DB_ADMIN_USER" -d postgres -v ON_ERROR_STOP=1 -qtA "$@"
}
exists() { [ "$(sql -c "SELECT 1 FROM $1 WHERE $2 = '$3'")" = 1 ]; }
role() { # name: the admin (from now on Vault) may put logins in it
  exists pg_roles rolname "$1" || sql -c "CREATE ROLE $1 NOLOGIN"
  sql -c "GRANT $1 TO \"$DB_ADMIN_USER\" WITH ADMIN OPTION" 2>/dev/null
}
database() {
  role "$1_owner"
  exists pg_database datname "$1" || sql -c "CREATE DATABASE $1 OWNER $1_owner"
  sql -c "REVOKE CONNECT ON DATABASE $1 FROM PUBLIC" -c "GRANT CONNECT ON DATABASE $1 TO $1_owner"
}
for s in $SERVICES; do database "${s//-/_}"; done
for s in $OUTBOX_SERVICES; do
  role "${s//-/_}_cdc"
  sql -c "GRANT CONNECT ON DATABASE ${s//-/_} TO ${s//-/_}_cdc"
done
for t in $DASHBOARD_TENANTS; do
  role "dashboard_bff_${t}_app"
  database "dashboard_bff_$t"
done
echo "databases ready: $SERVICES$(printf 'dashboard_bff_%s ' $DASHBOARD_TENANTS)"
