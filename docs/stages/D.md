# Stage D: Local development stack

Status: Built, awaiting human review

Goal: The whole system runs on one laptop with simulators

Depends on: B

Build: Docker Compose (or kind) with YugabyteDB, Redis, Kafka, schema registry, Vault in dev mode, SoftHSM, an OpenTelemetry collector and Grafana; seed data with synthetic banks, merchants and customers

Tasks:

- [x] D.1 docker-compose stack under platform/local
- [x] D.2 Health checks for every service
- [x] D.3 Seed job loading synthetic data from sim/seed
- [x] D.4 make dev and make dev-check

Agent prompt:

```text
Read CLAUDE.md and docs/stages/D.md. Create a docker-compose stack under platform/local with the services listed, health checks, and a seed job that loads synthetic data from sim/seed/. Add make dev and make dev-check. No real data and no real keys; SoftHSM only.
```

Done when:

- [ ] make dev brings everything up and make dev- check reports all green

Human review: Platform lead

What was built and what changed from the plan:

- `platform/local/docker-compose.yml`: YugabyteDB, Redis, Kafka (KRaft), Schema Registry,
  Vault (dev), SoftHSM, OpenTelemetry Collector, Prometheus, Tempo, Grafana, plus one-shot jobs
  `dev-secrets`, `ysql-init`, `kafka-topics` and `seed`. Prometheus and Tempo were added so
  Grafana has something to show (stage H reuses them).
- Dev credentials are generated at start-up, never committed (ADR-0009).
- Seed data: `tenants/*.yaml` (three sandbox banks across two cells) and
  `sim/seed/data/{merchants,customers}.yaml`. `sim/seed` validates it (IBAN checksums, money as
  decimal strings, placeholder names only, a customer with no funds and one with a low limit)
  and loads it: Avro schemas into the registry, data into each simulator in `SEED_TARGETS`.
- `make dev` starts the stack, seeds it and runs `make dev-check`.
- Not yet verified end to end: the build container has no Docker daemon. `docker compose config`
  passes and the seed tests pass; the first `make dev` on a laptop is part of the human review.
