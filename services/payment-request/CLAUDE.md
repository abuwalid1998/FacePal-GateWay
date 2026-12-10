# services/payment-request

Payment requests (design 4.8, ADR-0014): `createPaymentRequest`, `getPaymentRequest`,
`cancelPaymentRequest`, `submitApproval`, `getSdkSettings`, `getJwks` from `contracts/openapi/payment-v1.yaml`.

- A request lives 120 seconds, is bound to merchant, terminal and amount, and carries a 128-bit
  nonce. Its link is signed ES256 with FacePal's link key through PKCS#11 (`libs/crypto-kit`);
  the service never holds a private key. QR text goes through `QrPayloadFormat` until the PMA
  "Quick" format is confirmed.
- The database is site-wide: a request made in the merchant bank's cell is read and approved
  from the payer bank's cell. The caller's bank comes from `X-FacePal-Tenant` (cell router).
- Approvals go to the trust engine; the row stays locked meanwhile. Every write goes through
  `IdempotentResponses`: state change, outbox events and the answer commit together, and a
  repeat gets the first answer, refusals included.
- `getSdkSettings` serves each bank's `sdk`/`face_check` tenant blocks as a JWS signed with the
  link key (ADR-0020); one signature per bank per hour.
- No account reference, nonce, signature or face data in events or logs.

Commands: `./gradlew :services:payment-request:test` (PostgreSQL; SoftHSM for the PKCS#11
wiring test). Red zones touched: none directly; signing code lives in `libs/crypto-kit`.
