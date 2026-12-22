# Kafka Connect for the outbox connectors (ADR-0084, ADR-0085): Strimzi's image with YugabyteDB's
# build of Debezium's PostgreSQL connector, checked against its published release by digest. Built
# and signed by build-sign.yml. Build from the repository root:
#   docker build -f platform/images/kafka-connect/Dockerfile .
FROM quay.io/strimzi/kafka:0.45.0-kafka-3.9.0
USER root:root
ADD --chown=1001:0 --chmod=0444 --checksum=sha256:3f63bf6a1b231d2d85428bf5cb08338b20ad71c2fe97b57ed14d28189251ed30 \
  https://github.com/yugabyte/debezium/releases/download/dz.2.5.2.yb.2024.2.4/debezium-connector-yugabytedb-dz.2.5.2.yb.2024.2.4-jar-with-dependencies.jar \
  /opt/kafka/plugins/yugabytedb/debezium-connector-yugabytedb.jar
USER 1001
