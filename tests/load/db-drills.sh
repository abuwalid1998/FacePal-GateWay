#!/usr/bin/env bash
# The database drills (stage W, W.3, ADR-0051), run by tests/e2e/run.sh (E2E_STACK_CMD with
# E2E_DB_DRILLS=1: PostgreSQL behind tests/load/dbproxy, its WAL archived). Each part runs
# payments under load (tests/load/payments.js) and then the ledger check:
#
#   latency   the same load with 0, 1, 2 and 5 ms added to every database round trip: what the
#             distance between database locations costs a payment (ADR-0003's open point)
#   restore   a base backup, then under load a named restore point; the backup and the archived
#             WAL are restored to it on another port, timed, and checked against the live rows
#   failover  a synchronous standby; under load the primary is killed (SIGKILL), the standby
#             promoted and the proxy pointed at it; timed to the first payment credited after,
#             and the ledger must find every approved payment (RPO 0)
#
# Results go to $OUT/<part>/. Exits non-zero if any part fails.
set -uo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT=${OUT:?}
mkdir -p "$OUT"
MIX=${MIX:-70,25,5}
MERCHANT_IBAN=PS87SBKA000000000000000900001 # mer_001 at Sandbox Bank A (sim/seed/data)
SINK_PORT=18990
PG="$STACK_PG_BIN" W="$STACK_WORK"
ADMIN=$STACK_DBPROXY_ADMIN
# Below the ephemeral range (32768 and up): a server started mid-run on a port in that range can
# find it taken by one of the many client connections open under load.
STANDBY_PORT=25452 RESTORE_PORT=25462
as_pg() { $STACK_AS_PG "$@"; } # shellcheck disable=SC2086
# The stack's own stop knows only the first server: stop the copies made here.
stop_copies() { for d in pg-standby pg-restore; do [[ -f "$W/$d/postmaster.pid" ]] && as_pg "$PG/pg_ctl" -D "$W/$d" -m fast stop >/dev/null 2>&1; done; }
trap stop_copies EXIT
sql() { "$PG/psql" -qAtX -h 127.0.0.1 -p "$1" -U facepal -d "${3:-postgres}" -c "$2"; }

(cd "$ROOT" && go build -o "$W/bin/ledger" ./tests/load/ledger) || exit 1
LEDGER="$W/bin/ledger"
"$LEDGER" sink -addr 127.0.0.1:$SINK_PORT >"$W/log/webhook-sink.log" 2>&1 &
echo $! >"$W/run/webhook-sink.pid"

k6run() { # <out dir> <rate> <duration> <first customer offset> <customers>
  local dir=$1 rate=$2 duration=$3 offset=$4 customers=$5
  mkdir -p "$dir"
  SSL_CERT_FILE="$STACK_PKI/ca.crt" k6 run --quiet --no-usage-report --no-thresholds --summary-export "$dir/k6-summary.json" \
    -e RATE="$rate" -e DURATION="$duration" -e MIX="$MIX" -e LOAD_CUSTOMERS="$((offset + customers))" -e CUSTOMER_OFFSET="$offset" \
    -e PHONE_URL="$STACK_PHONE_URL" -e ENROL_URL="$STACK_ENROL_URL" -e POS_URL="$STACK_POS_URL" \
    -e ENGINE_URL="$STACK_ENGINE_URL" -e MERCHANT_URL="$STACK_MERCHANT_URL" \
    -e WEBHOOK_URL="http://127.0.0.1:$SINK_PORT/hooks" "$ROOT/tests/load/payments.js" >"$dir/k6.txt" 2>&1
  # Only the metrics are kept: setup()'s data holds the run's test keys (CLAUDE.md).
  python3 - "$dir/k6-summary.json" <<'PY'
import json, sys
p = sys.argv[1]
d = json.load(open(p))
json.dump({"metrics": d.get("metrics", {})}, open(p, "w"), indent=1, sort_keys=True)
PY
}
ledger() { # <out dir> <first customer offset> <customers> <merchant before> <since>
  "$LEDGER" check -root "$ROOT" -db "$STACK_PG/transaction_engine?sslmode=disable" -bank "$STACK_BANK_URL" \
    -first $(($2 + 1)) -customers "$3" -merchant-iban $MERCHANT_IBAN -merchant-before "$4" -since "$5" \
    -k6 "$1/k6-summary.json" -grace 3m -out "$1/ledger.json" >/dev/null
}
balance() { "$LEDGER" balance -bank "$STACK_BANK_URL" -iban $MERCHANT_IBAN; }
stamp() { date -u +%Y-%m-%dT%H:%M:%SZ; }
writes() { curl -fsS "$ADMIN/stats" | python3 -c 'import json,sys; print(json.load(sys.stdin)["client_writes"])'; }
failed=0
# DRILLS picks the drills to run, in this order (default: all three).
want() { [[ " ${DRILLS:-latency restore failover} " == *" $1 "* ]]; }

echo "== warm-up"
k6run "$W/warmup" 4 30s 5000 1000
sleep 10

