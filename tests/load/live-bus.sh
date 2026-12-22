#!/usr/bin/env bash
# Kafka and the outbox connectors for a local stack run (stage W item 17): the path an event takes
# from a service's database to the live monitor. Started by tests/e2e/run.sh when E2E_KAFKA_HOME
# (Apache Kafka 3.9) and E2E_DEBEZIUM_DIR (the unpacked debezium-connector-postgres plug-in) are set.
#
#   live-bus.sh kafka <work>              one broker with the event topics
#   live-bus.sh connect <work> <pg port>  one Kafka Connect with the outbox connectors
#
# The connectors are the ones the cluster runs (platform/data/kafka); only the database's address, its
# login, the connector's build and the broker differ. So a wrong setting there fails here too.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=$2
BUS="$WORK/bus"
BROKER=127.0.0.1:19092
KAFKA=${E2E_KAFKA_HOME:?}
SERVICES=${E2E_BUS_SERVICES:-"transaction-engine payment-request notifications risk-engine reconciliation fpid-vault"}
# The machine-wide Java options are for tools that download; the broker does not.
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
export LOG_DIR="$BUS/log" KAFKA_HEAP_OPTS="-Xms256m -Xmx512m"

case "$1" in
  kafka)
    mkdir -p "$BUS/log"
    cat >"$BUS/broker.properties" <<P
process.roles=broker,controller
node.id=1
controller.quorum.voters=1@127.0.0.1:19093
listeners=PLAINTEXT://$BROKER,CONTROLLER://127.0.0.1:19093
controller.listener.names=CONTROLLER
log.dirs=$BUS/data
offsets.topic.replication.factor=1
auto.create.topics.enable=false
P
    "$KAFKA/bin/kafka-storage.sh" format -t "$("$KAFKA/bin/kafka-storage.sh" random-uuid)" -c "$BUS/broker.properties" >/dev/null
    "$KAFKA/bin/kafka-server-start.sh" "$BUS/broker.properties" >"$WORK/log/kafka.log" 2>&1 &
    echo $! >"$WORK/run/kafka.pid"
    for _ in $(seq 1 60); do grep -q "Kafka Server started" "$WORK/log/kafka.log" && break; sleep 0.5; done
    # The same families as the development stack (platform/local/kafka-topics.sh).
    for family in $(sed -n 's/^for family in \(.*\); do$/\1/p' "$ROOT/platform/local/kafka-topics.sh"); do
      "$KAFKA/bin/kafka-topics.sh" --bootstrap-server $BROKER --create --if-not-exists --topic "facepal.$family.v1" --partitions 6 >/dev/null &
      while (($(jobs -rp | wc -l) > 4)); do sleep 0.1; done # the broker is one of these jobs
    done
    sleep 3
    "$KAFKA/bin/kafka-topics.sh" --bootstrap-server $BROKER --list | grep -q '^facepal.payment.v1$'
    ;;
  connect)
    cat >"$BUS/connect.properties" <<P
bootstrap.servers=$BROKER
key.converter=org.apache.kafka.connect.storage.StringConverter
value.converter=org.apache.kafka.connect.storage.StringConverter
offset.storage.file.filename=$BUS/offsets
offset.flush.interval.ms=1000
plugin.path=${E2E_DEBEZIUM_DIR:?}
listeners=http://127.0.0.1:18083
P
    # Locally the database is PostgreSQL, so the connector is Debezium's own; the cluster's is
    # YugabyteDB's build of it. Every other setting is the cluster's.
    helm template kafka "$ROOT/platform/data/kafka" --show-only templates/outbox-connectors.yaml \
      --set connect.connectorClass="${E2E_CONNECTOR_CLASS:-io.debezium.connector.postgresql.PostgresConnector}" >"$BUS/connectors.yaml"
    files=()
    for s in $SERVICES; do
      python3 - "$BUS/connectors.yaml" "$s" "$BUS/$s.properties" "$3" <<'PY'
import sys, yaml
src, service, out, port = sys.argv[1:]
r = next(d for d in yaml.safe_load_all(open(src)) if d and d["metadata"]["name"] == f"{service}-outbox")
c = r["spec"]["config"]
c.update({"database.hostname": "127.0.0.1", "database.port": port, "database.user": "facepal", "database.password": "-"})
lines = [f"name={r['metadata']['name']}", f"connector.class={r['spec']['class']}", f"tasks.max={r['spec']['tasksMax']}"]
for k, v in c.items():
    lines.append(f"{k}={str(v).lower() if isinstance(v, bool) else v}")
open(out, "w").write("\n".join(lines) + "\n")
PY
      files+=("$BUS/$s.properties")
    done
    "$KAFKA/bin/connect-standalone.sh" "$BUS/connect.properties" "${files[@]}" >"$WORK/log/connect.log" 2>&1 &
    echo $! >"$WORK/run/connect.pid"
    # Every connector's task runs, or the run stops here and says which does not.
    for _ in $(seq 1 90); do
      bad=""
      for s in $SERVICES; do
        [[ "$(curl -fsS "http://127.0.0.1:18083/connectors/$s-outbox/status" 2>/dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin)["tasks"][0]["state"])' 2>/dev/null)" == RUNNING ]] || bad+=" $s"
      done
      [[ -z "$bad" ]] && { sleep 3; echo "outbox connectors running: $SERVICES"; exit 0; }
      sleep 1
    done
    echo "outbox connectors not running:$bad" >&2
    exit 1
    ;;
esac
