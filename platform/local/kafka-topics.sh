#!/bin/bash
# Creates one topic per event family (contracts/events/README.md). Idempotent.
set -euo pipefail
for family in payment face_check approval risk bank iburaq merchant exception recall_refund fraud integration sdk device notification_dlq reconciliation; do
  /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --create --if-not-exists \
    --topic "facepal.${family}.v1" --partitions 6 --replication-factor 1
done
