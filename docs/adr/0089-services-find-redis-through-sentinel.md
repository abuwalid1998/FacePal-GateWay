# ADR-0089: Services find Redis through Sentinel

Date: 2026-12-22. Status: accepted. Stage W. Amends ADR-0085.

## Context

ADR-0085 gave Redis one address, a Service that selects the pod labelled as the master. The
operator (0.18.1) moves that label only while all three Redis pods are ready. When a zone is lost
its pod cannot start elsewhere, so the label would stay on the lost pod. Sentinel would choose a new
master, but no service would reach it, and the trust engine would refuse every approval.

## Options

1. Keep the Service and move the label ourselves.
2. The trust and risk engines ask Sentinel which Redis takes writes.

## Decision

Option 2. It needs only settings: `SPRING_DATA_REDIS_SENTINEL_MASTER` and `_NODES` in the two
services' values. The `redis` Service is gone. Sentinel's three pods are spread over the zones, so
two are left to choose. Local runs keep `REDIS_HOST`.

## Consequences

- `RedisFailoverTest` kills the master under a real Sentinel: a used nonce is still known and new
  approvals are accepted. It has not run on a cluster.
- Replication is asynchronous, so writes from the last moment before a loss can be missing. A
  nonce lost that way could be used again within its two minutes; the payment request's own state
  still allows one approval.
