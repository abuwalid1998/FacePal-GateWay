# Runbook: FacePalDatabaseNodeDown

| | |
|---|---|
| Alert | `FacePalDatabaseNodeDown` |
| Severity | page |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A YugabyteDB tablet server or master has not been ready for 5 minutes.

## What it means

One of the three copies is gone: a node was lost, its volume is full or detached, or the process cannot reach the others. The other two copies elect new leaders by themselves and keep accepting writes. A second loss stops every write.

## Who is affected

Nobody yet. Payments may be slower for a few seconds while leaders move. If a second node goes, every payment stops.

## Check first

1. `kubectl -n data get pods -o wide` for which pod, on which node and in which zone or site.
2. `kubectl -n data describe pod <pod>` for the reason: not scheduled, volume not attached, or failing its health check.
3. FacePalVolumeFilling for the same namespace.
4. On the master's page, that no tablet is under-replicated beyond the lost node.

## Fix

1. A lost node: let the cluster replace it; the pod starts on the new one and copies its tablets back.
2. A whole site lost: follow [site-failover.md](../../docs/runbooks/site-failover.md). Do not promote or force anything by hand.
3. Until all three copies are back, start no other maintenance, upgrade or chaos experiment on the database.

## Escalate

Call the platform lead at once if a second node is not ready. Below two copies, open an incident ([incident.md](../../docs/runbooks/incident.md)) and tell the banks: payments have stopped.

## Afterwards

Record how long the tablets took to copy back. If the volume was the cause, change its size in Git.
