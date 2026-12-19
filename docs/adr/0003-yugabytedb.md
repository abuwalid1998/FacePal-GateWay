# ADR-0003: YugabyteDB as the transactional database

- Status: accepted (product choice to be confirmed by the week-6 latency test)
- Date: 2026-12-09
- Deciders: solution architect, platform lead
- Stage: A

## Context
Payment data needs zero data loss across two sites and a tie-breaker (RPO 0), horizontal growth
by cell, and PostgreSQL compatibility for common tooling (Flyway, JDBC, Debezium).
docs/design/techstack.md recommends YugabyteDB with CockroachDB as the alternative, decided
after a latency test between the three locations.

## Options considered
1. YugabyteDB (YSQL, PostgreSQL-compatible, Apache 2.0).
2. CockroachDB (PostgreSQL wire-compatible; licence change in 2024 affects self-hosting costs).
3. PostgreSQL with synchronous replicas: simpler, but no native multi-site consensus.

## Decision
YugabyteDB. Services use only PostgreSQL-compatible SQL through Flyway migrations and JDBC so a
switch to CockroachDB or PostgreSQL stays possible. Locally and in unit tests, services use
in-memory adapters behind repository interfaces; integration tests run against YugabyteDB.

## Consequences
Avoid PostgreSQL features YugabyteDB lacks or makes slow (for example, sequences as hot spots:
use random, prefixed IDs). The week-6 latency test may reverse this decision; record it as a new
ADR.

## Latency test, local half (stage W, 2026-12-19)
Locally (ADR-0051, As built; `docs/evidence/W/db-drills-local/latency.tsv`), gateway work waits
for about 40 database round trips one after another, so each millisecond between the services
and the quorum of their tablets adds about 40 ms. Up to about 2 ms the 300 ms p95 target holds;
at 5 ms it does not. The decision stands. The staging test between the three real locations
decides it: if the nearest second copy is more than about 2 ms away, either cut the round trips
in series (batch the engine's writes per step) or record a new ADR.
