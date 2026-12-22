# services/risk-engine (red zone owner: fraud lead, with the ML lead)

The fraud and risk engine (design 4.7, stage S, ADR-0023): `scoreRisk`, `getRiskAssessment`,
`recordFaceCheckFailure` from `contracts/openapi/risk-v1.yaml`, called by the payment request
service; and, through gateway-api only, the dashboard's face checks (ADR-0040): gateway-v1
`listFaceChecks`, `getFaceCheck`, `labelFaceCheck`, `getFaceCheckStats` under `/internal/gateway`,
and the Fraud centre (ADR-0041): `getPaymentRisk`, `listFraudAlerts`, `updateFraudAlert`,
`getFraudStats` (`api/Alerts.kt`, `api/FraudController.kt`), and the cases: `listFraudCases`,
`createFraudCase`, `getFraudCase`, `updateFraudCase`, `addFraudCaseEntry`, `referFraudCase`
(`api/Cases.kt`, `api/CasesController.kt`), watchlists and rules: `getWatchlists`, `putWatchlists`,
`listFraudRules`, `proposeRuleChange` (`api/Watchlists.kt`, `api/Rules.kt`, `api/RulesController.kt`).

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
- Fraud alerts (`fraud_alerts`, FD-01): High raises RISK_HIGH P2, Critical RISK_CRITICAL P1,
  repeated failed checks FACE_CHECKS_REPEATED P2. Service levels P1 5 min / 1 h, P2 15 min / 4 h.
  `AlertEscalation` runs every `risk.escalation-interval` (30 s): an untaken P1 or an alert past
  its resolution time goes to FRM, a P1 already with FRM to HEAD_OF_RISK, each once. Closing
  takes an outcome (CLOSED_FRAUD or CLOSED_GENUINE); `fraud.alert.updated` never carries the note.
  `listFraudAlerts` takes `merchant_id` for the Merchants module (ME-02, ADR-0044): the bank's own
  cell's alerts only, never another bank's.
- Cases (FD-04 to FD-06): 1 to 500 payments, the parties (FPID, device, merchant) from their
  alerts and assessments, and a timeline (notes, tasks, evidence references with SHA-256, links).
  Closing (CONFIRMED_FRAUD with a fraud reason, CLOSED with a closing reason) needs a checker who
  is FRM or CMP and not the maker (ADR-0042: gateway-api forwards updateFraudCase without one for
  the other changes, so this check is the engine's). CONFIRMED_FRAUD closes the case's open
  alerts as CLOSED_FRAUD; CLOSED as GENUINE closes them as genuine. A
  closed case takes nothing but a reopen (INVESTIGATING), by FRM only. Referral (FD-10) answers
  the report draft from the engine's own records. `fraud.case.updated` carries the status only.
- Watchlists (FD-07, `fraud_watchlist`): device, FPID, merchant and account entries, optionally expiring,
  replaced as a whole; matched at every assessment but a step-up, raising a P2 WATCHLIST_HIT.
  An account is only ever its fingerprint (`AccountFingerprint` in kotlin-common, ADR-0079): the BFF
  makes it from what the analyst typed, payment-request from the signed reference.
- Rules (FD-08): `Rules.CATALOG` lists every `risk` setting a bank may tune. A proposal arrives
  already approved (the checker must be FRM, not the maker). Bank-level settings become
  `fraud_rule_overrides`, laid over the tenant file by `RulePolicies` and checked by
  `TenantPolicies.parse`, so nothing looser than FacePal allows ever applies (422
  RULE_OUTSIDE_FACEPAL_LIMITS); the band edges wait as AWAITING_FACEPAL until
  FacePal answers in the bank's tenant file (`rule_decisions`), read at start by `Rules.decide`. `rules_version`
  changes with every override. Amounts stay decimal strings; `proposed_threshold` is in minor units.
- Statistics (FD-09): true positives are CLOSED_FRAUD; value saved sums their amounts where the
  action was DECLINE or HOLD, per currency, as decimal strings.
- Customer limits (CU-04, ADR-0043): an assessment may carry `customer_limits` (from the FPID
  vault through the trust engine and payment request service); in the payment's currency the
  lower of the customer's and the bank's limits applies, LIMIT_EXCEEDED with reason
  LIMIT_CUSTOMER_PER_PAYMENT or LIMIT_CUSTOMER_DAILY. `listFaceChecks` takes `device_id` (up to
  20) so a customer's checks are their devices' (CU-02, CU-05).
- Reports (ADR-0050, `api/Reports.kt`): gateway-v1 `getReportData` for RP-09 (face checks per
  day, rates and failures by step), RP-10 (FF attempts per day, type and device model), RP-11
  (per device model, OS and SDK version), RP-13 (score spreads in tenths per month), RP-14
  (alerts by priority, type, status and age), RP-16 (confirmed fraud, value saved and lost per
  month and currency, each payment once), RP-17 (alerts closed genuine and face checks labelled
  genuine, per reason), RP-15 (the case register: parties counted, never named, never the title),
  RP-18 (the watchlist with hits in the period; devices and FPIDs masked as the reads mask them,
  merchants in full, never the reason), RP-20 (rule proposals, never the justification) and RP-28
  (regulatory: limit declines and breaches per month and currency), routed here by gateway-api
  path by path. Every cell a string or null; never a device ID or FPID in clear, nor face data.
  An assessment keeps the limits it applied (the lower of the customer's and the bank's) and the
  day's total (`limit_per_payment`, `limit_daily`, `daily_total`, V8) for RP-28. Periods come
  from `ReportPeriod` (service-kit); none of these reports takes a `merchant_id`.
- `getBankLimits` (`/internal/v1/risk/limits`, ADR-0079): the bank's limits with its overrides, for
  the FPID vault's ceiling only.
- Never log the FPID, the device, the amount or the features.

Commands: `./gradlew :services:risk-engine:test` (PostgreSQL and redis-server; set
`RISK_PYTHON` to a Python with `ml/risk/requirements.txt` to test against the real model
server), `:services:risk-engine:ktlintCheck`.
