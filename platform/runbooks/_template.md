# Runbook: AlertName

| | |
|---|---|
| Alert | `AlertName` |
| Severity | page or ticket |
| Owner | the role that owns the fix |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

One sentence on when the alert fires, in plain words, with the threshold and the window.

## What it means

What is broken or at risk, and the most likely causes, most likely first.

## Who is affected

Customers, merchants, banks or staff, and what each of them sees.

## Check first

Numbered steps for the first ten minutes. Read-only checks: dashboards, Grafana, Loki by trace
ID, `kubectl get` and `kubectl describe`. Never print a secret, a token, a signature, an account
reference or customer data while checking.

## Fix

Numbered steps, safest first. Every change goes through Git and Argo CD unless the step says it
is an emergency action, and then it is written into the incident record.

## Escalate

Who to call when the fix does not work or the impact grows, and when to open an incident (the
incident runbook) and tell the bank.

## Afterwards

What to record, what to check the next day, and which test or alert to improve.
