# Runbook: FacePalReconciliationRunFailed

| | |
|---|---|
| Alert | `FacePalReconciliationRunFailed` |
| Severity | ticket |
| Owner | finance-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A reconciliation run in a cell failed in the last hour.

## What it means

The run could not finish: the iBURAQ file or the bank's records did not arrive or did not parse (ADR-0035), the database is unavailable, or a bug.

## Who is affected

Payments stay unreconciled; `payment.final` is not sent to merchants and fees are not billed until a run completes. The dashboard's reconciliation page shows the failed run.

## Check first

1. The dashboard's reconciliation page: which run, which bank, which step.
2. The reconciliation service's logs for the run ID.
3. Did the connector forward the files (ADR-0035)? Ask the bank if a file is missing.

## Fix

1. A missing or late file: the bank resends it through the connector; the run is started again.
2. A file that does not parse: keep the file, open a ticket with the bank and the code owner; never edit a bank file by hand.
3. A bug: fix with a test first; run again once released.

## Escalate

Escalate to the finance lead if no run completes by the end of the business day; merchants' settlement reports depend on it.

## Afterwards

Check that the rerun matched every payment of the day.
