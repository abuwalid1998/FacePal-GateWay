#!/usr/bin/env bash
# The local chaos drill (stage W, W.2, ADR-0051): run by in-stack-payments.sh (DURING) while the
# measured k6 run is going. One after another it kills a process with SIGKILL, leaves it down
# for DOWN seconds and starts it again with the same command line, environment and log, then
# waits until it is ready. What it did goes to $OUT/chaos-events.tsv; the ledger check after the
# run judges the money, and the share of unknown statuses resolved within 60 s.
#
# The same failures as platform/chaos/experiments, as far as one machine has them: a pod is a
# process here, and losing the database or Redis is losing their process.
set -uo pipefail
OUT=${OUT:?} DOWN=${DOWN:-5} GAP=${GAP:-30}
EVENTS="$OUT/chaos-events.tsv"
printf 'component\tkilled_at\tready_at\tdown_s\tready_after_s\n' >"$EVENTS"

now() { date -u +%H:%M:%S; }
secs() { date +%s; }

ready() { # <check command...>: wait up to 180 s
  for _ in $(seq 1 360); do "$@" >/dev/null 2>&1 && return 0; sleep 0.5; done
  return 1
}
http_ok() { curl -fsS -o /dev/null --max-time 2 "$1"; }

record() { # <component> <killed epoch> <killed hh:mm:ss>
  local t=$(secs)
  printf '%s\t%s\t%s\t%s\t%s\n' "$1" "$3" "$(now)" "$DOWN" "$((t - $2))" >>"$EVENTS"
  echo "chaos: $1 back after $((t - $2)) s"
}

# respawn <name> <readiness URL>: a process from $STACK_WORK/run/<name>.pid.
respawn() {
  local name=$1 url=$2 pidfile="$STACK_WORK/run/$1.pid" pid cwd log
  pid=$(cat "$pidfile")
  local -a args envs
  mapfile -d '' args <"/proc/$pid/cmdline" || return 1
  mapfile -d '' envs <"/proc/$pid/environ" || return 1
  cwd=$(readlink "/proc/$pid/cwd")
  log=$(readlink "/proc/$pid/fd/1")
  local t=$(secs) at=$(now)
  echo "chaos: kill -9 $name"
  kill -9 "$pid"
  while kill -0 "$pid" 2>/dev/null; do sleep 0.1; done
  sleep "$DOWN"
  (cd "$cwd" && exec env -i "${envs[@]}" "${args[@]}" >>"$log" 2>&1) &
  echo $! >"$pidfile"
  ready http_ok "$url" || { echo "chaos: $name did not come back" >&2; return 1; }
  record "$name" "$t" "$at"
}

# Redis renames its process, so it is started again from its settings; it keeps nothing on disk.
respawn_redis() {
  local pidfile="$STACK_WORK/run/redis.pid" t=$(secs) at=$(now)
  echo "chaos: kill -9 redis"
  kill -9 "$(cat "$pidfile")"
  sleep "$DOWN"
  redis-server --port "${STACK_REDIS_PORT:-56379}" --bind 127.0.0.1 --save '' --appendonly no >>"$STACK_WORK/log/redis.log" 2>&1 &
  echo $! >"$pidfile"
  ready redis-cli -p "${STACK_REDIS_PORT:-56379}" ping || return 1
  record redis "$t" "$at"
}

# PostgreSQL: an immediate stop is a crash (no checkpoint); the restart replays the WAL.
restart_postgres() {
  local t=$(secs) at=$(now)
  echo "chaos: PostgreSQL immediate stop"
  # shellcheck disable=SC2086 # STACK_AS_PG is a command prefix or empty
  $STACK_AS_PG "$STACK_PG_BIN/pg_ctl" -D "$STACK_WORK/pg" -m immediate stop >/dev/null
  sleep "$DOWN"
  # shellcheck disable=SC2086
  $STACK_AS_PG "$STACK_PG_BIN/pg_ctl" -D "$STACK_WORK/pg" -w -l "$STACK_WORK/pg/log" start -o "$STACK_PG_OPTS" >/dev/null || return 1
  record postgresql "$t" "$at"
}

failed=0
step() { sleep "$GAP"; "$@" || failed=1; }
sleep 10
step respawn transaction-engine http://127.0.0.1:9098/actuator/health/readiness
step respawn payment-request http://127.0.0.1:9097/actuator/health/readiness
step respawn risk-engine http://127.0.0.1:9100/actuator/health/readiness
step respawn_redis
step respawn connector-sbkb http://127.0.0.1:19081/readyz
step restart_postgres
step respawn fpid-vault http://127.0.0.1:9095/actuator/health/readiness
exit $failed
