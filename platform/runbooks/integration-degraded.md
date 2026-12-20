# Runbook: FacePalIntegrationDegraded

| | |
|---|---|
| Alert | `FacePalIntegrationDegraded` |
| Severity | ticket |
| Owner | head-of-payments-operations |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A bank's connector or iBURAQ link has been Degraded for 15 minutes: slow, rejecting more than 5%, heartbeats failing, or 3 or more payments unknown (ADR-0029).

## What it means

The link works but badly. The Integrations page gives the reason: `SLOW`, `HEARTBEAT_ERRORS`, `REJECT_RATE` or `UNKNOWN_STATUS`.

## Who is affected

Payments for that bank are slower or fail more often; the bank sees Degraded on its dashboard.

## Check first

1. The Integrations page for the reason and since when.
2. `REJECT_RATE`: which reject codes (a technical code points at iBURAQ or the bank, an account code at customers).
3. `UNKNOWN_STATUS`: see [unknown-status-stuck.md](unknown-status-stuck.md).
4. `SLOW` or `HEARTBEAT_ERRORS`: the bank's network or connector host.

## Fix

1. Tell the bank's operations desk with the reason and the numbers; the fix is usually theirs.
2. If reject codes are technical (AB05 and similar), the bank may retry from the Exceptions page.

## Escalate

Escalate to a page if it turns Down. Tell the bank's relationship manager if it lasts a working day.

## Afterwards

Record the reason for the bank's service report.
