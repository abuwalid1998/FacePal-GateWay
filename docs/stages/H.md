# Stage H: Service template and observability

Status: Not started

Goal: Every new service starts complete: logs, traces, metrics, health, security, outbox

Depends on: D, E

Build: Kotlin Spring Boot template and Go template with OpenTelemetry, structured logs that mask sensitive fields, health and readiness checks, Vault database credentials, transactional outbox with Debezium, Flyway migrations, Helm values file; Prometheus, Loki, Tempo and Grafana installed; a standard service dashboard

Tasks:

- [ ] H.1 templates/kotlin-service
- [ ] H.2 templates/go-service
- [ ] H.3 platform/logging/mask.yaml and masking in both templates
- [ ] H.4 make new-service
- [ ] H.5 Observability stack and standard Grafana dashboard

Agent prompt:

```text
Read CLAUDE.md. Create templates/kotlin-service and templates/go-service with the features in docs/stages/H.md and a make new-service target. Logs must mask fields named in platform/logging/mask.yaml. Install the observability stack through Argo CD and add a Grafana dashboard template.
```

Done when:

- [ ] make new-service NAME=x creates a service that deploys to sandbox and shows up on its dashboard with traces

Human review: Platform lead

What was built and what changed from the plan:

_Filled in when the stage is done._
