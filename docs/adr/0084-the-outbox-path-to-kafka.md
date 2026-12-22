# ADR-0084: The outbox's path to Kafka works, is cleaned up, and is measured

Date: 2026-12-22. Status: accepted. Stage W. Amends ADR-0013 and ADR-0018.

## Context

Services write events to an outbox table and a Debezium connector carries them to Kafka. The
connectors had only ever been rendered. Running them showed three faults:

- All six used Debezium's default replication slot, `debezium`. A slot's name is unique on the
  whole server, so the second connector failed with "replication slot already exists".
- No login existed that could read a change stream, and Debezium would have needed the right to
  make its own publication.
- Nothing ever deleted an outbox row or a stored idempotency answer. Both tables grew with every
  payment.

The design's "live events on screen in under 2 seconds" had no measurement.

## Options

1. Publications: made by Debezium (needs a table owner's login), or by each service's migration.
2. Cleaning up: a database job, a delete in the connector, or the service itself on a timer.
3. Measuring: a browser timing the list, or a client of the dashboard's stream comparing arrival
   with the event's own time.

## Decision

- Each connector has its own slot. Each service's migration makes the publication
  `facepal_outbox` for its outbox table only; the connector may not make one.
- Vault gives each connector a 24-hour login, `<service>-cdc`: replication, and read access to the
  outbox, nothing else. A connector whose login has run out is restarted with a new one.
- The services delete, in small batches: outbox rows after 7 days, idempotency answers after 48
  hours (the contracts promise 24). Kafka keeps events 7 days too.
- `ledger live` reads the dashboard's stream as a signed-in user would and reports the delay.

## Consequences

- Measured locally at 5 payments a second, through PostgreSQL, Debezium, Kafka, the notification
  service and the BFF: p50 0.52 s, p95 0.90 s, worst 1.76 s over 2,435 events
  (`docs/evidence/W/live-local/`). It leaves out the browser's drawing. Staging must repeat it.
- A connector down for more than 7 days loses events. Its slot also holds the database's log
  meanwhile, which `FacePalVolumeFilling` reports first.
