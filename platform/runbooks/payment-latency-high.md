# Runbook: FacePalPaymentLatencyHigh

| | |
|---|---|
| Alert | `FacePalPaymentLatencyHigh` |
| Severity | page |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

The p95 time payment-request takes to answer an approval is over 300 ms for ten minutes in a cell.

## What it means

Gateway work per payment is slow: the trust engine, the risk engine, the FPID vault or the database is slow, the cell is near capacity, or a node is unhealthy.

## Who is affected

Customers wait longer at the till; tap to Approved slips past the 6 s median target. Merchants see slow checkouts.

## Check first

1. Tempo: open a slow approval trace from the window and see which hop takes the time.
2. Check `FacePalRiskDecisionSlow` (risk is the usual suspect) and the database latency panels.
3. Grafana: CPU throttling and garbage collection on payment-request, trust-engine and the vault.
4. Compare the cell's load with its tested peak (`facepal:payments_started:rate5m`).

## Fix

1. A slow dependency: follow its runbook.
2. CPU throttling: raise the requests and limits through Git, or scale out.
3. A cell near its peak: see [cell-capacity-high.md](cell-capacity-high.md).
4. A slow node: cordon it and let the pods move.

## Escalate

Page the platform lead if p95 stays over 300 ms for 30 minutes or passes 1 s. Open an incident if payments time out.

## Afterwards

Note the hop that was slow and add a panel or an alert for it if none fired.
