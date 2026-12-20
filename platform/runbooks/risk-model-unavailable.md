# Runbook: FacePalRiskModelUnavailable

| | |
|---|---|
| Alert | `FacePalRiskModelUnavailable` |
| Severity | ticket |
| Owner | ml-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

More than 5% of risk decisions in a cell were made without the model for 15 minutes.

## What it means

The engine cannot reach the model server or gets answers it cannot use: predictor pods down, the workload proxy refusing the engine (callers file, SVIDs), an incompatible feature set after a model change, or the `ml` network policy.

## Who is affected

Payments are still decided, by rules alone. Fraud the model would have caught can pass; the Fraud centre may see more alerts later.

## Check first

1. `kubectl -n ml get pods` and the predictor's readiness.
2. Risk engine logs: `unreachable` or `feature_set` in the model client's messages.
3. The workload proxy's logs in front of the model: refused callers mean an SVID or callers-file problem (ADR-0052, ADR-0054).
4. Was [models.yaml](../risk-models/models.yaml) changed in the window?

## Fix

1. A model change caused it: revert the change in Git.
2. Predictor pods down: follow [deployment-unavailable.md](deployment-unavailable.md) for the `ml` namespace.
3. Identity refused: check the SPIRE entries for risk-engine and risk-model; never widen the callers file to get green.

## Escalate

Tell the fraud lead when it lasts over an hour, so the Fraud centre watches rule-only decisions. Escalate to the security lead for identity failures.

## Afterwards

Record the minutes of rule-only decisions. The fraud lead reviews payments decided without the model in that window.
