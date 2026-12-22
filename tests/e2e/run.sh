#!/usr/bin/env bash
# Milestone 1 (docs/stages/L.md), the merchant checkout (M.md), notifications (N.md), the bank
# connector (O.md), the POS test terminal and test website (Q.md), risk (S.md), cards (T.md) and
# the bank dashboard (U.md) and the end of day (V.md: both connectors forward iBURAQ's file and the
# bank's records, reconciliation runs) end to end, every service as a local process: no Docker needed. After the tests, tests/dlp
# scans every database and service log for card numbers (ADR-0025, 7(b)).
# Starts PostgreSQL, Redis, a dev Vault (Transit), a SoftHSM token, the bank, iBURAQ, push and
# card simulators, the payment services, the notification service, the risk engine, the token
# service, the cell router behind an edge stand-in, and two bank connectors installed with their
# own installer (sbka, sbkb), with keys made in SoftHSM and certificates from a CA made here, and
# Sandbox Bank B's dashboard: the sign-in simulator (sim/signin), gateway-api and the dashboard
# BFF with its policy in OPA and its own Transit signing key, whose public half reaches the bank's
# tenant file through actor-keys; then runs tests/e2e (build tag e2e) against them. Every secret (Vault token, HSM PINs, FCM, APNs and
# card scheme keys) is generated here, into a temporary directory that is deleted at exit.
# Needs: java 21, go, PostgreSQL binaries, redis-server, vault, opa, softhsm2-util, openssl; node
# 22 with Playwright's Chromium for the test website and the dashboard pages (skipped without npm).
#
#   ./tests/e2e/run.sh            build, start, test, stop
#   KEEP=1 ./tests/e2e/run.sh     leave everything running afterwards (logs in $WORK/log)
#   E2E_STACK_CMD=<cmd> ./tests/e2e/run.sh   start the stack, run <cmd> against it instead of the
#                                 tests (stage W load and chaos, tests/load/run-payments.sh), stop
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
need openssl "apt install openssl"
# Stage S: the risk model server (Python). RISK_PYTHON is a Python with ml/risk/requirements.txt;
# without it, a virtual environment is made under the work directory.
need python3 "Python 3.11+"
VAULT=${VAULT_BIN:-$(command -v vault || true)}
[[ -x "$VAULT" ]] || { echo "missing: vault (set VAULT_BIN)"; exit 2; }
OPA=${OPA_BIN:-$(command -v opa || true)}
[[ -x "$OPA" ]] || { echo "missing: opa, the dashboard BFF's policy engine (set OPA_BIN)"; exit 2; }
PG_BIN=${PG_BIN:-$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V | tail -1 || true)}
[[ -x "$PG_BIN/pg_ctl" ]] || { echo "missing: PostgreSQL binaries (set PG_BIN)"; exit 2; }
SOFTHSM_LIB=${SOFTHSM_LIB:-$(ls /usr/lib/softhsm/libsofthsm2.so /usr/lib/*/softhsm/libsofthsm2.so /opt/homebrew/lib/softhsm/libsofthsm2.so 2>/dev/null | head -1 || true)}
[[ -n "$SOFTHSM_LIB" ]] || { echo "missing: libsofthsm2.so"; exit 2; }
secret() { head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n'; }

PG_PORT=55432 REDIS_PORT=56379 VAULT_PORT=58200
BANK_PORT=8091 IBURAQ_PORT=8092 VAULT_SVC_PORT=8095 TRUST_PORT=8096 PR_PORT=8097 ENGINE_PORT=8098 MERCHANT_PORT=8099
PUSH_PORT=8089 APNS_PORT=8443 NOTIFICATIONS_PORT=8094
EDGE_PORT=8445 CELL_PORT=8446 ROUTER_PORT=8447
RISK_PORT=8100 MODEL_PORT=8101 MODEL_INNER_PORT=8109
CARDS_PORT=8102 TOKEN_PORT=8103 TOKEN_SCHEME_PORT=8108
BFF_PORT=8104 SIGNIN_PORT=8105 GATEWAY_API_PORT=8106 OPA_PORT=58181 GATEWAY_EDGE_PORT=8448 RECON_PORT=8107
CONN_A_PORT=18443 CONN_A_LOCAL=18080 CONN_A_MGMT=19080 CONN_B_PORT=18444 CONN_B_LOCAL=18081 CONN_B_MGMT=19081

echo "== build"
(cd "$ROOT" && ./gradlew -q :services:fpid-vault:bootJar :services:trust-engine:bootJar \
  :services:payment-request:bootJar :services:transaction-engine:bootJar :services:merchant-api:bootJar \
  :services:risk-engine:bootJar :services:dashboard-bff:bootJar :services:reconciliation:bootJar)
if [[ -z "${RISK_PYTHON:-}" ]]; then
  python3 -m venv "$WORK/riskvenv" && "$WORK/riskvenv/bin/pip" install -q -r "$ROOT/ml/risk/requirements.txt"
  RISK_PYTHON="$WORK/riskvenv/bin/python"
fi
# The fixed e2e model (tests/e2e/risk_model.py): its share follows the phone's deepfake score, so
# the bands do not move with the hour as the synthetic baseline's do. Served by the real server.
PYTHONPATH="$ROOT/ml/risk" "$RISK_PYTHON" "$ROOT/tests/e2e/risk_model.py" --out "$WORK/riskmodel" --version lgbm-e2e >"$WORK/log/risk-train.log" 2>&1
(cd "$ROOT" && go build -o "$WORK/bin/bank" ./sim/bank/cmd/bank && go build -o "$WORK/bin/iburaq" ./sim/iburaq/cmd/iburaq \
  && go build -o "$WORK/bin/push" ./sim/push/cmd/push && go build -o "$WORK/bin/notifications" ./services/notifications \
  && go build -o "$WORK/bin/cell-router" ./services/cell-router && go build -o "$WORK/bin/edge" ./tests/e2e/edge && go build -o "$WORK/bin/svids" ./tests/e2e/svids && go build -o "$WORK/bin/asrunner" ./tests/e2e/asrunner \
  && go build -o "$WORK/bin/facepal-connector" ./connector/cmd/facepal-connector \
  && go build -o "$WORK/bin/cards" ./sim/cards/cmd/cards && go build -o "$WORK/bin/token-service" ./services/token-service \
  && go build -o "$WORK/bin/signin" ./sim/signin/cmd/signin && go build -o "$WORK/bin/gateway-api" ./services/gateway-api \
  && go build -o "$WORK/bin/workload-proxy" ./platform/images/workload-proxy \
  && go build -o "$WORK/bin/actor-keys" ./libs/go/actor/cmd/actor-keys && go build -o "$WORK/bin/dbproxy" ./tests/load/dbproxy)
# Stage Q: the POS test terminal (plain JVM, no Android SDK) and checkout.js, checked against dist/.
# A stack command (stage W) needs neither, nor the dashboard's pages.
E2E_TEST_TERMINAL="" E2E_CHECKOUT_DIR=""
if [[ -z "${E2E_STACK_CMD:-}" ]]; then
  (cd "$ROOT/pos" && ./gradlew -q -Ppos.jvmOnly=true :test-terminal:installDist)
  E2E_TEST_TERMINAL=$ROOT/pos/test-terminal/build/install/facepal-test-terminal/bin/facepal-test-terminal
fi
if [[ -n "${E2E_STACK_CMD:-}" ]]; then
  :
elif command -v npm >/dev/null 2>&1; then
  (cd "$ROOT/web/checkout" && npm ci --no-audit --no-fund --silent && npm run --silent check) && E2E_CHECKOUT_DIR=$ROOT/web/checkout
else
  echo "npm not found: the test website (checkout.js) is skipped"
fi
# Stage U: the dashboard's pages, served by the BFF with its security headers (ADR-0032).
E2E_DASHBOARD_PAGES=""
if [[ -z "${E2E_STACK_CMD:-}" ]] && command -v npm >/dev/null 2>&1; then
  (cd "$ROOT/web/dashboard" && npm ci --no-audit --no-fund --silent && npm run --silent build) && E2E_DASHBOARD_PAGES=$ROOT/web/dashboard/dist
fi

wait_http() { # url, name
  for _ in $(seq 1 120); do curl -fsS -o /dev/null "$1" 2>/dev/null && return 0; sleep 0.5; done
  echo "$2 did not become ready ($1)"; exit 1
}

echo "== PostgreSQL"
if [[ $(id -u) -eq 0 ]]; then AS_PG="runuser -u nobody --"; chown nobody "$WORK"; fi
$AS_PG mkdir -p "$WORK/pg"
$AS_PG "$PG_BIN/initdb" -D "$WORK/pg" -U facepal --auth=trust -E UTF8 --no-sync >/dev/null
# Stage W's database drills (E2E_DB_DRILLS, ADR-0051): the server moves to another port behind
# tests/load/dbproxy, which keeps $PG_PORT, and archives its WAL for the restore drill.
PG_SERVER_PORT=$PG_PORT PG_EXTRA=""
if [[ -n "${E2E_DB_DRILLS:-}" ]]; then
  PG_SERVER_PORT=$((PG_PORT + 10))
  $AS_PG mkdir -p "$WORK/wal-archive"
  PG_EXTRA="-c archive_mode=on -c archive_timeout=5s -c archive_command='cp %p $WORK/wal-archive/%f'"
fi
# With Kafka and Debezium at hand (E2E_KAFKA_HOME, E2E_DEBEZIUM_DIR; tests/load/live-bus.sh) events
# also travel as in a cell: outbox, connector, Kafka, the notification service's live stream.
[[ -n "${E2E_KAFKA_HOME:-}" ]] && PG_EXTRA+=" -c wal_level=logical -c max_replication_slots=20 -c max_wal_senders=20"
PG_OPTS="-p $PG_SERVER_PORT -k $WORK/pg -c listen_addresses=127.0.0.1 -c fsync=off $PG_EXTRA"
$AS_PG "$PG_BIN/pg_ctl" -D "$WORK/pg" -w -l "$WORK/pg/log" start -o "$PG_OPTS" >/dev/null
if [[ -n "${E2E_DB_DRILLS:-}" ]]; then
  "$WORK/bin/dbproxy" -listen 127.0.0.1:$PG_PORT -target 127.0.0.1:$PG_SERVER_PORT -admin 127.0.0.1:55499 >"$WORK/log/dbproxy.log" 2>&1 &
  echo $! >"$WORK/run/dbproxy.pid"
  for _ in $(seq 1 50); do (exec 3<>/dev/tcp/127.0.0.1/$PG_PORT) 2>/dev/null && break; sleep 0.1; done
fi
for db in payment_request fpid_vault transaction_engine merchant_api notifications risk_engine token_service dashboard_bff gateway_api \
  reconciliation; do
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
for k in fpid-vault transaction-engine notifications token-service; do
  VAULT_TOKEN=$VAULT_TOKEN "$VAULT" write -f "transit/keys/$k" derived=true exportable=false >/dev/null
done
# Sandbox Bank B's dashboard signs its actor headers with its own key (ADR-0031).
VAULT_TOKEN=$VAULT_TOKEN "$VAULT" write -f transit/keys/dashboard-bff-sbkb type=ecdsa-p256 exportable=false >/dev/null
mkdir -p "$WORK/softhsm/tokens"
printf 'directories.tokendir = %s\nobjectstore.backend = file\nlog.level = ERROR\n' "$WORK/softhsm/tokens" >"$WORK/softhsm/softhsm2.conf"
export SOFTHSM2_CONF="$WORK/softhsm/softhsm2.conf"
HSM_PIN=$(secret)
umask 077
echo -n "$HSM_PIN" >"$WORK/softhsm/pin"
umask 022
SLOT=$(softhsm2-util --init-token --free --label facepal-e2e --pin "$HSM_PIN" --so-pin "$(secret)" | sed -n 's/.*reassigned to slot \([0-9]*\).*/\1/p')

# FacePal's connector CA (stage O, ADR-0019): it signs the engine's client certificate, the edge's
# server certificate and each bank's connector certificate request. Made now, deleted at exit.
mkdir -m 700 "$WORK/pki"
PKI="$WORK/pki"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 -subj "/CN=FacePal e2e connector CA" \
  -keyout "$PKI/ca.key" -out "$PKI/ca.crt" 2>/dev/null
# issue <name> <subject CN> <extensions>: a key and a certificate signed by the CA.
issue() {
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$2" -keyout "$PKI/$1.key" -out "$PKI/$1.csr" 2>/dev/null
  printf '%s\n' "$3" >"$PKI/$1.ext"
  openssl x509 -req -in "$PKI/$1.csr" -CA "$PKI/ca.crt" -CAkey "$PKI/ca.key" -CAcreateserial -days 1 -extfile "$PKI/$1.ext" \
    -out "$PKI/$1.crt" 2>/dev/null
}
issue engine transaction-engine.facepal.internal "extendedKeyUsage=clientAuth"
issue edge 127.0.0.1 "subjectAltName=IP:127.0.0.1
extendedKeyUsage=serverAuth"

# Workload identities (ADR-0052): a throwaway SPIFFE CA for facepal.local issues each service its
# X509-SVID, as SPIRE does in a cluster, in $WORK/svid/<name>. Every in-cell call is mutual TLS
# with the caller checked against contracts/callers.yaml. The test runner calls the services
# as a test caller, which reaches listed paths only (WORKLOAD_TEST_CALLERS).
SVID="$WORK/svid"
TD=spiffe://facepal.local
CELL_SERVICES="payment-request transaction-engine trust-engine fpid-vault risk-engine merchant-api reconciliation notifications gateway-api"
RUNNER_ID=$TD/ns/e2e/sa/e2e-runner
"$WORK/bin/svids" "$SVID" $(for s in $CELL_SERVICES; do echo "$s=$TD/ns/cell-01/sa/$s"; done) \
  token-service=$TD/ns/pci/sa/token-service cell-router=$TD/ns/edge/sa/cell-router envoy=$TD/ns/edge/sa/envoy \
  risk-model=$TD/ns/ml/sa/risk-model \
  e2e-runner=$RUNNER_ID unlisted=$TD/ns/e2e/sa/unlisted
WORKLOAD_TEST_CALLERS=$RUNNER_ID
# What the runner expects at each service port (workloadtest.StackTransport).
WORKLOAD_SERVERS=$(printf '127.0.0.1:%s=%s,' $PR_PORT $TD/ns/cell-01/sa/payment-request $ENGINE_PORT $TD/ns/cell-01/sa/transaction-engine \
  $TRUST_PORT $TD/ns/cell-01/sa/trust-engine $VAULT_SVC_PORT $TD/ns/cell-01/sa/fpid-vault $RISK_PORT $TD/ns/cell-01/sa/risk-engine \
  $MERCHANT_PORT $TD/ns/cell-01/sa/merchant-api $RECON_PORT $TD/ns/cell-01/sa/reconciliation \
  $NOTIFICATIONS_PORT $TD/ns/cell-01/sa/notifications $GATEWAY_API_PORT $TD/ns/cell-01/sa/gateway-api \
  $TOKEN_PORT $TD/ns/pci/sa/token-service $ROUTER_PORT $TD/ns/edge/sa/cell-router $MODEL_PORT $TD/ns/ml/sa/risk-model)

echo "== simulators"
FACEPAL_ROOT="$ROOT" PORT=$BANK_PORT MANAGEMENT_PORT=9091 IBURAQ_URL=http://127.0.0.1:$IBURAQ_PORT \
  "$WORK/bin/bank" >"$WORK/log/bank.log" 2>&1 &
echo $! >"$WORK/run/bank.pid"
PORT=$IBURAQ_PORT MANAGEMENT_PORT=9092 DEFAULT_CALLBACK=http://127.0.0.1:$BANK_PORT/iburaq/pacs.002 RECON_DIR="$WORK/recon" \
  "$WORK/bin/iburaq" >"$WORK/log/iburaq.log" 2>&1 &
echo $! >"$WORK/run/iburaq.pid"

# Stage U: the sign-in simulator plays the bank's Keycloak realm (bank-sbkb, the dashboard's code
# flow) and FacePal's client realm (facepal-clients, the BFF's gateway token). Client secrets are
# made now, files only.
DASH=$WORK/dashboard
mkdir -m 700 "$DASH"
for f in oidc-client-secret gateway-client-secret keycloak-admin-secret; do secret >"$DASH/$f"; done
cat >"$DASH/clients.json" <<EOF
[{"id": "dashboard-bff", "secret_file": "$DASH/oidc-client-secret", "redirect_uris": ["http://127.0.0.1:$BFF_PORT/auth/callback"]},
 {"id": "dashboard-bff-admin", "secret_file": "$DASH/keycloak-admin-secret"},
 {"id": "sbkb-dashboard", "secret_file": "$DASH/gateway-client-secret", "audience": "facepal-api"}]
EOF
PORT=$SIGNIN_PORT MANAGEMENT_PORT=9105 CLIENTS_FILE="$DASH/clients.json" "$WORK/bin/signin" >"$WORK/log/signin.log" 2>&1 &
echo $! >"$WORK/run/signin.pid"

# Push: a test FCM service account (RSA), an APNs signing key (P-256) and the APNs simulator's
# TLS certificate, made now and thrown away at exit. The simulator gets the public halves.
mkdir -m 700 "$WORK/push"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/push/fcm.key" 2>/dev/null
openssl pkey -in "$WORK/push/fcm.key" -pubout -out "$WORK/push/fcm.pub"
printf '{"type":"service_account","project_id":"facepal-sandbox","private_key_id":"e2e","client_email":"e2e@facepal-sandbox.example","token_uri":"http://127.0.0.1:%s/token","private_key":"%s"}' \
  $PUSH_PORT "$(awk '{printf "%s\\n", $0}' "$WORK/push/fcm.key")" >"$WORK/push/fcm.json"
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$WORK/push/apns.p8" 2>/dev/null
openssl pkey -in "$WORK/push/apns.p8" -pubout -out "$WORK/push/apns.pub"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 -subj /CN=127.0.0.1 \
  -addext subjectAltName=IP:127.0.0.1 -keyout "$WORK/push/tls.key" -out "$WORK/push/tls.crt" 2>/dev/null
PORT=$PUSH_PORT APNS_PORT=$APNS_PORT MANAGEMENT_PORT=9089 FCM_PUBLIC_KEY_FILE="$WORK/push/fcm.pub" \
  APNS_PUBLIC_KEY_FILE="$WORK/push/apns.pub" APNS_TLS_CERT_FILE="$WORK/push/tls.crt" APNS_TLS_KEY_FILE="$WORK/push/tls.key" \
  "$WORK/bin/push" >"$WORK/log/push.log" 2>&1 &
echo $! >"$WORK/run/push.pid"

# Stage T (ADR-0025): the card simulator plays Visa (VTS), Mastercard (MDES) and the merchant's
# acquirer. The VTS API key and shared secret and the MDES signing key are made now; the
# simulator gets the secret and the public half. Notifications go to the token service.
mkdir -m 700 "$WORK/cards"
secret >"$WORK/cards/vts-api-key"
secret >"$WORK/cards/vts-secret"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/cards/mdes.key" 2>/dev/null
openssl pkey -in "$WORK/cards/mdes.key" -pubout -out "$WORK/cards/mdes.pub"
PORT=$CARDS_PORT MANAGEMENT_PORT=9102 VTS_API_KEY="$(cat "$WORK/cards/vts-api-key")" VTS_SHARED_SECRET_FILE="$WORK/cards/vts-secret" \
  MDES_CONSUMER_KEY=facepal-e2e MDES_PUBLIC_KEY_FILE="$WORK/cards/mdes.pub" \
  NOTIFY_VTS_URL=http://127.0.0.1:$TOKEN_SCHEME_PORT/v1/schemes/visa/notifications \
  NOTIFY_MDES_URL=http://127.0.0.1:$TOKEN_SCHEME_PORT/v1/schemes/mastercard/notifications \
  "$WORK/bin/cards" >"$WORK/log/cards.log" 2>&1 &
echo $! >"$WORK/run/cards.pid"
# The token service reads the acquirers from the tenant files: Sandbox Bank A (the merchant's
# bank) takes cards through the simulator's acquirer, in a copy of tenants/ made for this run.
cp -r "$ROOT/tenants" "$WORK/tenants"
printf '\ncards:\n  acquirer_url: http://127.0.0.1:%s/acquirer\n' $CARDS_PORT >>"$WORK/tenants/sbka.yaml"
# Stage W (ADR-0051): a load run raises the sandbox banks' request rate at the cell router, which
# otherwise caps one bank at 50 requests a second (about 25 payments).
if [[ -n "${E2E_TENANT_RATE:-}" ]]; then
  sed -i "s/^  per_second: .*/  per_second: $E2E_TENANT_RATE/; s/^  burst: .*/  burst: $((E2E_TENANT_RATE * 2))/" "$WORK"/tenants/*.yaml
fi

# Shared settings for the Kotlin services; each gets its own ports and database below.
common_env() {
  cat <<EOF
DB_USERNAME=facepal
DB_PASSWORD=
MANAGEMENT_TRACING_ENABLED=false
FACEPAL_TENANTS_DIR=$ROOT/tenants
MERCHANTS_FILE=$ROOT/sim/seed/data/merchants.yaml
FEE_PLANS_FILE=$ROOT/platform/billing/fee-plans.yaml
VAULT_ADDR=$VAULT_ADDR
VAULT_TOKEN_FILE=$WORK/vault-token
TRUST_ENGINE_URL=https://127.0.0.1:$TRUST_PORT
FPID_VAULT_URL=https://127.0.0.1:$VAULT_SVC_PORT
TRANSACTION_ENGINE_URL=https://127.0.0.1:$ENGINE_PORT
PAYMENT_REQUEST_URL=https://127.0.0.1:$PR_PORT
MERCHANT_API_URL=https://127.0.0.1:$MERCHANT_PORT
RISK_ENGINE_URL=https://127.0.0.1:$RISK_PORT
NOTIFICATIONS_URL=https://127.0.0.1:$NOTIFICATIONS_PORT
TOKEN_SERVICE_URL=https://127.0.0.1:$TOKEN_PORT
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
    [[ -d "$SVID/$name" ]] && echo "export WORKLOAD_TLS_DIR='$SVID/$name' WORKLOAD_TEST_CALLERS='$WORKLOAD_TEST_CALLERS'"
    for kv in "$@"; do echo "export $kv"; done
    echo "export PORT=$port MANAGEMENT_PORT=$mport SOFTHSM2_CONF='$SOFTHSM2_CONF'"
    echo "exec java ${E2E_JAVA_FLAGS--XX:TieredStopAtLevel=1} -jar '$ROOT/services/$name/build/libs/app.jar' >>'$WORK/log/$name.log' 2>&1"
  } >"$WORK/run/$name.sh"
  chmod +x "$WORK/run/$name.sh"
  "$WORK/run/$name.sh" &
  echo $! >"$WORK/run/$name.pid"
}

KAFKA_BROKERS=""
if [[ -n "${E2E_KAFKA_HOME:-}" ]]; then
  echo "== Kafka"
  "$ROOT/tests/load/live-bus.sh" kafka "$WORK"
  KAFKA_BROKERS=127.0.0.1:19092
fi

echo "== services"
# The notification service (Go). The test's webhook receiver listens on 127.0.0.1, which
# production refuses (SSRF guard): WEBHOOKS_ALLOW_LOCAL lifts that here only.
DATABASE_URL="postgres://127.0.0.1:$PG_PORT/notifications?sslmode=disable" DB_USERNAME=facepal \
  DB_CREDENTIALS_FILE="$WORK/none" VAULT_ADDR=$VAULT_ADDR VAULT_TOKEN_FILE="$WORK/vault-token" \
  WEBHOOKS_ALLOW_LOCAL=true WORKLOAD_TLS_DIR="$SVID/notifications" WORKLOAD_TEST_CALLERS=$WORKLOAD_TEST_CALLERS FCM_CREDENTIALS_FILE="$WORK/push/fcm.json" FCM_BASE_URL=http://127.0.0.1:$PUSH_PORT \
  APNS_KEY_FILE="$WORK/push/apns.p8" APNS_KEY_ID=E2EKEY0001 APNS_TEAM_ID=E2ETEAM001 APNS_TOPIC=ps.sandbox.bankapp \
  APNS_BASE_URL=https://127.0.0.1:$APNS_PORT APNS_CA_FILE="$WORK/push/tls.crt" \
  KAFKA_BROKERS=$KAFKA_BROKERS PORT=$NOTIFICATIONS_PORT MANAGEMENT_PORT=9094 \
  "$WORK/bin/notifications" >"$WORK/log/notifications.log" 2>&1 &
echo $! >"$WORK/run/notifications.pid"
# Stage T: the token service (Go, the PCI segment). It reports card outcomes to the engine of the
# bank's cell by its cell name, through the edge stand-in's tunnel (ADR-0052).
DATABASE_URL="postgres://127.0.0.1:$PG_PORT/token_service?sslmode=disable" DB_USERNAME=facepal \
  DB_CREDENTIALS_FILE="$WORK/none" VAULT_ADDR=$VAULT_ADDR VAULT_TOKEN_FILE="$WORK/vault-token" TENANTS_DIR="$WORK/tenants" \
  VTS_BASE_URL=http://127.0.0.1:$CARDS_PORT VTS_API_KEY_FILE="$WORK/cards/vts-api-key" VTS_SHARED_SECRET_FILE="$WORK/cards/vts-secret" \
  MDES_BASE_URL=http://127.0.0.1:$CARDS_PORT MDES_SIGNING_KEY_FILE="$WORK/cards/mdes.key" MDES_CONSUMER_KEY=facepal-e2e \
  MDES_TOKEN_REQUESTOR_ID=50123456789 CARD_RESULTS_URL='https://transaction-engine.{cell}:8080/internal/v1/card-results' \
  HTTPS_PROXY=http://127.0.0.1:$CELL_PORT https_proxy=http://127.0.0.1:$CELL_PORT WORKLOAD_TLS_DIR="$SVID/token-service" WORKLOAD_TEST_CALLERS=$WORKLOAD_TEST_CALLERS SCHEME_PORT=$TOKEN_SCHEME_PORT \
  PORT=$TOKEN_PORT MANAGEMENT_PORT=9103 \
  "$WORK/bin/token-service" >"$WORK/log/token-service.log" 2>&1 &
echo $! >"$WORK/run/token-service.pid"
# Stage S: the risk model server and the risk engine (rules, Redis features, the model). As in a
# cell (ADR-0054), the model listens on loopback only and the workload proxy in front of it
# answers the risk engine over mutual TLS with the risk-model SVID.
(cd "$ROOT/ml/risk" && exec "$RISK_PYTHON" -m facepal_risk serve --model "$WORK/riskmodel" --host 127.0.0.1 --port $MODEL_INNER_PORT) \
  >"$WORK/log/risk-model.log" 2>&1 &
echo $! >"$WORK/run/risk-model.pid"
WORKLOAD_TLS_DIR="$SVID/risk-model" WORKLOAD_TEST_CALLERS=$WORKLOAD_TEST_CALLERS LISTEN_ADDR=127.0.0.1:$MODEL_PORT \
  UPSTREAM_URL=http://127.0.0.1:$MODEL_INNER_PORT MANAGEMENT_PORT=9109 \
  "$WORK/bin/workload-proxy" >"$WORK/log/risk-model-proxy.log" 2>&1 &
echo $! >"$WORK/run/risk-model-proxy.pid"
start risk-engine $RISK_PORT 9100 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/risk_engine \
  RISK_MODEL_URL=https://127.0.0.1:$MODEL_PORT RISK_FEATURES_FILE="$ROOT/ml/features/features.yaml"
start fpid-vault $VAULT_SVC_PORT 9095 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/fpid_vault ATTESTATION_ALLOW_SANDBOX=true
start trust-engine $TRUST_PORT 9096
start transaction-engine $ENGINE_PORT 9098 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/transaction_engine \
  BANK_MODE=connector CONNECTOR_URLS="sbka=https://127.0.0.1:$CONN_A_PORT,sbkb=https://127.0.0.1:$CONN_B_PORT" \
  CONNECTOR_HEALTH_URLS="sbka=https://127.0.0.1:$CONN_A_PORT/healthz,sbkb=https://127.0.0.1:$CONN_B_PORT/healthz" \
  CONNECTOR_TLS_CERT_FILE="$PKI/engine.crt" CONNECTOR_TLS_KEY_FILE="$PKI/engine.key" CONNECTOR_CA_FILE="$PKI/ca.crt" \
  PKCS11_LIBRARY="$SOFTHSM_LIB" PKCS11_PIN_FILE="$WORK/softhsm/pin" TRANSACTION_ENGINE_SIGNING_SLOT="$SLOT" INSTRUCTION_KEY_CREATE=true
start payment-request $PR_PORT 9097 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/payment_request \
  SIGNING_PROVIDER=pkcs11 PKCS11_LIBRARY="$SOFTHSM_LIB" PKCS11_PIN_FILE="$WORK/softhsm/pin" \
  PAYMENT_REQUEST_SIGNING_SLOT="$SLOT" LINK_KEY_CREATE=true LINK_BASE=https://pay.sandbox.facepal.example
# http:// webhook URLs are accepted only here (the receiver is local).
start merchant-api $MERCHANT_PORT 9099 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/merchant_api \
  SEED_MERCHANTS_FILE=$ROOT/sim/seed/data/merchants.yaml WEBHOOKS_ALLOW_LOCAL=true
# Stage V: reconciliation for cell-01 (Sandbox Banks A and B), next to the engine (ADR-0034).
start reconciliation $RECON_PORT 9107 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/reconciliation FACEPAL_CELL=cell-01
wait_http http://127.0.0.1:$BANK_PORT/v1/accounts/PS86SBKB000000000000000000002 bank-sim
wait_http http://127.0.0.1:$MODEL_INNER_PORT/v2/health/ready risk-model
wait_http http://127.0.0.1:9109/readyz risk-model-proxy
for m in 9095 9096 9097 9098 9099 9100 9107; do wait_http "http://127.0.0.1:$m/actuator/health/readiness" "service on $m"; done
wait_http http://127.0.0.1:9089/readyz push-sim
wait_http http://127.0.0.1:9094/readyz notifications
wait_http http://127.0.0.1:9102/readyz cards-sim
wait_http http://127.0.0.1:9103/readyz token-service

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

echo "== edge and bank connectors"
# The real cell router behind the edge stand-in. It sends each operation to the service that owns
# it (owners.yaml) by its cell name, "{service}.{cell}:8080", which the stand-in's cell side
# plays as HTTPS_PROXY; the services check the router's SVID (ADR-0052).
HTTPS_PROXY=http://127.0.0.1:$CELL_PORT https_proxy=http://127.0.0.1:$CELL_PORT WORKLOAD_TLS_DIR="$SVID/cell-router" \
  WORKLOAD_TEST_CALLERS="$WORKLOAD_TEST_CALLERS" \
  SERVICE_HOST='{service}.{cell}:8080' OWNERS_FILE="$ROOT/services/cell-router/owners.yaml" \
  OAUTH_JWKS_URL=http://127.0.0.1:$SIGNIN_PORT/realms/facepal-clients/protocol/openid-connect/certs \
  OAUTH_ISSUER=http://127.0.0.1:$SIGNIN_PORT/realms/facepal-clients \
  TENANTS_DIR="$WORK/tenants" CONTRACTS_DIR="$ROOT/contracts/openapi" CELL_URLS="cell-01=https://127.0.0.1:$CELL_PORT,cell-02=https://127.0.0.1:$CELL_PORT" \
  ATTESTATION_MODE=device DEVICE_DIRECTORY_URLS="cell-01=https://127.0.0.1:$VAULT_SVC_PORT,cell-02=https://127.0.0.1:$VAULT_SVC_PORT" \
  PORT=$ROUTER_PORT MANAGEMENT_PORT=9447 "$WORK/bin/cell-router" >"$WORK/log/cell-router.log" 2>&1 &
echo $! >"$WORK/run/cell-router.pid"
FRONT_ADDR=127.0.0.1:$EDGE_PORT GATEWAY_ADDR=127.0.0.1:$GATEWAY_EDGE_PORT CELL_ADDR=127.0.0.1:$CELL_PORT CA_FILE="$PKI/ca.crt" TLS_CERT_FILE="$PKI/edge.crt" \
  TLS_KEY_FILE="$PKI/edge.key" ROUTER_URL=https://127.0.0.1:$ROUTER_PORT \
  ENVOY_SVID_DIR="$SVID/envoy" ROUTER_ID=$TD/ns/edge/sa/cell-router \
  SERVICE_URLS="transaction-engine=https://127.0.0.1:$ENGINE_PORT,fpid-vault=https://127.0.0.1:$VAULT_SVC_PORT,payment-request=https://127.0.0.1:$PR_PORT,gateway-api=https://127.0.0.1:$GATEWAY_API_PORT,notifications=https://127.0.0.1:$NOTIFICATIONS_PORT,reconciliation=https://127.0.0.1:$RECON_PORT,risk-engine=https://127.0.0.1:$RISK_PORT,merchant-api=https://127.0.0.1:$MERCHANT_PORT" \
  "$WORK/bin/edge" >"$WORK/log/edge.log" 2>&1 &
echo $! >"$WORK/run/edge.pid"
wait_http http://127.0.0.1:9447/readyz cell-router
# The engine makes its instruction key at start; FacePal's JWKS shows it once payment-request has found it.
for _ in $(seq 1 60); do
  curl -fsS --cacert "$PKI/ca.crt" "https://127.0.0.1:$EDGE_PORT/.well-known/jwks.json" | grep -q '"instruction-key-1"' && break
  sleep 1
done
curl -fsS --cacert "$PKI/ca.crt" "https://127.0.0.1:$EDGE_PORT/.well-known/jwks.json" | grep -q '"instruction-key-1"' \
  || { echo "the instruction key never reached the JWKS"; exit 1; }

# A bank's path on a clean server (connector/README.md): install, make the key in the HSM, have
# FacePal sign the request, run. Each connector lives under its own prefix.
connector() { # <bank> <instructions port> <local port> <management port>
  local bank=$1 prefix="$WORK/connectors/$1"
  "$WORK/bin/facepal-connector" install --prefix "$prefix" --bank-id "$bank" --mode sandbox \
    --hsm-library "$SOFTHSM_LIB" --hsm-slot "$SLOT" --key-label "connector-$bank" \
    --orchestrator-url http://127.0.0.1:$BANK_PORT --gateway-url https://127.0.0.1:$EDGE_PORT --gateway-ca-file "$PKI/ca.crt" \
    --listen-instructions 127.0.0.1:$2 --listen-local 127.0.0.1:$3 --listen-management 127.0.0.1:$4 \
    --reconciliation-bic "$(sed -n 's/^bic: *//p' "$ROOT/tenants/$bank.yaml")" --iburaq-dir "$WORK/recon" \
    >"$WORK/log/connector-$bank-install.log"
  local etc="$prefix/etc/facepal-connector"
  install -m 0400 "$WORK/softhsm/pin" "$etc/hsm-pin"
  "$WORK/bin/facepal-connector" keygen --config "$etc/connector.yaml" --ip 127.0.0.1 >"$PKI/connector-$bank.csr" 2>/dev/null
  printf 'subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth,clientAuth\n' >"$PKI/connector-$bank.ext"
  openssl x509 -req -in "$PKI/connector-$bank.csr" -CA "$PKI/ca.crt" -CAkey "$PKI/ca.key" -CAcreateserial -days 1 \
    -extfile "$PKI/connector-$bank.ext" -out "$etc/connector.crt" 2>/dev/null
  cp "$PKI/ca.crt" "$etc/facepal-ca.crt"
  "$prefix/opt/facepal-connector/bin/facepal-connector" run --config "$etc/connector.yaml" >"$WORK/log/connector-$bank.log" 2>&1 &
  echo $! >"$WORK/run/connector-$bank.pid"
  wait_http "http://127.0.0.1:$4/readyz" "connector $bank"
}
connector sbka $CONN_A_PORT $CONN_A_LOCAL $CONN_A_MGMT
connector sbkb $CONN_B_PORT $CONN_B_LOCAL $CONN_B_MGMT

echo "== the bank dashboard: gateway-api, OPA and Sandbox Bank B's BFF"
# The BFF's public key goes into the bank's tenant file (a copy for this run), as an operator
# does with actor-keys after configure.sh made the key (ADR-0031); gateway-api trusts only it.
VAULT_TOKEN=$VAULT_TOKEN "$WORK/bin/actor-keys" -tenant sbkb -file "$WORK/tenants/sbkb.yaml" -write >"$WORK/log/actor-keys.log"
# gateway-api in the cell. It reaches the owning services by their cell names
# (https://{service}:8080); here the edge stand-in's cell side plays those names, as a proxy.
HTTPS_PROXY=http://127.0.0.1:$CELL_PORT https_proxy=http://127.0.0.1:$CELL_PORT NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost \
  WORKLOAD_TLS_DIR="$SVID/gateway-api" WORKLOAD_TEST_CALLERS=$WORKLOAD_TEST_CALLERS \
  DATABASE_URL="postgres://127.0.0.1:$PG_PORT/gateway_api?sslmode=disable" DB_USERNAME=facepal DB_CREDENTIALS_FILE="$WORK/none" \
  FACEPAL_TENANTS_DIR="$WORK/tenants" FACEPAL_CELL=cell-01 UPSTREAM_URL='https://{service}:8080' \
  PORT=$GATEWAY_API_PORT MANAGEMENT_PORT=9106 "$WORK/bin/gateway-api" >"$WORK/log/gateway-api.log" 2>&1 &
echo $! >"$WORK/run/gateway-api.pid"
# The policy sidecar: the same bundle the image builds in (services/dashboard-bff/policy/Dockerfile).
mkdir "$DASH/policy"
cp "$ROOT/services/dashboard-bff/policy/dashboard.rego" "$ROOT/services/dashboard-bff/policy/data.json" "$DASH/policy/"
"$OPA" run --server --addr 127.0.0.1:$OPA_PORT --disable-telemetry --log-level error "$DASH/policy" >"$WORK/log/opa.log" 2>&1 &
echo $! >"$WORK/run/opa.pid"
# Migrations as the owner, in migration-only mode (the chart's PreSync job, ADR-0032); the BFF
# itself then logs in as a member of the bank's app role, with Flyway off.
(cd "$WORK" && FACEPAL_MIGRATE_ONLY=true DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/dashboard_bff DB_USERNAME=facepal \
  DB_CREDENTIALS_FILE="$WORK/none" DB_APP_ROLE=dashboard_bff_sbkb_app java -jar "$ROOT/services/dashboard-bff/build/libs/app.jar" \
  >"$WORK/log/dashboard-bff-migrate.log" 2>&1)
"$PG_BIN/psql" -q -h 127.0.0.1 -p $PG_PORT -U facepal -d postgres -c "CREATE ROLE dashboard_bff_e2e LOGIN IN ROLE dashboard_bff_sbkb_app"
# The gateway's edge certificate comes from the e2e CA: the BFF trusts that CA only.
TRUST_PASS=$(secret)
keytool -importcert -noprompt -alias e2e-ca -file "$PKI/ca.crt" -keystore "$DASH/truststore.p12" -storetype PKCS12 \
  -storepass "$TRUST_PASS" >/dev/null 2>&1
start dashboard-bff $BFF_PORT 9104 DB_URL=jdbc:postgresql://127.0.0.1:$PG_PORT/dashboard_bff DB_USERNAME=dashboard_bff_e2e \
  DB_APP_ROLE=dashboard_bff_sbkb_app SPRING_FLYWAY_ENABLED=false DASHBOARD_TENANT=sbkb \
  DASHBOARD_PUBLIC_URL=http://127.0.0.1:$BFF_PORT DASHBOARD_SECURE_COOKIES=false "DASHBOARD_STATIC_DIR='$E2E_DASHBOARD_PAGES'" \
  OIDC_ISSUER=http://127.0.0.1:$SIGNIN_PORT/realms/bank-sbkb OIDC_CLIENT_SECRET_FILE="$DASH/oidc-client-secret" \
  KEYCLOAK_URL=http://127.0.0.1:$SIGNIN_PORT KEYCLOAK_REALM=bank-sbkb KEYCLOAK_ADMIN_SECRET_FILE="$DASH/keycloak-admin-secret" \
  OPA_URL=http://127.0.0.1:$OPA_PORT TRANSIT_KEY=dashboard-bff-sbkb \
  GATEWAY_URL=https://127.0.0.1:$GATEWAY_EDGE_PORT/v1 GATEWAY_CLIENT_ID=sbkb-dashboard \
  GATEWAY_TOKEN_URL=http://127.0.0.1:$SIGNIN_PORT/realms/facepal-clients/protocol/openid-connect/token \
  GATEWAY_CLIENT_SECRET_FILE="$DASH/gateway-client-secret" \
  "JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=$DASH/truststore.p12 -Djavax.net.ssl.trustStoreType=PKCS12 -Djavax.net.ssl.trustStorePassword=$TRUST_PASS'"
wait_http http://127.0.0.1:9105/readyz signin-sim
wait_http http://127.0.0.1:9106/readyz gateway-api
wait_http http://127.0.0.1:$OPA_PORT/health opa
wait_http http://127.0.0.1:9104/actuator/health/readiness dashboard-bff
[[ -n "${E2E_KAFKA_HOME:-}" ]] && "$ROOT/tests/load/live-bus.sh" connect "$WORK" $PG_PORT

# Stage W (ADR-0051): run a command against the stack instead of the tests, with its addresses.
# The production services as name|service URL|management URL|a POST path, for stage W's security
# checks (tests/security). Simulators and the test edges are left out.
stack_services() {
  local h=http://127.0.0.1 s=https://127.0.0.1 # the cell's services are workload TLS (ADR-0052)
  printf '%s;' "risk-engine|$s:$RISK_PORT|$h:9100|/internal/v1/risk/assessments" \
    "fpid-vault|$s:$VAULT_SVC_PORT|$h:9095|/v1/enrolments" \
    "trust-engine|$s:$TRUST_PORT|$h:9096|/internal/v1/approval-verifications" \
    "transaction-engine|$s:$ENGINE_PORT|$h:9098|/internal/v1/payments" \
    "payment-request|$s:$PR_PORT|$h:9097|/v1/payment-requests" \
    "merchant-api|$s:$MERCHANT_PORT|$h:9099|/internal/v1/sandbox/merchants/m_w4/keys" \
    "reconciliation|$s:$RECON_PORT|$h:9107|/internal/v1/reconciliation/runs" \
    "dashboard-bff|$h:$BFF_PORT|$h:9104|/api/reports/runs" \
    "notifications|$s:$NOTIFICATIONS_PORT|$h:9094|/internal/v1/webhooks" \
    "token-service|$s:$TOKEN_PORT|$h:9103|/internal/v1/cards" \
    "gateway-api|$s:$GATEWAY_API_PORT|$h:9106|/v1/payments/pay_w4/recalls" \
    "cell-router|$s:$ROUTER_PORT|$h:9447|/v1/payment-requests" \
    "risk-model|$s:$MODEL_PORT|$h:9109|/v2/models/facepal-risk/infer" \
    "connector|$h:$CONN_B_LOCAL|$h:$CONN_B_MGMT|/local/v1/enrolments" | sed 's/;$//'
}

if [[ -n "${E2E_STACK_CMD:-}" ]]; then
  # k6 cannot check a SPIFFE ID: it reaches payment-request, the engine and merchant-api through
  # local forwarders that call them as the test runner over workload TLS (ADR-0052).
  "$WORK/bin/asrunner" "$SVID/e2e-runner" "$WORKLOAD_SERVERS" 127.0.0.1:18097=https://127.0.0.1:$PR_PORT \
    127.0.0.1:18098=https://127.0.0.1:$ENGINE_PORT 127.0.0.1:18099=https://127.0.0.1:$MERCHANT_PORT >"$WORK/log/asrunner.log" 2>&1 &
  echo $! >"$WORK/run/asrunner.pid"
  for _ in $(seq 1 40); do curl -s -o /dev/null http://127.0.0.1:18099/ && break; sleep 0.25; done
  echo "== $E2E_STACK_CMD"
  cd "$ROOT"
  STACK_WORK="$WORK" STACK_PG="postgres://facepal@127.0.0.1:$PG_PORT" STACK_PKI="$PKI" \
    STACK_BANK_URL=http://127.0.0.1:$BANK_PORT STACK_POS_URL=http://127.0.0.1:18097 STACK_ENGINE_URL=http://127.0.0.1:18098 \
    STACK_MERCHANT_URL=http://127.0.0.1:18099 STACK_SVID="$SVID" STACK_WORKLOAD_SERVERS="$WORKLOAD_SERVERS" STACK_PHONE_URL=https://127.0.0.1:$EDGE_PORT \
    STACK_ENROL_URL=http://127.0.0.1:$CONN_B_LOCAL/local STACK_RISK_MANAGEMENT_URL=http://127.0.0.1:9100 \
    STACK_IBURAQ_URL=http://127.0.0.1:$IBURAQ_PORT STACK_PG_BIN="$PG_BIN" STACK_AS_PG="${AS_PG:-}" \
    STACK_PG_OPTS="$PG_OPTS" STACK_PG_SERVER_PORT=$PG_SERVER_PORT STACK_DBPROXY_ADMIN=http://127.0.0.1:55499 \
    STACK_DASHBOARD_URL=http://127.0.0.1:$BFF_PORT STACK_SIGNIN_URL=http://127.0.0.1:$SIGNIN_PORT \
    STACK_SERVICES="$(stack_services)" STACK_CONNECTOR_TLS=127.0.0.1:$CONN_B_PORT \
    bash -c "$E2E_STACK_CMD"
  exit $?
fi

echo "== milestone 1, the merchant checkout, notifications, the test terminal, the test website, the dashboard and the end of day"
cd "$ROOT"
PAYMENT_REQUEST_URL=https://127.0.0.1:$PR_PORT FPID_VAULT_URL=https://127.0.0.1:$VAULT_SVC_PORT \
  TRANSACTION_ENGINE_URL=https://127.0.0.1:$ENGINE_PORT BANK_URL=http://127.0.0.1:$BANK_PORT \
  MERCHANT_API_URL=https://127.0.0.1:$MERCHANT_PORT NOTIFICATIONS_URL=https://127.0.0.1:$NOTIFICATIONS_PORT \
  RISK_ENGINE_URL=https://127.0.0.1:$RISK_PORT E2E_SVID="$SVID" E2E_WORKLOAD_SERVERS="$WORKLOAD_SERVERS" \
  PUSH_SIM_URL=http://127.0.0.1:$PUSH_PORT \
  CARDS_SIM_URL=http://127.0.0.1:$CARDS_PORT TOKEN_SERVICE_URL=https://127.0.0.1:$TOKEN_PORT \
  E2E_RESTART_ENGINE="$WORK/run/restart-engine.sh" \
  E2E_TEST_TERMINAL="$E2E_TEST_TERMINAL" E2E_CHECKOUT_DIR="$E2E_CHECKOUT_DIR" \
  E2E_PAYER_CONNECTOR_LOCAL=http://127.0.0.1:$CONN_B_LOCAL E2E_PAYER_CONNECTOR=https://127.0.0.1:$CONN_B_PORT \
  E2E_PAYER_CONNECTOR_MGMT=http://127.0.0.1:$CONN_B_MGMT E2E_MERCHANT_CONNECTOR_MGMT=http://127.0.0.1:$CONN_A_MGMT \
  E2E_MERCHANT_CONNECTOR_LOCAL=http://127.0.0.1:$CONN_A_LOCAL E2E_IBURAQ_URL=http://127.0.0.1:$IBURAQ_PORT \
  E2E_RECONCILIATION_URL=https://127.0.0.1:$RECON_PORT \
  E2E_BFF_URL=http://127.0.0.1:$BFF_PORT E2E_SIGNIN_URL=http://127.0.0.1:$SIGNIN_PORT E2E_DASHBOARD_PAGES="$E2E_DASHBOARD_PAGES" \
  E2E_GATEWAY_API_LOG="$WORK/log/gateway-api.log" \
  E2E_EDGE_URL=https://127.0.0.1:$EDGE_PORT E2E_PKI="$PKI" E2E_EDGE_LOG="$WORK/log/edge.log" E2E_HSM_LIB="$SOFTHSM_LIB" E2E_HSM_SLOT="$SLOT" E2E_HSM_PIN_FILE="$WORK/softhsm/pin" \
  go test -tags e2e -count=1 -v ./tests/e2e/

echo "== DLP: no card numbers in any database or service log (the card simulator plays the issuer)"
go run ./tests/dlp -db "postgres://facepal@127.0.0.1:$PG_PORT/postgres?sslmode=disable" -logs "$WORK/log" \
  -skip cards.log -expect token_service.cards,token_service.instructions
