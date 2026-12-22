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
"${runas[@]}" "$PGBIN/pg_ctl" -D "$work/pg" -o "-p $port -k $work -c listen_addresses=127.0.0.1 -c wal_level=logical" -l "$work/pg.log" start >/dev/null
export PGPASSWORD=$admin_pw
# The databases and their NOLOGIN roles, as an operator makes them (ADR-0085); twice, to show that
# running it again changes nothing.
for _ in 1 2; do
  DB_HOST=127.0.0.1 DB_PORT=$port DB_ADMIN_USER=admin DB_ADMIN_PASSWORD=$admin_pw DB_SSLMODE=disable \
    SERVICES="trust-engine transaction-engine" OUTBOX_SERVICES=transaction-engine DASHBOARD_TENANTS='sbka sbkb' "$here/../../data/databases.sh"
done

export VAULT_TOKEN=$(head -c 18 /dev/urandom | base64 | tr -d '/+=') VAULT_ADDR="http://127.0.0.1:$vport"
vault server -dev -dev-listen-address="127.0.0.1:$vport" -dev-root-token-id="$VAULT_TOKEN" >"$work/vault.log" 2>&1 & vpid=$!
for _ in $(seq 50); do vault status >/dev/null 2>&1 && break; sleep 0.2; done

DB_HOST=127.0.0.1 DB_PORT=$port DB_ADMIN_USER=admin DB_ADMIN_PASSWORD=$admin_pw DB_SSLMODE=disable \
  SERVICES="trust-engine transaction-engine" OUTBOX_SERVICES=transaction-engine DB_CDC_TTL=60s DASHBOARD_TENANTS='sbka sbkb' DB_DEFAULT_TTL=4s DB_MAX_TTL=8s SKIP_K8S=1 "$here/configure.sh"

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
# psql as a fresh login from Vault role $1 on database $2; the lease is short, so one per call.
as_login() {
  local c u p
  c=$(vault read -format=json "database/creds/$1")
  u=$(echo "$c" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["username"])')
  p=$(echo "$c" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["password"])')
  shift
  PGPASSWORD=$p psql -h 127.0.0.1 -p "$port" -U "$u" -v ON_ERROR_STOP=1 -q "$@"
}
mig=$here/../../../services/dashboard-bff/src/main/resources/db/migration
echo "2b. A bank's dashboard BFF migration login creates tables owned by its owner role (ADR-0031):"
for t in sbka sbkb; do
  printf "%s\0" "$mig"/V*.sql | sort -zV | xargs -0 cat | sed "s/\${app_role}/dashboard_bff_${t}_app/g" > "$work/migrate-$t.sql"
  as_login "dashboard-bff-$t-migrate" -d "dashboard_bff_$t" -f "$work/migrate-$t.sql" >/dev/null 2>&1 || { echo "   FAIL: migrations ($t)"; exit 1; }
done
owners=$(as_login dashboard-bff-sbka-migrate -d dashboard_bff_sbka -tAc "select string_agg(distinct tableowner, ',') from pg_tables where schemaname = 'public'")
[ "$owners" = dashboard_bff_sbka_owner ] || { echo "   FAIL: tables owned by $owners"; exit 1; }
echo "   ok"
echo "2c. Its runtime login appends to the audit log and cannot change it or switch the trigger off:"
as_login dashboard-bff-sbka -d dashboard_bff_sbka -c "insert into audit_log values ('t', 1, 'aud_1', now(), 'u', '', 'login', 'dashboard', 'OK', false, null, '0', '1')" >/dev/null
for sql in "update audit_log set outcome = 'X'" "delete from audit_log" "truncate audit_log" \
           "alter table audit_log disable trigger audit_log_no_change" "drop table audit_log"; do
  if as_login dashboard-bff-sbka -d dashboard_bff_sbka -c "$sql" >/dev/null 2>&1; then echo "   FAIL: $sql worked"; exit 1; fi
done
as_login dashboard-bff-sbka -d dashboard_bff_sbka -c "update actions set updated_at = now() where false" >/dev/null
echo "   ok"
echo "2d. Another bank's BFF login cannot even connect to this bank's database:"
if as_login dashboard-bff-sbkb -d dashboard_bff_sbka -tAc "select 1" >/dev/null 2>&1; then echo "   FAIL"; exit 1; fi
as_login dashboard-bff-sbkb -d dashboard_bff_sbkb -tAc "select count(*) from audit_log" >/dev/null
echo "   ok"
echo "2e. Each bank's BFF signs with its own non-exportable key:"
for t in sbka sbkb; do
  vault read -format=json "transit/keys/dashboard-bff-$t" | python3 -c 'import json,sys; d=json.load(sys.stdin)["data"]; assert d["type"]=="ecdsa-p256" and not d["exportable"], d'
done
echo "   ok"
echo "2f. The outbox connector's login streams changes, reads the outbox and nothing else (ADR-0084):"
eng=$here/../../../services/transaction-engine/src/main/resources/db/migration
printf "%s\0" "$eng"/V*.sql | sort -zV | xargs -0 cat > "$work/migrate-engine.sql"
as_login transaction-engine -d transaction_engine -f "$work/migrate-engine.sql" >/dev/null 2>&1 || { echo "   FAIL: migrations"; exit 1; }
as_login transaction-engine-cdc -d transaction_engine -tAc "select count(*) from outbox" >/dev/null
as_login transaction-engine-cdc -d transaction_engine -tAc "select pg_create_logical_replication_slot('t', 'pgoutput')" >/dev/null
as_login transaction-engine-cdc -d transaction_engine -tAc "select pg_drop_replication_slot('t')" >/dev/null
for sql in "select count(*) from payments" "delete from outbox" "create table t(i int)" "create publication p for table outbox"; do
  if as_login transaction-engine-cdc -d transaction_engine -c "$sql" >/dev/null 2>&1; then echo "   FAIL: $sql worked"; exit 1; fi
done
echo "   ok"
echo "2g. External Secrets reads the platform's two secrets and nothing else (ADR-0090):"
for p in platform/alertmanager platform/grafana platform/other fpid-vault/key; do vault kv put "kv/facepal/$p" v=1 >/dev/null; done
ptok=$(vault token create -policy=platform-secrets -no-default-policy -field=token)
for p in platform/alertmanager platform/grafana; do
  VAULT_TOKEN=$ptok vault read "kv/data/facepal/$p" >/dev/null || { echo "   FAIL: $p"; exit 1; }
done
for p in platform/other fpid-vault/key; do
  if VAULT_TOKEN=$ptok vault read "kv/data/facepal/$p" >/dev/null 2>&1; then echo "   FAIL: reads $p"; exit 1; fi
done
if VAULT_TOKEN=$ptok vault write kv/data/facepal/platform/grafana data=@/dev/null >/dev/null 2>&1; then echo "   FAIL: writes"; exit 1; fi
echo "   ok"
echo "3. After the lease ends the login is gone:"
sleep $((ttl + 3))
for _ in $(seq 20); do
  PGPASSWORD=$pass psql -h 127.0.0.1 -p "$port" -U "$user" -d trust_engine -tAc "select 1" >/dev/null 2>&1 || { echo "   ok"; echo "PASS: Vault database credentials expire."; exit 0; }
  sleep 1
done
echo "   FAIL: the credential still works"; exit 1
