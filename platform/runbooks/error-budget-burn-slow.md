# Runbook: FacePalErrorBudgetBurnSlow

| | |
|---|---|
| Alert | `FacePalErrorBudgetBurnSlow` |
| Severity | ticket |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

More than 0.06% of a service's requests answered 5xx over both six hours and one hour: six times the rate a 99.99% month allows.

## What it means

A steady trickle of failures: one route that always fails, a dependency timing out under load, retries that run out, or a slow leak (memory, connections).

## Who is affected

A few customers in every thousand see a failed payment or a retry. Nobody is woken; the owning team fixes it in working hours.

## Check first

1. Grafana *FacePal service* for the `service`: which route and status code carry the errors.
2. Loki at level ERROR for that route; group by error message.
3. Compare with the same hours yesterday: new since a release, or always there?
4. Check database connection pools (`hikaricp_connections_pending`) and memory for a slow leak.

## Fix

1. Open a ticket for the owning team with the route, the error and one trace ID (never a payment's customer data).
2. If one route fails always, fix it in code with a test first; a release follows the usual change process.
3. If a dependency times out, check its own alerts and capacity.

## Escalate

Escalate to the platform lead if the budget for the month falls below half. Raise it at the weekly operations review.

## Afterwards

Close the ticket with the cause. If the alert fired for a known, accepted cause, change the code, not the threshold.
