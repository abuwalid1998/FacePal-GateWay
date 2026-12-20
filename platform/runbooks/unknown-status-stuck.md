# Runbook: FacePalUnknownStatusStuck

| | |
|---|---|
| Alert | `FacePalUnknownStatusStuck` |
| Severity | page |
| Owner | head-of-payments-operations |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

In a cell, the oldest payment in UNKNOWN has had no iBURAQ status for over five minutes (the target is 60 s for 99% of payments).

## What it means

The engine sent the payment and never learned the outcome: pacs.002 lost, pacs.028 inquiries failing (connector or bank down), or iBURAQ itself not answering.

## Who is affected

The customer and merchant see a pending payment. Money may have moved; the engine must not guess. Until it resolves, the payment is neither Approved nor declined.

## Check first

1. Check `FacePalIburaqDown` and `FacePalConnectorDown`: is one bank's link down?
2. The dashboard's Exceptions page lists the payment once its inquiries run out; the Integrations page shows `UNKNOWN_STATUS` for the bank.
3. Engine logs for the payment ID: when each pacs.028 was sent and what came back (no account fields are logged).

## Fix

1. A link is down: fix the link first (its runbook); the engine's inquiries resume on their own.
2. A single payment stuck after the link is back: a bank operator runs a manual inquiry from the dashboard (maker-checker, ADR-0047).
3. Never mark a payment credited or rejected by hand in the database; reconciliation settles what inquiries cannot.

## Escalate

Tell the pilot bank's operations desk when more than ten payments are unknown or one passes 30 minutes. Open an incident when a link is down.

## Afterwards

Check the next day's reconciliation run for every payment that was unknown in the window.
