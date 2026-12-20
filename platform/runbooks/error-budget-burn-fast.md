# Runbook: FacePalErrorBudgetBurnFast

| | |
|---|---|
| Alert | `FacePalErrorBudgetBurnFast` |
| Severity | page |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

More than 0.144% of a service's requests answered 5xx over both the last hour and the last five minutes: 14.4 times the rate a 99.99% month allows.

## What it means

A service is failing requests now. Most often: a bad release (check the last Argo CD sync), a dependency down (database, Vault, the risk engine, a bank connector), or a cell out of capacity.

## Who is affected

If the service is on the payment path (payment-request, transaction-engine, trust-engine, risk-engine, gateway-api), customers see payments fail at the till or online and merchants see declines. The `service` label says which.

## Check first

1. Open the Grafana dashboard *FacePal service* for the `service` and `namespace` in the alert: which routes and status codes fail, since when.
2. Check the last Argo CD sync of that service and cell. A sync in the last hour is the first suspect.
3. In Loki, filter the service's logs at level ERROR for the same window; follow one trace ID into Tempo to see which hop fails.
4. `kubectl -n <namespace> get pods` and `kubectl -n <namespace> describe pod` for restarts, OOM kills or failed readiness.
5. Check the alerts that fire with it: `FacePalDeploymentUnavailable`, `FacePalConnectorDown`, `FacePalRiskDecisionSlow`.

## Fix

1. A release in the window: roll back in Argo CD to the previous revision (the rollback plan, [rollback.md](../../docs/runbooks/rollback.md)).
2. A dependency down: follow that dependency's runbook ([index](README.md)).
3. One cell only, and the others healthy: move new payments off the cell at the cell router (drain it) while you fix it.
4. Capacity: scale the deployment up through Git, then see [cell-capacity-high.md](cell-capacity-high.md).

## Escalate

Page the platform lead if the rate has not fallen within 15 minutes. Open an incident ([incident.md](../../docs/runbooks/incident.md)) when payments fail for more than 5 minutes; the head of payments operations tells the pilot bank.

## Afterwards

Record the cause, the minutes of budget spent and the fix in the incident record. If a release caused it, add the missing test before the release goes out again.
