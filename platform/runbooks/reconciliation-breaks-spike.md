# Runbook: FacePalReconciliationBreaksSpike

| | |
|---|---|
| Alert | `FacePalReconciliationBreaksSpike` |
| Severity | ticket |
| Owner | finance-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

More than 20 reconciliation breaks were raised in a cell in the last hour.

## What it means

Many payments disagree between FacePal, iBURAQ and the bank: a file for the wrong day, a bank or iBURAQ incident, or an engine bug writing the wrong outcome.

## Who is affected

Breaks become exceptions for bank operators; merchants' final statuses wait.

## Check first

1. The dashboard's reconciliation breaks page by kind (ADR-0034): missing at iBURAQ, missing at the bank, amount, status.
2. One bank or every bank? One file or many?
3. Were there unknown-status or link incidents that day?

## Fix

1. A wrong file: ask the bank for the right one; the run is repeated.
2. An incident that day: breaks are expected; bank operators work them from the Exceptions page.
3. An engine bug: stop and call the code owner before anyone resolves breaks in bulk.

## Escalate

Call the finance lead if any break is an amount difference or if the count keeps growing.

## Afterwards

Every break is closed with a reason. Review the kinds at the weekly operations review.
