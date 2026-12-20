# Runbook: FacePalDeploymentUnavailable

| | |
|---|---|
| Alert | `FacePalDeploymentUnavailable` |
| Severity | page |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A deployment in a FacePal namespace has no available replica for two minutes while it should have at least one.

## What it means

Every pod of a service is down or not ready: a crash loop after a release, a missing secret or certificate (Vault, SPIRE), a failed readiness check on a dependency, or nodes lost.

## Who is affected

Whatever the service does stops. In a cell that means payments for the cell's banks; in `edge` every request; in `pci` card payments.

## Check first

1. `kubectl -n <namespace> get deploy <deployment>` and `kubectl -n <namespace> get pods -l app.kubernetes.io/name=<deployment>`.
2. `kubectl -n <namespace> describe pod <pod>` for events: image pull, scheduling, readiness, OOM.
3. `kubectl -n <namespace> logs <pod> --previous` for the last crash; look for the first error, not the last.
4. Check the spiffe-helper container: a pod without its SVID cannot serve mutual TLS (ADR-0052).
5. Check Argo CD: was the deployment synced in the last hour?

## Fix

1. A bad release: roll back in Argo CD ([rollback.md](../../docs/runbooks/rollback.md)).
2. Scheduling: check node groups and quotas; add nodes through Terraform if a node group is full.
3. A secret or certificate missing: check the Vault agent and SPIRE entries; never copy a secret by hand.
4. A whole cell or site down: follow [site-failover.md](../../docs/runbooks/site-failover.md).

## Escalate

Page the platform lead after 10 minutes, the security lead if Vault, SPIRE or a certificate is the cause. Open an incident when a payment-path service is down.

## Afterwards

Record what stopped the pods. Add a readiness check or a pre-sync test that would have caught it.
