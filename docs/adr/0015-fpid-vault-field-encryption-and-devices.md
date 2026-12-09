# ADR-0015: FPID vault field encryption, device key IDs and enrolment checks

- Status: proposed (security lead and data protection officer: red zone)
- Date: 2026-12-09
- Deciders: security lead, data protection officer, solution architect
- Stage: K

## Context
Design 4.9 says FPID references are "encrypted field by field through Vault Transit backed by
the HSM; a database dump must show no readable account reference", that revoking a device makes
its next approval fail within 1 s, and that switching FacePal off deletes the FPID's references.
It does not say how ciphertexts are tied to a row, how the vault finds "this customer already
has an FPID" without a readable customer reference, how a device key is named, who judges the
enrolment face scan, or which attestations are trusted before stage P.

## Options considered
1. Encryption: (a) one Transit key, no context; (b) a derived Transit key with a context per
   row; (c) a data key per tenant wrapped by Transit (envelope encryption in the service).
2. Lookup of an existing customer: (a) decrypt every row of the bank; (b) a keyed hash (Transit
   HMAC) stored beside the ciphertext; (c) no lookup, the bank always sends the FPID.
3. Device key ID: (a) a random ID chosen by the vault; (b) the key's RFC 7638 thumbprint.
4. Enrolment face scan: (a) thresholds checked again in the vault; (b) the trust engine's
   evidence check, the same code that judges approvals.
5. Attestation before stage P: (a) accept platform tokens unverified; (b) accept only sandbox
   stubs, for sandbox banks, and refuse platform tokens until they can be verified.

## Decision
1b. Key `transit/keys/fpid-vault` is derived (`derived=true`, not exportable, no plaintext
   backup); every ciphertext is encrypted with context `<tenant>/<fpid>`. A ciphertext copied
   into another customer's row does not decrypt (tested). The service holds no key material.
2b. `customer_ref_hmac = HMAC(fpid-vault, "customer" NUL tenant NUL customer_ref)` with a
   partial unique index per bank. Transit ignores context for HMAC, so the tenant is part of
   the input; the HMAC is pinned to key version 1 (`hmac-key-version`) so that rotating the key
   for new ciphertexts does not break lookups. Rotating the HMAC version needs a re-hash job.
3b. `key_id` is the thumbprint. The phone's JWS `kid` is computable on the phone, the vault
   needs no mapping, and a `kid` sent with the key must equal it.
4b. `POST /internal/v1/evidence-checks` on the trust engine with the bank's thresholds; the
   vault stores no scores.
5b. `sandbox` attestation only for `synthetic: true` banks, and the token must be
   `sandbox.<thumbprint>`; `software_sandbox` key storage likewise. Play Integrity and App
   Attest answer `ATTESTATION_UNSUPPORTED` until stage P verifies them.

Also decided:
- The trust engine's device lookup (`GET /internal/v1/devices/by-key/{keyId}`) returns the
  FPID's account references decrypted, so it can check `source_account_ref`. The endpoint is not
  in any routed contract and the network policy admits only the trust engine and the edge, so
  plaintext references stay inside the cell. A revoked device, or one of a switched-off FPID,
  gets no references and status REVOKED. The lookup is not cached: revocation is visible on
  the next approval (tested under 1 s).
- Switch-off keeps the FPID row with no customer reference and no hash, deletes account rows,
  revokes devices with reason `switch_off`, withdraws consent and emits `FPID_SWITCHED_OFF`.
  The customer can enrol again and gets a new FPID. Network tokens are revoked at the token
  service from stage T.
- FPIDs are 128 random bits in the contract's `fp_` + 26 base32 form (not ULIDs: no time).
- Account references that look like card numbers (13 to 19 digits passing Luhn) are refused
  with `CARD_NUMBER_REFUSED`; the attestation token is stored only as a SHA-256 digest.
- Events go to a new family, `facepal.device.v1` (`contracts/events/device.avsc`):
  `DEVICE_ENROLLED`, `DEVICE_REVOKED`, `FPID_SWITCHED_OFF`. IDs only, never references.
- A refused enrolment is not remembered under its Idempotency-Key: the bank may retry after
  fixing the cause. Successful enrolments and revocations are remembered.

## Consequences
- Every read of references costs a Vault call; the trust engine's lookup decrypts up to ten
  references per approval. Batch decrypt can replace single calls if latency needs it.
- Vault Transit is on the enrolment and approval path; its availability is the vault's.
- The derived key cannot be exported, so a restore needs the same Vault (HSM-backed in sites).
- Tests start a real `vault server -dev`; CI installs the pinned Vault binary and requires it.

## Follow-ups
- Stage P: verify Play Integrity and App Attest; then refuse sandbox attestations in
  production configuration entirely.
- Stage T: revoke network tokens on switch-off.
- A re-hash job if the HMAC key version is ever rotated.
