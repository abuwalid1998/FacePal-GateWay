#!/usr/bin/env bash
# Proves the stage F claim "a pod gets a database password from Vault that expires", without a
# cluster: a throwaway PostgreSQL and a Vault dev server, both in a temp dir, configured by the
# real configure.sh. Every credential is generated here and discarded at exit.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
PGBIN=${PGBIN:-$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V | tail -1)}
command -v vault >/dev/null && [ -x "$PGBIN/postgres" ] || { echo "needs vault and PostgreSQL; skipping"; exit 0; }
work=$(mktemp -d); port=$((20000 + RANDOM % 10000)); vport=$((port + 1))
cleanup() { [ -n "${vpid:-}" ] && kill "$vpid" 2>/dev/null || true; "${runas[@]}" "$PGBIN/pg_ctl" -D "$work/pg" stop -m immediate >/dev/null 2>&1 || true; rm -rf "$work"; }
runas=()
trap cleanup EXIT
admin_pw=$(head -c 18 /dev/urandom | base64 | tr -d '/+=')
[ "$(id -u)" = 0 ] && { chown -R nobody "$work" 2>/dev/null || true; runas=(runuser -u nobody --); chmod 777 "$work"; }
echo "$admin_pw" > "$work/pw"; chmod 644 "$work/pw"
"${runas[@]}" "$PGBIN/initdb" -D "$work/pg" -U admin --pwfile="$work/pw" --auth=scram-sha-256 >/dev/null
"${runas[@]}" "$PGBIN/pg_ctl" -D "$work/pg" -o "-p $port -k $work -c listen_addresses=127.0.0.1" -l "$work/pg.log" start >/dev/null
export PGPASSWORD=$admin_pw
psql -h 127.0.0.1 -p "$port" -U admin -d postgres -q \
  -c "CREATE ROLE trust_engine_owner NOLOGIN" -c "CREATE DATABASE trust_engine OWNER trust_engine_owner" \
  -c "GRANT trust_engine_owner TO admin WITH ADMIN OPTION"

export VAULT_TOKEN=$(head -c 18 /dev/urandom | base64 | tr -d '/+=') VAULT_ADDR="http://127.0.0.1:$vport"
vault server -dev -dev-listen-address="127.0.0.1:$vport" -dev-root-token-id="$VAULT_TOKEN" >"$work/vault.log" 2>&1 & vpid=$!
for _ in $(seq 50); do vault status >/dev/null 2>&1 && break; sleep 0.2; done

DB_HOST=127.0.0.1 DB_PORT=$port DB_ADMIN_USER=admin DB_ADMIN_PASSWORD=$admin_pw DB_SSLMODE=disable \
  SERVICES=trust-engine DB_DEFAULT_TTL=4s DB_MAX_TTL=8s SKIP_K8S=1 "$here/configure.sh"

echo "1. The admin password no longer works (Vault rotated it):"
if psql -h 127.0.0.1 -p "$port" -U admin -d postgres -tAc "select 1" >/dev/null 2>&1; then echo "   FAIL"; exit 1; fi
echo "   ok"
unset PGPASSWORD
creds=$(vault read -format=json database/creds/trust-engine)
user=$(echo "$creds" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["username"])')
pass=$(echo "$creds" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["password"])')
ttl=$(echo "$creds" | python3 -c 'import json,sys; print(json.load(sys.stdin)["lease_duration"])')
echo "2. The service gets its own short-lived login (lease ${ttl}s) and can use its database:"
PGPASSWORD=$pass psql -h 127.0.0.1 -p "$port" -U "$user" -d trust_engine -tAc "create table t(i int); drop table t;" >/dev/null
echo "   ok"
echo "3. After the lease ends the login is gone:"
sleep $((ttl + 3))
for _ in $(seq 20); do
  PGPASSWORD=$pass psql -h 127.0.0.1 -p "$port" -U "$user" -d trust_engine -tAc "select 1" >/dev/null 2>&1 || { echo "   ok"; echo "PASS: Vault database credentials expire."; exit 0; }
  sleep 1
done
echo "   FAIL: the credential still works"; exit 1
