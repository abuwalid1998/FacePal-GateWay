# services/payment-request

Payment requests (design 4.8, ADR-0014): `createPaymentRequest`, `getPaymentRequest`,
`cancelPaymentRequest`, `submitApproval`, `getSdkSettings`, `getJwks` from `contracts/openapi/payment-v1.yaml`.

- A request lives 120 seconds, is bound to merchant, terminal and amount, and carries a 128-bit
  nonce. Its link is signed ES256 with FacePal's link key through PKCS#11 (`libs/crypto-kit`);
  the service never holds a private key. QR text goes through `QrPayloadFormat` until the PMA
  "Quick" format is confirmed.
- The database is site-wide: a request made in the merchant bank's cell is read and approved
  from the payer bank's cell. The caller's bank comes from `X-FacePal-Tenant` (cell router).
- Approvals go to the trust engine and then the risk engine (ADR-0024); the row stays locked
  meanwhile. Low approves; Medium answers `STEP_UP_REQUIRED` and gives the request a new nonce
  and `step_up_required`; High hands over to be held; Critical, a limit or a blocked device is
  handed over as DECLINED. No risk answer is 503 `RISK_UNAVAILABLE`: never pay unscored.
  Failed face checks on a proven device are reported to the risk engine (FF-08).
  The trust engine's `customer_limits` go to the risk engine as they are (ADR-0043);
  FACEPAL_BLOCKED and REENROLMENT_REQUIRED are refusals with their own words for the payer.
- Every write goes through `IdempotentResponses`: state change, outbox events and the answer
  commit together, and a repeat gets the first answer, refusals included.
- `getSdkSettings` serves each bank's `sdk`/`face_check` tenant blocks as a JWS signed with the
  link key (ADR-0020); one signature per bank per hour.
- `/internal/gateway/v1/sdk/settings` (gateway-v1 `getSdkSettings`, ADR-0059): the same values
  unsigned, for the bank's dashboard through gateway-api only (`contracts/callers.yaml`).
  PUT (`putSdkSettings`, ADR-0060) records a rollout change (share, cohorts, the bank's kill
  switch) made by an engineer and approved by a fraud manager in `sdk_rollout_changes`; it is
  applied over the tenant file and signed at once. The file's kill switch always wins. A change
  made from an older `version` is 409 `VERSION_CHANGED`.
  `GET .../sdk/settings/history` (`listSdkSettingsHistory`, ADR-0061): those changes newest first
  with who made and approved them, then version 0, the tenant file's values; `limit` 1 to 100.
- No account reference, nonce, signature or face data in events or logs.

Commands: `./gradlew :services:payment-request:test` (PostgreSQL; SoftHSM for the PKCS#11
wiring test). Red zones touched: none directly; signing code lives in `libs/crypto-kit`.
