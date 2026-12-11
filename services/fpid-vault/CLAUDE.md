# services/fpid-vault

The FPID vault (design 4.9, ADR-0015): `createEnrolment`, `revokeDevice`, `switchOffFacePal`
from `contracts/openapi/payment-v1.yaml`, plus in-cell `GET /internal/v1/devices/by-key/{keyId}`
for the trust engine and `GET /internal/v1/tenants/{id}` (tenant service, from `tenants/`).

- Customer and account references are encrypted with Vault Transit (derived key, context
  `<tenant>/<fpid>`) before they reach SQL. Never add a plaintext reference column; the dump
  test in `FieldEncryptionTest` fails if any reference is readable in a `pg_dump`.
- "One FPID per customer" uses a Transit HMAC, never the plaintext.
- Device key ID = RFC 7638 thumbprint. Public keys only; a `d` member is refused.
- Enrolment face scans are judged by the trust engine (`/internal/v1/evidence-checks`).
- Enrolment attestation (`crypto/`, ADR-0020): Android key attestation bound to a Play Integrity
  verdict, iOS App Attest bound to the key thumbprint. Sandbox attestations need a synthetic bank
  and `attestation.allow-sandbox` (off in sites). The stored key storage is what the attestation
  proved. `GET /internal/v1/devices/by-key/{keyId}/public` serves the router: no references.
- Cards (stage T, ADR-0025): `linkCard` and `unlinkCard` (`cards/`). The token service
  tokenises the issuer's push-provisioning payload; the card becomes a `network_token` account
  whose reference is its `card_ref`. Enrolment refuses `network_token` accounts and any `ctr_`
  reference; adding a device keeps the FPID's cards. Unlink and switch-off queue the token
  service deletion in `card_deletions` in the same transaction, drained at once and retried.
- No face images or templates, no card numbers, no references in events or logs.

Commands: `./gradlew :services:fpid-vault:test` (PostgreSQL and a dev Vault; set `VAULT_BIN`
if `vault` is not on PATH). Red zone: field encryption (`libs/crypto-kit` FieldCipher) and the device lookup; changes
need the security lead and the data protection officer (`.github/CODEOWNERS`).
