# Stage J: Trust engine and payment request service

Status: Not started

Goal: Signed requests out, verified approvals in

Depends on: G, H

Build: Payment request service: create request, ES256-signed link, nonce, 120-second expiry, QR and NFC payloads. Trust engine: verify ECDSA P-256 signatures against the device public key, nonce unused, not expired, every field matching, attestation result, liveness evidence within tenant thresholds; replay store in Redis; signing through PKCS#11 (SoftHSM locally)

Tasks:

- [ ] J.1 Refusal tests, one per challenge field
- [ ] J.2 Payment request service: create, ES256-signed link, nonce, 120-second expiry, QR and NFC payloads
- [ ] J.3 Trust engine: signature, nonce, expiry, fields, attestation, liveness thresholds
- [ ] J.4 Redis replay store
- [ ] J.5 PKCS#11 signing (SoftHSM locally)
- [ ] J.6 Property-based and fuzz tests on the parser

Agent prompt:

```text
Read contracts/challenge.schema.json and docs/design/ sections 4.8 and 4.6. Build services/payment-request and services/trust-engine. Use Nimbus JOSE and the PKCS#11 provider; never handle raw private keys. Write the refusal tests first, one per field in the challenge, then the code. Add property-based and fuzz tests.
```

Done when:

- [ ] Tests prove that a changed amount, merchant, terminal or timestamp, a reused nonce or an expired request are all refused
- [ ] fuzz tests on the parser pass

Human review: Security lead and a cryptography reviewer (red zone)

What was built and what changed from the plan:

_Filled in when the stage is done._
