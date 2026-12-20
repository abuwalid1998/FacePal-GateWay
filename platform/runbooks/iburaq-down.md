# Runbook: FacePalIburaqDown

| | |
|---|---|
| Alert | `FacePalIburaqDown` |
| Severity | page |
| Owner | head-of-payments-operations |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

For a bank, payments sent 10 s to 5 min ago still wait and no pacs.002 came from iBURAQ in the last 5 minutes, for two minutes (ADR-0029, `NO_PACS002`).

## What it means

iBURAQ is not answering for the bank: an iBURAQ outage, the bank's link to iBURAQ, or the connector not passing pacs.002 back.

## Who is affected

Payments stay pending, then UNKNOWN; customers and merchants see pending payments. Inquiries start automatically.

## Check first

1. The Integrations page: is it one bank or every bank? Every bank points at iBURAQ itself.
2. Check iBURAQ's own status channel (the go-live checklist names it).
3. The connector's logs at the bank (the bank's operators): are pacs.002 messages arriving?

## Fix

1. iBURAQ down: nothing to fix on FacePal's side; inquiries continue. Tell banks and merchants with a status notice (platform/status/notices.yaml) and a call.
2. One bank only: the bank checks its iBURAQ link and connector.
3. When answers return, watch `FacePalUnknownStatusStuck` clear.

## Escalate

Open an incident at once. The head of payments operations calls the bank and iBURAQ's operations desk.

## Afterwards

Check the next reconciliation run for every payment sent in the window.
