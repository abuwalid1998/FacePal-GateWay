# Stage J: Trust engine and payment request service

Status: Built, awaiting human review (red zone)

Goal: Signed requests out, verified approvals in

Depends on: G, H

Build: Payment request service: create request, ES256-signed link, nonce, 120-second expiry, QR and NFC payloads. Trust engine: verify ECDSA P-256 signatures against the device public key, nonce unused, not expired, every field matching, attestation result, liveness evidence within tenant thresholds; replay store in Redis; signing through PKCS#11 (SoftHSM locally)

Tasks:

- [x] J.1 Refusal tests, one per challenge field
- [x] J.2 Payment request service: create, ES256-signed link, nonce, 120-second expiry, QR and NFC payloads
- [x] J.3 Trust engine: signature, nonce, expiry, fields, attestation, liveness thresholds
- [x] J.4 Redis replay store
- [x] J.5 PKCS#11 signing (SoftHSM locally)
- [x] J.6 Property-based and fuzz tests on the parser

Agent prompt:

```text
Read contracts/challenge.schema.json and docs/design/ sections 4.8 and 4.6. Build services/payment-request and services/trust-engine. Use Nimbus JOSE and the PKCS#11 provider; never handle raw private keys. Write the refusal tests first, one per field in the challenge, then the code. Add property-based and fuzz tests.
```

Done when:

- [x] Tests prove that a changed amount, merchant, terminal or timestamp, a reused nonce or an expired request are all refused
- [x] fuzz tests on the parser pass

Human review: Security lead and a cryptography reviewer (red zone)

What was built and what changed from the plan:

- `libs/crypto-kit` (red zone): ES256 signing through PKCS#11 only. Keys are created inside
  the token as sensitive, non-extractable objects; tests run against a real SoftHSM token that
  the test task creates with generated PINs, and prove the key cannot be read out. A strict JWS
  reader: exactly `alg` ES256, `kid`, `typ`; canonical base64url; no `jwk`, `jku`, `x5c`, `crit`.
- `services/trust-engine` (red zone): the checks of design 4.8 in order, a Redis replay store
  (`SET NX`, 10 minutes), device keys from the FPID vault without caching (stage K serves the
  endpoint), per-bank face check thresholds in `tenants/*.yaml`. Internal API only.
- `services/payment-request`: create (120 s, nonce, link signed through PKCS#11, QR and NFC
  payloads), the phone's view, cancel, approval via the trust engine, JWKS. Every write through
  the new `IdempotentResponses` (libs/service-kit-data), events through the outbox.
- Tests: one refusal per challenge field, checked against the schema so a new field cannot be
  missed (J.1); 13 further check tests; jqwik properties (any one-character change to a valid
  approval is refused, any other amount is refused, parsers never crash); Jazzer fuzz targets
  for the challenge parser, the JWS reader and the whole verifier, replayed in every build and
  fuzzed in CI (locally: 2.3 M, 0.8 M and 0.7 M runs, no finding). Kotlin suite: 102 tests,
  none skipped, with PostgreSQL, SoftHSM and Redis required.
- Findings fixed on the way: a non-canonical base64url signature spelling (now refused); the
  service kit answered unknown paths with 500 (now 404); the new-service script left template
  paths in generated files; the cell router forwarded to an in-cell ingress nobody served
  (now owner routing, `services/cell-router/owners.yaml`); the chart let every pod of a cell
  reach every service (now `allowFromServices` / `allowEgressToServices`).
- Changed from the plan (ADR-0014): payment requests sit in a site-wide database, because an
  interbank payment is created in the merchant bank's cell and approved from the payer's; the
  device check's "same tenant" is the payer's bank. The nonce is claimed only after every other
  check passes.
- Open for later stages: the FPID vault's device endpoint (K); handing the authorised approval
  to the transaction engine (L); Compose services for both (L, for the end-to-end test); the
  CloudHSM PKCS#11 library in the images and a key ceremony runbook (sandbox apps).
