# ADR-0040: Face checks are kept by the risk engine in the payer's cell

Status: Accepted (stage U part 5a)
Deciders: solution architect, security lead (contracts, trust engine, gateway-api), fraud lead,
ML lead
Related: ADR-0014 (payment requests, stateless trust engine), ADR-0023 and ADR-0024 (risk engine,
FF codes), ADR-0026 (gateway-v1 and the BFF), BRD "Face recognition and fraud", FC-01 to FC-06

## Context
The dashboard's Face recognition module lists every face check behind every payment, with its
scores, device context and step timings, a face fraud queue classified FF-01 to FF-09, statistics,
and a label ("Genuine customer" or "Confirmed fraud") that feeds model training. gateway-v1 has
`listFaceChecks`, `getFaceCheck` and `labelFaceCheck`, but no service keeps face checks:

- the trust engine judges the liveness evidence and forgets it (stateless apart from its Redis
  replay store, ADR-0014);
- the payment request service passes the trust engine's answer to the risk engine and writes
  `face_check.completed` for checks that passed, into the site-wide `payment_requests` database;
- the risk engine scores every approved check (`scoreRisk`, match and deepfake scores) and
  classifies every refused one (`recordFaceCheckFailure`, FF code), in the payer's cell.

Only the match and deepfake scores travel past the trust engine today, and a refused check
carries no scores at all, so FC-02 ("every failed check names the failing step") cannot be met.

## Options considered
1. Who keeps the records and answers gateway-v1:
   - (a) the trust engine, given a database;
   - (b) the payment request service;
   - (c) the risk engine.
2. What a refused check carries: (a) the refusal code only; (b) the same scores and context as
   an approved one, once the evidence has been read.
3. How the label is authorised: (a) any user who may view face checks; (b) the fraud roles'
   `fraud_alerts.work` permission, as an action without a checker; (c) maker-checker.
4. Where FC-04's statistics come from: (a) counted in the browser from list pages; (b) a
   gateway-v1 read that counts in the owner's database.

## Decision
- **1(c).** The risk engine runs in the payer's cell, so a bank's face checks stay with that
  bank's payments; it already receives every check, approved or refused, at the moment it is
  decided, and assigns the FF code (FF-08 repeats, FF-09 takeover included); and the labels are
  training data for its model (ML lead). (a) would turn the small, stateless verifier in the
  security red zone into a store. (b) keeps rows in the site-wide database outside the payer's
  cell (ADR-0014) and does not know the FF codes. The record is written in the same transaction
  as the assessment or the failure, under the same Idempotency-Key, so a check is in the list as
  soon as the phone has its answer (FC-03: within 5 seconds) and a retry never adds a second row.
- **2(b).** The trust engine's face check summary grows to everything in
  `contracts/liveness-evidence.schema.json` except the check ID: the four scores, camera
  integrity, attestation, rooted flag, model and SDK versions, device model and OS version, and
  the step durations, plus `rppg_pulse` (the rPPG quality met the bank's threshold). It is sent
  for an accepted approval and for an `EVIDENCE_*` refusal once the evidence has been parsed
  (after the hash check), never for a malformed record. risk-v1 carries it as `face_check` on
  both calls; the new members are optional so a payment request service of the previous release
  still works. These are scores and context only, never an image, template or embedding (FC-05).
- **Result** (BRD "Final decision of the check"):
  - `passed`: the evidence met the bank's thresholds and the risk engine approved or held the
    payment, or declined it for a limit;
  - `step_up`: the risk engine asked the customer to look again (Medium band);
  - `failed`: a face score missed the bank's threshold, or the evidence was malformed or did
    not match what the phone signed;
  - `blocked`: the device or camera was refused (attestation failed, rooted, virtual or unknown
    camera), or the risk engine declined as Critical or because the device is blocked.
- **Failing step** (FC-02), from the refusal code, in the SDK's step names: camera not real →
  `capture`; liveness low → `geometry`; rPPG low → `rppg`; deepfake high → `deepfake`; match low
  → `match`; attestation failed, device rooted, evidence malformed or hash mismatch → `signing`
  (the device and the signed record). A `blocked` check after an accepted approval names no
  step: the face check passed and the payment was refused by risk.
- **3(b).** FC-06 is a fraud judgement; the BRD matrix gives fraud work to FRA, FRM and CMP
  (`fraud_alerts.work`, A) and its approval rules list no checker for labelling. The policy
  gains the action `label_face_check` (operation `labelFaceCheck`) with those makers and no
  checker, so gateway-api requires the signed actor and one of those roles. The latest label is
  kept on the record (the label, the user's subject and the time) and every label is written
  as `face_check.labelled` (new event type, with `label`) for the training pipeline; the BFF's
  audit log records the action.
- **4(b).** `getFaceCheckStats` (`GET /face-check-stats`, a path of its own so it can never be
  read as a face check ID) counts by result, failing step, FF code, device model and SDK
  version for a period. The browser computes rates from the counts; RP-10 will read the same
  table so "rates match the face recognition report".
- `listFaceChecks` gains filters that combine: result, FF code (`fraud_only` for the queue),
  device model, SDK version, period, and score ranges (match, liveness, deepfake). The list is
  newest first, keyset-paged on (created_at, id), with indexes for the period and for FF codes.

## Consequences
- risk-v1, gateway-v1 and `face_check.avsc` change additively in this commit; the result enum
  gains `blocked` (response only, the BFF and dashboard are the only readers).
- The risk engine stores device IDs and device models with the check; it still never logs them.
- `services/gateway-api/upstreams.yaml` sends the four face check operations to the risk
  engine, which joins gateway-api's egress list.
- The payment request service still writes `face_check.completed` for approved checks; the risk
  engine writes it for refused ones and `face_check.labelled` for labels. Moving all three to
  the risk engine is left to stage Y's event clean-up.
