# services/trust-engine (red zone: security lead and cryptography reviewer)

Decides whether a signed approval is good for a stored payment request (design 4.8, ADR-0007,
ADR-0014). Internal API only: `POST /internal/v1/approval-verifications`, called by the
payment request service in the same cell. A refusal is an answer (`result: REFUSED`, `code`).

Checks, in this order, first failure wins: well formed (strict JWS, ES256 only, payload per
`contracts/challenge.schema.json`, no duplicate members) → device known, active, same bank →
signature → request still `CREATED` → every signed field equals the stored request →
not expired, no clock skew → nonce unused → liveness evidence (hash, attestation, real camera,
not rooted, tenant thresholds) → nonce claimed atomically in Redis.

Rules here:
- A new challenge field needs a refusal case in `RefusalTest` (the test reads the schema).
- Never log the JWS, the evidence, the nonce or the account reference.
- Device keys are never cached: revocation must bite on the next approval.
- A refusal names `device_id` only once the signature has proved the device (evidence checks),
  so the risk engine can count failed face checks per device (FF-08, ADR-0024).
- The nonce is claimed last, so a bad look does not burn the request; the same approval sent
  twice is not a replay (digest match).
- The answer carries `face_check`, the evidence record without its check ID (scores, camera,
  attestation, rooted, versions, device model and OS, step durations, `rppg_pulse`): for an
  acceptance, and for an `EVIDENCE_*` refusal once the record was read (never a malformed one).
  The risk engine keeps it as the dashboard's face check (ADR-0040). Never an image or template.
- `POST /internal/v1/approval-evidence` checks a kept approval again for the transaction engine
  (ADR-0076). It spends no nonce, works for a revoked key, and never answers with the nonce or the
  account reference.

Commands: `./gradlew :services:trust-engine:test` (needs `redis-server`; set
`FACEPAL_REQUIRE_REDIS=1` to fail instead of skip). Fuzz: `JAZZER_FUZZ=1 ./gradlew
:services:trust-engine:test --tests '*FuzzTest.verifier'`.
