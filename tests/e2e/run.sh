#!/usr/bin/env bash
# Milestone 1 (docs/stages/L.md) and the merchant checkout (M.md) end to end, every service as a
# local process: no Docker needed.
# Starts PostgreSQL, Redis, a dev Vault (Transit), a SoftHSM token, the bank and iBURAQ
# simulators and the five payment services, then runs tests/e2e (build tag e2e) against them.
# Every secret (Vault token, HSM PINs) is generated here, into a temporary directory that is
# deleted at exit. Needs: java 21, go, PostgreSQL binaries, redis-server, vault, softhsm2-util.
#
#   ./tests/e2e/run.sh            build, start, test, stop
#   KEEP=1 ./tests/e2e/run.sh     leave everything running afterwards (logs in $WORK/log)
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=$(mktemp -d /tmp/facepal-e2e.XXXXXX)
chmod 755 "$WORK"
mkdir -p "$WORK/log" "$WORK/run"
AS_PG=""

cleanup() {
  local code=$?
  if [[ "${KEEP:-}" == "1" ]]; then
    echo "KEEP=1: services still running; logs in $WORK/log"
    exit $code
  fi
  for f in "$WORK"/run/*.pid; do [[ -f "$f" ]] && kill "$(cat "$f")" 2>/dev/null || true; done
  [[ -n "${PG_BIN:-}" ]] && $AS_PG "$PG_BIN/pg_ctl" -D "$WORK/pg" -m immediate stop >/dev/null 2>&1 || true
  if [[ $code -ne 0 ]]; then
    echo "--- last log lines ---"
    for f in "$WORK"/log/*.log; do echo "== $f"; tail -n 15 "$f"; done
  fi
  rm -rf "$WORK"
  exit $code
}
trap cleanup EXIT

need() { command -v "$1" >/dev/null 2>&1 || { echo "missing: $1 ($2)"; exit 2; }; }
need java "JDK 21"
need go "Go 1.24"
need redis-server "apt install redis-server"
need softhsm2-util "apt install softhsm2"
VAULT=${VAULT_BIN:-$(command -v vault || true)}
[[ -x "$VAULT" ]] || { echo "missing: vault (set VAULT_BIN)"; exit 2; }
PG_BIN=${PG_BIN:-$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V | tail -1 || true)}
[[ -x "$PG_BIN/pg_ctl" ]] || { echo "missing: PostgreSQL binaries (set PG_BIN)"; exit 2; }
SOFTHSM_LIB=${SOFTHSM_LIB:-$(ls /usr/lib/softhsm/libsofthsm2.so /usr/lib/*/softhsm/libsofthsm2.so /opt/homebrew/lib/softhsm/libsofthsm2.so 2>/dev/null | head -1 || true)}
[[ -n "$SOFTHSM_LIB" ]] || { echo "missing: libsofthsm2.so"; exit 2; }
secret() { head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n'; }

PG_PORT=55432 REDIS_PORT=56379 VAULT_PORT=58200
BANK_PORT=8091 IBURAQ_PORT=8092 VAULT_SVC_PORT=8095 TRUST_PORT=8096 PR_PORT=8097 ENGINE_PORT=8098 MERCHANT_PORT=8099

echo "== build"
(cd "$ROOT" && ./gradlew -q :services:fpid-vault:bootJar :services:trust-engine:bootJar \
  :services:payment-request:bootJar :services:transaction-engine:bootJar :services:merchant-api:bootJar)
(cd "$ROOT" && go build -o "$WORK/bin/bank" ./sim/bank/cmd/bank && go build -o "$WORK/bin/iburaq" ./sim/iburaq/cmd/iburaq)

wait_http() { # url, name
  for _ in $(seq 1 120); do curl -fsS -o /dev/null "$1" 2>/dev/null && return 0; sleep 0.5; done
  echo "$2 did not become ready ($1)"; exit 1
}

echo "== PostgreSQL"
if [[ $(id -u) -eq 0 ]]; then AS_PG="runuser -u nobody --"; chown nobody "$WORK"; fi
$AS_PG mkdir -p "$WORK/pg"
$AS_PG "$PG_BIN/initdb" -D "$WORK/pg" -U facepal --auth=trust -E UTF8 --no-sync >/dev/null
$AS_PG "$PG_BIN/pg_ctl" -D "$WORK/pg" -w -l "$WORK/pg/log" start \
  -o "-p $PG_PORT -k $WORK/pg -c listen_addresses=127.0.0.1 -c fsync=off" >/dev/null
for db in payment_request fpid_vault transaction_engine merchant_api; do
  "$PG_BIN/psql" -q -h 127.0.0.1 -p $PG_PORT -U facepal -d postgres -c "CREATE DATABASE $db"
done

echo "== Redis, Vault, SoftHSM"
redis-server --port $REDIS_PORT --bind 127.0.0.1 --save '' --appendonly no >"$WORK/log/redis.log" 2>&1 &
echo $! >"$WORK/run/redis.pid"
VAULT_TOKEN=$(secret)
umask 077
echo -n "$VAULT_TOKEN" >"$WORK/vault-token"
umask 022
HOME="$WORK" "$VAULT" server -dev -dev-root-token-id="$VAULT_TOKEN" -dev-listen-address=127.0.0.1:$VAULT_PORT >"$WORK/log/vault.log" 2>&1 &
echo $! >"$WORK/run/vault.pid"
export VAULT_ADDR=http://127.0.0.1:$VAULT_PORT
wait_http "$VAULT_ADDR/v1/sys/health" vault
VAULT_TOKEN=$VAULT_TOKEN "$VAULT" secrets enable transit >/dev/null
for k in fpid-vault transaction-engine merchant-api; do
  VAULT_TOKEN=$VAULT_TOKEN "$VAULT" write -f "transit/keys/$k" derived=true exportable=false >/dev/null
done
mkdir -p "$WORK/softhsm/tokens"
printf 'directories.tokendir = %s\nobjectstore.backend = file\nlog.level = ERROR\n' "$WORK/softhsm/tokens" >"$WORK/softhsm/softhsm2.conf"
export SOFTHSM2_CONF="$WORK/softhsm/softhsm2.conf"
HSM_PIN=$(secret)
umask 077
echo -n "$HSM_PIN" >"$WORK/softhsm/pin"
umask 022
SLOT=$(softhsm2-util --init-token --free --label facepal-e2e --pin "$HSM_PIN" --so-pin "$(secret)" | sed -n 's/.*reassigned to slot \([0-9]*\).*/\1/p')

echo "== simulators"
FACEPAL_ROOT="$ROOT" PORT=$BANK_PORT MANAGEMENT_PORT=9091 IBURAQ_URL=http://127.0.0.1:$IBURAQ_PORT \
  "$WORK/bin/bank" >"$WORK/log/bank.log" 2>&1 &
echo $! >"$WORK/run/bank.pid"
PORT=$IBURAQ_PORT MANAGEMENT_PORT=9092 DEFAULT_CALLBACK=http://127.0.0.1:$BANK_PORT/iburaq/pacs.002 RECON_DIR="$WORK/recon" \
  "$WORK/bin/iburaq" >"$WORK/log/iburaq.log" 2>&1 &
echo $! >"$WORK/run/iburaq.pid"

# Shared settings for the Kotlin services; each gets its own ports and database below.
common_env() {
  cat <<EOF
DB_USERNAME=facepal
DB_PASSWORD=
MANAGEMENT_TRACING_ENABLED=false
FACEPAL_TENANTS_DIR=$ROOT/tenants
MERCHANTS_FILE=$ROOT/sim/seed/data/merchants.yaml
VAULT_ADDR=$VAULT_ADDR
VAULT_TOKEN_FILE=$WORK/vault-token
TRUST_ENGINE_URL=http://127.0.0.1:$TRUST_PORT
FPID_VAULT_URL=http://127.0.0.1:$VAULT_SVC_PORT
TRANSACTION_ENGINE_URL=http://127.0.0.1:$ENGINE_PORT
PAYMENT_REQUEST_URL=http://127.0.0.1:$PR_PORT
MERCHANT_API_URL=http://127.0.0.1:$MERCHANT_PORT
REDIS_HOST=127.0.0.1
REDIS_PORT=$REDIS_PORT
EOF
}

# start <name> <port> <management port> [VAR=value ...]: writes $WORK/run/<name>.sh so the
# chaos test can kill the process and start it again with the same settings.
start() {
  local name=$1 port=$2 mport=$3
  shift 3
  {
    echo "#!/usr/bin/env bash"
    echo "cd '$WORK'"
    common_env | sed 's/^/export /'
    for kv in "$@"; do echo "export $kv"; done
    echo "export PORT=$port MANAGEMENT_PORT=$mport SOFTHSM2_CONF='$SOFTHSM2_CONF'"
    echo "exec java -XX:TieredStopAtLevel=1 -jar '$ROOT/services/$name/build/libs/app.jar' >>'$WORK/log/$name.log' 2>&1"
  } >"$WORK/run/$name.sh"
  chmod +x "$WORK/run/$name.sh"
  "$WORK/run/$name.sh" &
  echo $! >"$WORK/run/$name.pid"
}

echo "== services"
start fpid-vault $VAULT_SVC_PORT 9095 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/fpid_vault
start trust-engine $TRUST_PORT 9096
start transaction-engine $ENGINE_PORT 9098 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/transaction_engine \
  BANK_URL=http://127.0.0.1:$BANK_PORT BANK_CALLBACK_URL=http://127.0.0.1:$ENGINE_PORT/internal/v1/bank-results
start payment-request $PR_PORT 9097 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/payment_request \
  SIGNING_PROVIDER=pkcs11 PKCS11_LIBRARY="$SOFTHSM_LIB" PKCS11_PIN_FILE="$WORK/softhsm/pin" \
  PAYMENT_REQUEST_SIGNING_SLOT="$SLOT" LINK_KEY_CREATE=true LINK_BASE=http://127.0.0.1:$PR_PORT
# The test's webhook receiver listens on 127.0.0.1, which production refuses (SSRF guard).
start merchant-api $MERCHANT_PORT 9099 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/merchant_api \
  SEED_MERCHANTS_FILE=$ROOT/sim/seed/data/merchants.yaml WEBHOOKS_ALLOW_LOCAL=true
wait_http http://127.0.0.1:$BANK_PORT/v1/accounts/PS86SBKB000000000000000000002 bank-sim
for m in 9095 9096 9097 9098 9099; do wait_http "http://127.0.0.1:$m/actuator/health/readiness" "service on $m"; done

# kill -9 the engine and start it again (used by the process-level chaos test).
cat >"$WORK/run/restart-engine.sh" <<EOF
#!/usr/bin/env bash
kill -9 \$(cat '$WORK/run/transaction-engine.pid')
'$WORK/run/transaction-engine.sh' &
echo \$! >'$WORK/run/transaction-engine.pid'
for _ in \$(seq 1 120); do curl -fsS -o /dev/null http://127.0.0.1:9098/actuator/health/readiness && exit 0; sleep 0.5; done
exit 1
EOF
chmod +x "$WORK/run/restart-engine.sh"

echo "== milestone 1 and the merchant checkout"
cd "$ROOT"
PAYMENT_REQUEST_URL=http://127.0.0.1:$PR_PORT FPID_VAULT_URL=http://127.0.0.1:$VAULT_SVC_PORT \
  TRANSACTION_ENGINE_URL=http://127.0.0.1:$ENGINE_PORT BANK_URL=http://127.0.0.1:$BANK_PORT \
  MERCHANT_API_URL=http://127.0.0.1:$MERCHANT_PORT \
  E2E_RESTART_ENGINE="$WORK/run/restart-engine.sh" \
  go test -tags e2e -count=1 -v ./tests/e2e/
