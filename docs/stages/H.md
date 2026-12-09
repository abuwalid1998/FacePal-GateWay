# Stage H: Service template and observability

Status: Built, awaiting human review

Goal: Every new service starts complete: logs, traces, metrics, health, security, outbox

Depends on: D, E

Build: Kotlin Spring Boot template and Go template with OpenTelemetry, structured logs that mask sensitive fields, health and readiness checks, Vault database credentials, transactional outbox with Debezium, Flyway migrations, Helm values file; Prometheus, Loki, Tempo and Grafana installed; a standard service dashboard

Tasks:

- [x] H.1 templates/kotlin-service
- [x] H.2 templates/go-service
- [x] H.3 platform/logging/mask.yaml and masking in both templates
- [x] H.4 make new-service
- [x] H.5 Observability stack and standard Grafana dashboard

Agent prompt:

```text
Read CLAUDE.md. Create templates/kotlin-service and templates/go-service with the features in docs/stages/H.md and a make new-service target. Logs must mask fields named in platform/logging/mask.yaml. Install the observability stack through Argo CD and add a Grafana dashboard template.
```

Done when:

- [ ] make new-service NAME=x creates a service that deploys to sandbox and shows up on its dashboard with traces

Human review: Platform lead

What was built and what changed from the plan:

- Templates from stage B extended: OpenTelemetry (Micrometer bridge for Kotlin,
  `libs/go/telemetry` for Go), management port for health and metrics, Vault database
  credentials, Flyway with the outbox table, `deploy/values.yaml` for the base chart.
- New `libs/service-kit-data`: `JdbcClient`, Flyway, transactional `Outbox` (refuses to write
  outside a transaction) and the `LocalPostgres` test fixture (real PostgreSQL, no Docker).
- Base chart: configurable probes and metrics path, Vault-rendered `db.username`/`db.password`,
  optional Debezium outbox connector (Strimzi).
- `make new-service`: tested by `scripts/test-new-service.sh`, which generates a Go and a Kotlin
  service in a scratch copy and runs their tests (passes here; runs in CI).
- Observability add-ons (kube-prometheus-stack, Loki, Tempo, OpenTelemetry Collector) and a
  standard "FacePal service" Grafana dashboard, also used by the local stack.
- Changed from the plan: B and H overlap, so the template work started in B and finished here.
- Not verified: "deploys to sandbox and shows up on its dashboard with traces" needs the
  sandbox cluster; part of the human review. Decisions in ADR-0013.
