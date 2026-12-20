# Runbook: FacePalRiskDecisionSlow

| | |
|---|---|
| Alert | `FacePalRiskDecisionSlow` |
| Severity | page |
| Owner | ml-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

The risk engine's p95 decision time is over 100 ms for ten minutes in a cell.

## What it means

The model server is slow or unreachable (the engine waits, then decides with rules), features are slow to read, a new model is heavier, or the risk engine's database is slow.

## Who is affected

Every payment waits longer for its risk decision, so approvals slow down for customers; past the engine's timeout payments are decided by rules only.

## Check first

1. Check `FacePalRiskModelUnavailable` and the model server's pods in the `ml` namespace (`kubectl -n ml get pods`).
2. Tempo: a slow assessment trace shows whether the time is the model call, features or the database.
3. Check [models.yaml](../risk-models/models.yaml) and Argo CD: was a model or a canary changed in the window?
4. Check the risk engine's CPU and database pool panels.

## Fix

1. A new model or canary is slow: set the canary share back to 0 in [models.yaml](../risk-models/models.yaml) through Git (ADR-0054); the live model takes all traffic within a minute.
2. The model server is overloaded: scale the predictor through Git.
3. The database is slow: see the database panels and the platform lead.

## Escalate

Page the ML lead's backup and the platform lead if p95 passes 300 ms. Tell the fraud lead if decisions fall back to rules for more than an hour.

## Afterwards

Record the model version and the cause. Add the latency check to the model's promotion checklist if a new model caused it.
