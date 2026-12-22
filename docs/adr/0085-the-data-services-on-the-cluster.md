# ADR-0085: YugabyteDB, Kafka and Redis on the cluster, one of each per cluster for now

Date: 2026-12-22. Status: accepted. Stage W. Amends ADR-0003 and ADR-0084.

## Context

Every service names a database, Kafka and Redis, and nothing deployed them. The design
(techstack) gives each cell its own three. The addresses in the services' values are shared by all
cells of a cluster.

## Options

1. One of each per cell. As designed; needs per-cell addresses in every service, Vault roles per
   cell and three times the nodes in the sandbox.
2. One of each per cluster, at the addresses the services already use.
3. Managed cloud services. Site A has none, and the data must stay on hardware FacePal names.

For Kafka Connect: a connector per cell, or one per database.

## Decision

Option 2 now, option 1 before a production cluster gets its second cell. A test
(`tests/golive/test_data_services.py`) refuses a second production cell on a cluster until then.

- `platform/data/` holds three add-ons, installed like the others: Strimzi 0.45 (Kafka 3.9),
  the YugabyteDB chart (2024.2) and the Redis operator. Each has three nodes, one per zone, on the
  `data` node pool (ADR-0082), and encrypted volumes that are kept when a claim is deleted.
- YugabyteDB makes its own CA through cert-manager, because the chart's default CA key is
  published. Sign-in is on and there is no load balancer.
- `platform/data/databases.sh` makes each database and its owner, outbox and dashboard roles. It
  runs once per site, before Vault takes over the admin login, and may be run again.
- The outbox connectors move from the service chart to `platform/data/kafka`: one per database.
  With one per cell, two cells on one database would publish every event twice.
- Connect uses YugabyteDB's own build of Debezium, checked by digest, in an image we build and sign.
- Redis never evicts: a forgotten nonce could let an approval be replayed. When it is full, writes
  fail and approvals are refused.

## Consequences

- Cells on one cluster share these failures. Losing the database stops all of them.
- Nothing here has run on a cluster. Checked: rendering, the Kafka, topic, Connect and Redis
  resources against their operators' schemas, the database script and Vault logins on PostgreSQL,
  and the connector settings with Debezium's PostgreSQL build. YugabyteDB's build was not run.
- Redis and the notification service's Kafka listener have no TLS or password. Network policy is
  their only guard. Both are listed in `docs/stages/skipped.md`.
- Sizes are the sandbox's. Production sizes come from the staging load run.
