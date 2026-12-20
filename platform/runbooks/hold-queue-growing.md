# Runbook: FacePalHoldQueueGrowing

| | |
|---|---|
| Alert | `FacePalHoldQueueGrowing` |
| Severity | ticket |
| Owner | fraud-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

More than 50 payments in a cell have been held for risk review for 15 minutes.

## What it means

Reviewers are not keeping up: a rule or threshold holds too much, a fraud wave, or the bank's reviewers are off shift.

## Who is affected

Customers and merchants wait for held payments; held payments expire if nobody decides.

## Check first

1. The Fraud centre: which rules and bands hold the payments, and since when.
2. Was a rule, a threshold or a model changed in the window ([models.yaml](../risk-models/models.yaml), the Fraud centre's rule changes in the audit log)?
3. Is it one merchant or one device pattern (a wave), or everywhere (a threshold)?

## Fix

1. A threshold or rule change caused it: revert it through the usual maker-checker change.
2. A real wave: the fraud lead calls in more reviewers at the bank and may block the merchant or devices.
3. Never release held payments in bulk without review.

## Escalate

Escalate to the fraud lead's backup when the queue passes 200 or payments start to expire.

## Afterwards

Record the rule or wave. The fraud lead reviews the threshold at the weekly risk review.