offset=0
if want latency; then # ---- latency ------------------------------------------------------------------
printf 'rtt_asked_ms\trtt_held_ms\tpayments\tgateway_work_med_ms\tgateway_work_p95_ms\ttap_to_approved_med_ms\ttap_to_approved_p95_ms\tdb_writes_per_payment\tgateway_round_trips_in_series\tledger\n' >"$OUT/latency.tsv"
for ms in 0 1 2 5; do
  echo "== latency: +$ms ms a round trip"
  dir="$OUT/latency-${ms}ms"
  curl -fsS -X POST "$ADMIN/delay?ms=$ms"
  before=$(balance) since=$(stamp) w0=$(writes)
  sleep 1
  k6run "$dir" 5 1m "$offset" 200
  w1=$(writes) held=$(curl -fsS "$ADMIN/stats" | python3 -c 'import json,sys; print(json.load(sys.stdin)["held_round_trip_ms"])')
  ledger "$dir" "$offset" 200 "$before" "$since" && verdict=ok || { verdict=FAIL; failed=1; }
  python3 - "$dir/k6-summary.json" "$ms" "$held" "$((w1 - w0))" "$verdict" "$OUT/latency.tsv" >>"$OUT/latency.tsv" <<'PY'
import json, sys
summary, asked, held, writes, verdict, table = sys.argv[1:]
m = json.load(open(summary))["metrics"]
n = int(m["payments_approved"]["count"])
g, t = m["gateway_work"], m["tap_to_approved"]
held = float(held) if float(asked) > 0 else 0.0
# Round trips gateway work waits for one after another: what the held delay added to its median,
# divided by the delay, against the first row (no delay).
rows = [r.split("\t") for r in open(table).read().splitlines()[1:]]
series = f'{(g["med"] - float(rows[0][3])) / held:.0f}' if rows and held > 0 else "-"
print("\t".join([asked, f"{held:.2f}", str(n), f'{g["med"]:.1f}', f'{g["p(95)"]:.1f}', f'{t["med"]:.0f}',
                 f'{t["p(95)"]:.0f}', f"{int(writes) / max(n, 1):.0f}", series, verdict]))
PY
  offset=$((offset + 200))
done
curl -fsS -X POST "$ADMIN/delay?ms=0"
cat "$OUT/latency.tsv"
fi

if want restore; then # ---- restore ------------------------------------------------------------
echo "== restore: base backup, then a restore point under load"
dir="$OUT/restore"
mkdir -p "$dir"
as_pg rm -rf "$W/pg-base" "$W/pg-restore"
as_pg "$PG/pg_basebackup" -h 127.0.0.1 -p "$STACK_PG_SERVER_PORT" -U facepal -D "$W/pg-base" -X stream -c fast || exit 1
before=$(balance) since=$(stamp)
k6run "$dir" 5 2m "$offset" 300 &
K6=$!
sleep 60
low=$(sql "$STACK_PG_SERVER_PORT" "SELECT count(*) FROM payments" transaction_engine)
mark=$(stamp)
sql "$STACK_PG_SERVER_PORT" "SELECT pg_create_restore_point('w3_drill')" >/dev/null
high=$(sql "$STACK_PG_SERVER_PORT" "SELECT count(*) FROM payments" transaction_engine)
seg=$(sql "$STACK_PG_SERVER_PORT" "SELECT pg_walfile_name(pg_switch_wal())")
for _ in $(seq 1 60); do
  [[ "$(sql "$STACK_PG_SERVER_PORT" "SELECT last_archived_wal >= '$seg' FROM pg_stat_archiver")" == t ]] && break
  sleep 1
done
t0=$(date +%s.%N)
as_pg cp -a "$W/pg-base" "$W/pg-restore"
as_pg touch "$W/pg-restore/recovery.signal"
as_pg rm -f "$W/pg-restore/postmaster.pid"
as_pg sh -c "cat >>'$W/pg-restore/postgresql.auto.conf'" <<CONF
restore_command = 'cp $W/wal-archive/%f %p'
recovery_target_name = 'w3_drill'
recovery_target_action = 'promote'
archive_mode = off
CONF
as_pg "$PG/pg_ctl" -D "$W/pg-restore" -w -t 300 -l "$W/pg-restore.log" start \
  -o "-p $RESTORE_PORT -k $W/pg-restore -c listen_addresses=127.0.0.1 -c fsync=off" >/dev/null || failed=1
for _ in $(seq 1 300); do [[ "$(sql $RESTORE_PORT "SELECT pg_is_in_recovery()" 2>/dev/null)" == f ]] && break; sleep 0.2; done
t1=$(date +%s.%N)
wait $K6
ledger "$dir" "$offset" 300 "$before" "$since" || failed=1
restored=$(sql $RESTORE_PORT "SELECT count(*) FROM payments" transaction_engine)
# Every payment the restored copy holds exists live with the same amount and currency, and every
# payment made well before the restore point (2 s) is in the copy.
"$PG/psql" -qAtX -h 127.0.0.1 -p $RESTORE_PORT -U facepal -d transaction_engine \
  -c "COPY (SELECT id, amount, currency FROM payments ORDER BY id) TO STDOUT" >"$W/restored.tsv"
