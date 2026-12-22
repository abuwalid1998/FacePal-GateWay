# services/fpid-vault

The FPID vault (design 4.9, ADR-0015): `createEnrolment`, `revokeDevice`, `switchOffFacePal`
from `contracts/openapi/payment-v1.yaml`, plus in-cell `GET /internal/v1/devices/by-key/{keyId}`
for the trust engine (with the customer's limits and any `refusal`) and `GET /internal/v1/tenants/{id}` (tenant service, from `tenants/`).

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
- Customers (stage U part 5c, ADR-0043): gateway-v1 `getCustomer`, `blockCustomer`,
  `unblockCustomer`, `changeCustomerLimits`, `forceReEnrolment` under `/internal/gateway/v1`
  (`customers/`, `api/CustomerController.kt`), through gateway-api only. A block (`blocks`) or a
  re-enrolment request makes the trust engine's device lookup answer `SUSPENDED` with
  `refusal` FACEPAL_BLOCKED or REENROLMENT_REQUIRED (devices enrolled before the request); the
  router's `/public` lookup is unchanged. Lifting a block and changing limits need a checker who
  is not the maker. Limits stay within the lower of the bank's `risk.limits` and the iBURAQ caps
  (`fpid-vault.iburaq.caps`; the bank's limits come live from the risk engine, its file while that
  is away, ADR-0079; 422 LIMIT_ABOVE_IBURAQ_CAP / LIMIT_ABOVE_BANK_LIMIT). The profile
  never decrypts a reference: payment methods are ID, type and label.
- A device's `last_used_at` is written by the trust engine's lookup, once an hour at most (CU-02).
- Reports (ADR-0050, `api/ReportsController.kt`): gateway-v1 `getReportData` for RP-12 only
  (enrolments per week: new FPIDs and their iDplus link, devices added to an FPID that had one,
  re-enrolments requested and answered), through gateway-api. Counts only; the vault keeps the
  latest re-enrolment request of an FPID, so only that one is counted.
- No face images or templates, no card numbers, no references in events or logs.

Commands: `./gradlew :services:fpid-vault:test` (PostgreSQL and a dev Vault; set `VAULT_BIN`
if `vault` is not on PATH). Red zone: field encryption (`libs/crypto-kit` FieldCipher) and the device lookup; changes
need the security lead and the data protection officer (`.github/CODEOWNERS`).
