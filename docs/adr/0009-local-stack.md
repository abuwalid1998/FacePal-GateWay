# ADR-0009: Local stack on Docker Compose

- Status: proposed (platform lead)
- Date: 2026-12-09
- Stage: D

## Context
Stage D allows Docker Compose or kind. Engineers and agents need the whole system on one
laptop, and CI needs the same stack for end-to-end tests.

## Options
1. Docker Compose: starts in about a minute, no cluster knowledge needed, health checks built in.
2. kind with the real Helm charts: closer to production, but slower and heavier on laptops.

## Decision
Docker Compose under `platform/local/` for daily work. The Helm chart and Kyverno policies are
tested separately (stages E and F); a kind profile can be added later if drift shows up.

Supporting choices:
- Kafka in KRaft mode (`apache/kafka`), no ZooKeeper; topics created from the event families.
- Confluent Schema Registry (community licence) with `backward` compatibility, matching the
  rule in contracts/events.
- Vault in dev mode and SoftHSM 2. All dev credentials (Vault token, Grafana password,
  SoftHSM PINs) are generated at start-up by the `dev-secrets` job into a Docker volume, so no
  credential is ever in Git, even a throwaway one.
- One YugabyteDB database per service; each service owns its schema through Flyway.
- Seed data lives in `tenants/` (banks, shared with the cell router) and `sim/seed/data/`;
  `sim/seed` refuses data that is not obviously synthetic.

## Consequences
The local stack does not exercise Kubernetes networking, SPIRE or Kyverno. Those are covered by
the sandbox environment and the policy tests.
