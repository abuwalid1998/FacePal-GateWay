# Stage K: FPID vault, tenants and device registry

Status: Built, awaiting review

Goal: Customer records that hold references, never secrets

Depends on: F, H

Build: FPID records with field encryption through Vault Transit; device registry with public keys and attestation results; consent records; tenant service reading tenants/; enrolment and revocation APIs; deletion on switch-off

Tasks:

- [x] K.1 FPID records with Vault Transit field encryption
- [x] K.2 Device registry: public keys and attestation
- [x] K.3 Consent records
- [x] K.4 Tenant service reading tenants/
- [x] K.5 Enrolment and revocation APIs
- [x] K.6 Deletion on switch-off
- [x] K.7 Database-dump test for plaintext references

Agent prompt:

```text
Read docs/design/ section 4.9 and docs/stages/K.md. Build services/fpid-vault with the enrolment and device revocation endpoints from payment-v1. Encrypt reference fields with Vault Transit. Add a test that scans a database export for plaintext references and fails if any are found.
```

Done when:

- [x] A database dump shows no readable account references
- [x] revoking a device makes its next approval fail within 1 second (the trust engine's
  uncached lookup shows REVOKED at once; the full approval path is exercised in stage L)

Human review: Security lead, data protection officer

What was built and what changed from the plan:

- `services/fpid-vault`: enrolment (`createEnrolment`), device revocation (`revokeDevice`),
  switch-off (`switchOffFacePal`), the trust engine's device lookup and the tenant service.
  Tables: `fpids`, `accounts`, `devices`, `consents`, plus outbox and idempotency keys.
- K.1: customer and account references encrypted by Vault Transit with a derived key and
  context `<tenant>/<fpid>`; "one FPID per customer" through a Transit HMAC. A ciphertext moved
  to another row does not decrypt (tested).
- K.2: device key ID = RFC 7638 thumbprint; public P-256 keys only (on-curve check, `d`
  refused); attestation type and SHA-256 of the token stored. Sandbox attestations only for
  sandbox banks and bound to the key; Play Integrity and App Attest refused until stage P.
- K.3: consent with wording and app version per device; withdrawn on switch-off.
- K.4: tenant service reading `tenants/` (`suspended` and `synthetic` flags).
- K.5: enrolment checks in order: bank known and not suspended, iDplus verified, key valid,
  attestation, face scan scores (trust engine `/internal/v1/evidence-checks`), duplicates.
  Card-number-shaped references are refused. Events `facepal.device.v1` (new
  `contracts/events/device.avsc`).
- K.6: switch-off deletes account references and the customer reference, revokes every device,
  withdraws consent; a repeat answers 204 again; the customer can enrol afresh.
- K.7: `FieldEncryptionTest` enrols five customers, runs a real `pg_dump` and fails if any
  reference appears; every reference column holds `vault:v1:` output.
- Tests: 17, against real PostgreSQL and a real `vault server -dev` started with a generated
  token (CI installs the pinned Vault and requires it). Log masks gain `customer_ref`,
  `account_refs` and `reference`.
- Changed from the plan (ADR-0015): face scan thresholds are judged by the trust engine, not
  copied into the vault; FPIDs are 128 random bits rather than ULIDs; the device lookup returns
  decrypted account references in-cell only (network policy admits the trust engine and edge).
- Fixed on the way: the trust engine's network policy did not allow it to reach the FPID
  vault; the chart gains `vault.token` for services that call Transit.
- Open: platform attestation verification (P); network token revocation on switch-off (T);
  Compose service and the full approval-after-revocation path (L).
