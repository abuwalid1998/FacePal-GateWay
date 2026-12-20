# Runbook: FacePalApprovalRejectionsHigh

| | |
|---|---|
| Alert | `FacePalApprovalRejectionsHigh` |
| Severity | ticket |
| Owner | security-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

More than 10% of approval verifications in a cell failed for 15 minutes, with at least one verification every ten seconds.

## What it means

Approvals from phones fail their checks: a broken SDK release, a signing key or attestation root that changed, clock skew, or someone sending forged approvals.

## Who is affected

Customers cannot approve payments with their face; the till shows a failure. If it is an attack, nothing is paid, but it must be stopped and reported.

## Check first

1. The trust engine's counter by `code`: which check fails (malformed, signature, attestation, replay, expiry).
2. One app version or platform? Compare with the SDK rollout cohort (the SDK settings).
3. One merchant or terminal? That points to an attack or a broken till.
4. Check the server clocks and the attestation roots' expiry.

## Fix

1. A bad SDK release: roll the cohort back in the signed SDK settings (ADR-0020, [SdkSettings.kt](../../services/payment-request/src/main/kotlin/example/facepal/paymentrequest/settings/SdkSettings.kt)).
2. An expired or rotated root or key: the security lead follows the key procedures; never turn a check off.
3. An attack from one merchant or device set: block it from the dashboard and open a security incident.

## Escalate

Call the security lead at once if the code is a signature or replay failure from a pattern that looks deliberate. Open an incident ([incident.md](../../docs/runbooks/incident.md)).

## Afterwards

Record the code and the cause. If it was an attack, it goes to the PMA under the incident notification rule (PMA-12).
