# Runbook: FacePalConnectorDown

| | |
|---|---|
| Alert | `FacePalConnectorDown` |
| Severity | page |
| Owner | head-of-payments-operations |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A bank's connector has missed every heartbeat for a minute, for two minutes (ADR-0029, `NO_HEARTBEAT`).

## What it means

FacePal cannot reach the connector in the bank: the bank's network or private link, the connector host, its certificate, or the bank's maintenance.

## Who is affected

Every payment from that bank's customers fails or waits; the bank's dashboard shows the connector Down on the Integrations page.

## Check first

1. The dashboard's Integrations page names the bank and shows the last successful heartbeat.
2. Is a maintenance window set for the bank (the Integrations page shows it)? Then this is expected.
3. From the cell, the engine's logs for the connector health check: timeout, TLS failure, or refused.
4. Check the private link's status with the network provider.

## Fix

1. Call the bank's operations desk: the connector is theirs to restart (stage O installer).
2. A certificate expired: see [certificate-expiring-soon.md](certificate-expiring-soon.md); the bank renews its side.
3. A private link down: the network provider's escalation path (go-live checklist).

## Escalate

The head of payments operations tells the bank's incident desk at once. Open an incident after 5 minutes; a status notice (platform/status/notices.yaml) shows the bank's customers' payments as unavailable.

## Afterwards

Ask the bank for its cause. Record the minutes of outage for the bank's service report.
