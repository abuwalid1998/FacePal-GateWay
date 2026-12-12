# services/risk-engine (red zone owner: fraud lead, with the ML lead)

The fraud and risk engine (design 4.7, stage S, ADR-0023): `scoreRisk`, `getRiskAssessment`,
`recordFaceCheckFailure` from `contracts/openapi/risk-v1.yaml`, called by the payment request
service; and, through gateway-api only, the dashboard's face checks (ADR-0040): gateway-v1
`listFaceChecks`, `getFaceCheck`, `labelFaceCheck`, `getFaceCheckStats` under `/internal/gateway`.

- Score 0 to 100, band, action, model version, rules version and at most five reasons, within
  100 ms (p95). Rules run first (limits, velocity, failed checks FF-08, takeover pattern FF-09,
  new-device floor, night), then the model; the bank's `risk` block in `tenants/` may only make
  them stricter (`TenantPolicies`).
- Features: `ml/features/features.yaml` is the source of truth. `Calculator` must reproduce
  `ml/features/golden.jsonl`; change the Python reference (`ml/risk/facepal_risk/features.py`)
  and the golden file in the same change, never one side alone.
- Realtime features live in Redis (`RedisFeatureState`); merchant features come from Feast
  with a 15 ms budget; the model is a KServe V2 service with a 40 ms budget. When the model
  cannot answer, the score is rules only and at least Medium: never a silent approval.
- Shadow scoring runs after the answer and is only logged (`SHADOW_SCORED`); the canary is
  KServe's, and `model_version` says which version answered.
- Events through the outbox: `risk.scored`, the decision log with the feature vector, fraud
  alerts (High P2, Critical P1) and failed face checks with their FF code.
- Face checks (`api/FaceChecks.kt`, table `face_checks`): one row per check, written in the same
  transaction as its assessment or failure (FC-03: listed as soon as the phone has its answer).
  Result: passed / step_up / failed / blocked; a refusal names its failing step (FC-02). Scores
  and context only: never add a column for an image, template or embedding (FC-05). A label
  (FC-06) is kept with its note; `face_check.labelled` carries the label, never the note.
- Never log the FPID, the device, the amount or the features.

Commands: `./gradlew :services:risk-engine:test` (PostgreSQL and redis-server; set
`RISK_PYTHON` to a Python with `ml/risk/requirements.txt` to test against the real model
server), `:services:risk-engine:ktlintCheck`.