"$PG/psql" -qAtX -h 127.0.0.1 -p "$STACK_PG_SERVER_PORT" -U facepal -d transaction_engine \
  -c "COPY (SELECT id, amount, currency FROM payments ORDER BY id) TO STDOUT" >"$W/live.tsv"
"$PG/psql" -qAtX -h 127.0.0.1 -p "$STACK_PG_SERVER_PORT" -U facepal -d transaction_engine \
  -c "COPY (SELECT id FROM payments WHERE created_at <= timestamptz '$mark' - interval '2 seconds' ORDER BY id) TO STDOUT" >"$W/before-mark.tsv"
not_live=$(comm -23 "$W/restored.tsv" "$W/live.tsv" | wc -l)
missing=$(comm -23 "$W/before-mark.tsv" <(cut -f1 "$W/restored.tsv") | wc -l)
verdict=ok
((restored >= low && restored <= high && not_live == 0 && missing == 0)) || { verdict=FAIL; failed=1; }
{
  echo "restore_point=$mark"
  echo "payments_live_just_before=$low payments_live_just_after=$high payments_restored=$restored"
  echo "restored_rows_not_matching_live=$not_live payments_made_2s_before_point_missing=$missing"
  echo "restore_seconds=$(python3 -c "print(f'{$t1 - $t0:.1f}')") base_backup_mb=$(du -sm "$W/pg-base" | cut -f1)"
  echo "verdict=$verdict"
} | tee "$dir/restore.txt"
as_pg "$PG/pg_ctl" -D "$W/pg-restore" -m fast stop >/dev/null
fi
offset=$((offset + 300))

if want failover; then # ---- failover ----------------------------------------------------------
echo "== failover: a synchronous standby, then the primary killed under load"
dir="$OUT/failover"
mkdir -p "$dir"
as_pg rm -rf "$W/pg-standby"
as_pg "$PG/pg_basebackup" -h 127.0.0.1 -p "$STACK_PG_SERVER_PORT" -U facepal -D "$W/pg-standby" -X stream -c fast -R \
  -d "application_name=standby1" || exit 1
as_pg "$PG/pg_ctl" -D "$W/pg-standby" -w -l "$W/pg-standby.log" start \
  -o "-p $STANDBY_PORT -k $W/pg-standby -c listen_addresses=127.0.0.1 -c fsync=off -c archive_mode=off" >/dev/null || {
  echo "the standby did not start:"; tail -20 "$W/pg-standby.log"; exit 1
}
sql "$STACK_PG_SERVER_PORT" "ALTER SYSTEM SET synchronous_standby_names = 'standby1'" >/dev/null
sql "$STACK_PG_SERVER_PORT" "SELECT pg_reload_conf()" >/dev/null
for _ in $(seq 1 50); do
  [[ "$(sql "$STACK_PG_SERVER_PORT" "SELECT sync_state FROM pg_stat_replication WHERE application_name = 'standby1'")" == sync ]] && break
  sleep 0.2
done
state=$(sql "$STACK_PG_SERVER_PORT" "SELECT sync_state FROM pg_stat_replication WHERE application_name = 'standby1'")
echo "standby: $state"
before=$(balance) since=$(stamp)
k6run "$dir" 5 2m "$offset" 300 &
K6=$!
sleep 50
primary=$(head -1 "$W/pg/postmaster.pid")
killed=$(date +%s.%N) killed_at=$(stamp)
kill -9 "$primary"
as_pg "$PG/pg_ctl" -D "$W/pg-standby" -w promote >/dev/null || failed=1
curl -fsS -X POST "$ADMIN/target?addr=127.0.0.1:$STANDBY_PORT"
switched=$(date +%s.%N)
# Recovered: the first payment created after the kill is credited.
recovered=""
for _ in $(seq 1 600); do
  n=$(sql $STANDBY_PORT "SELECT count(*) FROM payments WHERE created_at > timestamptz '$killed_at' AND status IN ('CREDITED','FINAL','REFUNDED')" transaction_engine 2>/dev/null)
  if [[ "${n:-0}" -gt 0 ]]; then recovered=$(date +%s.%N); break; fi
  sleep 0.5
done
wait $K6
ledger "$dir" "$offset" 300 "$before" "$since" || failed=1
python3 - "$killed" "$switched" "${recovered:-0}" "$state" >"$dir/failover.txt" <<'PY'
import sys
k, s, r, state = float(sys.argv[1]), float(sys.argv[2]), float(sys.argv[3]), sys.argv[4]
print(f"standby_sync_state={state}")
print(f"promoted_and_switched_after_s={s - k:.1f}")
print(f"first_payment_credited_after_s={(r - k):.1f}" if r else "first_payment_credited_after_s=never")
print("rto_target_s=300 verdict=" + ("ok" if r and r - k < 300 else "FAIL"))
PY
cat "$dir/failover.txt"
grep -q "verdict=ok" "$dir/failover.txt" || failed=1
fi
{
  echo "cpus=$(nproc) memory_gb=$(awk '/MemTotal/ {printf "%d", $2/1048576}' /proc/meminfo)"
  echo "failed=$failed"
} >"$OUT/run.txt"
exit $failed
