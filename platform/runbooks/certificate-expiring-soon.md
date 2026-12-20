# Runbook: FacePalCertificateExpiringSoon

| | |
|---|---|
| Alert | `FacePalCertificateExpiringSoon` |
| Severity | ticket |
| Owner | security-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A certificate managed by cert-manager expires in less than 14 days, for an hour.

## What it means

cert-manager has not renewed it (it renews 30 days before expiry): the issuer is unreachable, a DNS or HTTP challenge fails, or the issuer's own credentials expired.

## Who is affected

Nobody yet. On expiry, clients refuse the endpoint: phones, terminals, banks' connectors or the dashboard, depending on the certificate.

## Check first

1. `kubectl -n <namespace> describe certificate <name>` and the matching CertificateRequest and Order for the failure reason.
2. cert-manager's logs in its namespace.
3. Which hostnames the certificate covers, and who uses them.

## Fix

1. Fix the cause (issuer, DNS, challenge) and let cert-manager renew; check the new expiry.
2. Never copy a private key by hand between clusters or into Git.

## Escalate

Call the security lead if under 7 days remain. Tell the pilot bank in advance if its connector pins the certificate.

## Afterwards

Record the cause; add a check for the issuer's own expiry if that was it.
