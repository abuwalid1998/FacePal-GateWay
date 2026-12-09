# Stage D: Local development stack

Status: Not started

Goal: The whole system runs on one laptop with simulators

Depends on: B

Build: Docker Compose (or kind) with YugabyteDB, Redis, Kafka, schema registry, Vault in dev mode, SoftHSM, an OpenTelemetry collector and Grafana; seed data with synthetic banks, merchants and customers

Tasks:

- [ ] D.1 docker-compose stack under platform/local
- [ ] D.2 Health checks for every service
- [ ] D.3 Seed job loading synthetic data from sim/seed
- [ ] D.4 make dev and make dev-check

Agent prompt:

```text
Read CLAUDE.md and docs/stages/D.md. Create a docker-compose stack under platform/local with the services listed, health checks, and a seed job that loads synthetic data from sim/seed/. Add make dev and make dev-check. No real data and no real keys; SoftHSM only.
```

Done when:

- [ ] make dev brings everything up and make dev- check reports all green

Human review: Platform lead

What was built and what changed from the plan:

_Filled in when the stage is done._
