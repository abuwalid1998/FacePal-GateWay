# Runbook: FacePalWorkloadIdentityDown

| | |
|---|---|
| Alert | `FacePalWorkloadIdentityDown` |
| Severity | page |
| Owner | security-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

The SPIRE server, or an agent on some node, has not been ready for 10 minutes.

## What it means

Services prove who they are to each other with certificates that last one hour and are renewed at half time. Without the server or a node's agent, renewal stops. When a certificate ends, the service is refused by the others.

## Who is affected

Nobody for about 30 minutes. After that, payments on the affected nodes fail, and new pods do not start.

## Check first

1. `kubectl -n spire-server get pods` and `kubectl get daemonset -A | grep spire` for what is down and where.
2. The server's log: its database or its signing key cannot be read.
3. The agent's log on one affected node: it cannot reach the server, or the node was not accepted.

## Fix

1. Restore the server first. Agents reconnect and renew by themselves.
2. For one node: drain it in the usual way, so its pods move to a node whose agent works.
3. Never switch workload identity off or let services accept each other without it.

## Escalate

Call the security lead and the platform lead if the server is not back within 20 minutes of the alert.

## Afterwards

Record how close the certificates came to their end. If the server's volume was the cause, restore it from backup in the next drill.
