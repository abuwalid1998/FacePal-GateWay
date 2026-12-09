# ADR-0013: Service template: persistence, outbox and telemetry

- Status: proposed (platform lead)
- Date: 2026-12-09
- Stage: H

## Context
Stage H says every service starts complete: logs, traces, metrics, health, Vault database
credentials, a transactional outbox with Debezium, Flyway and a Helm values file. Several
library and wiring choices are not fixed by the documents.

## Decisions
1. **Persistence (Kotlin)**: Spring `JdbcClient` with explicit SQL and Flyway, PostgreSQL driver
   against YugabyteDB YSQL, in `libs/service-kit-data`. No JPA: payment state transitions are
   explicit SQL with optimistic checks, which reads better in review and behaves predictably on
   a distributed database.
2. **Database tests** run on a real PostgreSQL started from the machine's packages
   (`LocalPostgres` test fixture), not H2 and not Docker. Skipped where PostgreSQL is missing,
   but CI sets `FACEPAL_REQUIRE_POSTGRES=1` so a skip fails the build.
3. **Outbox**: `Outbox.write` refuses to run outside a transaction. Rows carry `topic`,
   `aggregate_id` (the Kafka key), `event_type`, `tenant_id` and `traceparent`. Debezium's
   outbox event router (Strimzi `KafkaConnector`, rendered by the base chart when
   `outbox.enabled`) routes by `topic`. Old rows are deleted by housekeeping, not on publish.
4. **Vault credentials** are rendered by the Vault agent to `/vault/secrets/db` as
   `db.username`/`db.password`; Kotlin imports the file as properties. Vault's role list is read
   from `services/*/deploy/values.yaml`, so a new service needs no Vault edit.
5. **Telemetry**: Kotlin uses Micrometer tracing with the OpenTelemetry bridge and OTLP gRPC,
   plus the Prometheus registry. Go uses `libs/go/telemetry` (OpenTelemetry SDK, OTLP gRPC for
   traces and metrics, `otelhttp`). Health and metrics are on a separate management port.
6. **Observability stack** through Argo CD: kube-prometheus-stack, Loki, Tempo and the
   OpenTelemetry Collector, which also drops attributes named like secrets as a second line of
   defence. One standard Grafana dashboard (`platform/observability/dashboards`).

## Consequences
`make new-service` output is tested in CI by generating a Go and a Kotlin service and running
their tests.
