# ADR-0024: Risk decisions in the payment path

- Status: proposed (fraud lead; solution architect; security lead for the trust engine change)
- Date: 2026-12-10
- Deciders: fraud lead, solution architect, security lead
- Stage: S

## Context
ADR-0023 built the risk engine. Every band must now trigger its action in a real payment
(docs/stages/S.md):
- Low: approve.
- Medium: step-up liveness.
- High: hold for the bank's analyst, for at most 15 minutes (BR-06).
- Critical: decline and block the device.

The pieces already in place:
- The payment request service asks the trust engine whether an approval is genuine (ADR-0014).
- The transaction engine runs the payment through the state machine, which already has
  `CREATED -> HELD -> AUTHORISED | DECLINED` and a 15-minute HELD timer (ADR-0006).
- The phone already signs `step_up` and reads `step_up_required` (ADR-0007, ADR-0020).

The trust engine claims a request's nonce when it accepts an approval. A second look at the same
request would therefore be refused as a replay.

## Options considered
1. Where the risk engine is called:
   - (a) by the trust engine;
   - (b) by the payment request service, after the trust engine accepts and before the
     hand-over;
   - (c) by the transaction engine, after the hand-over.
2. When the risk engine cannot answer:
   - (a) approve with rules computed locally;
   - (b) fail closed: answer 503, record nothing, and let the phone retry with the same key.
3. How a step-up gets a fresh approval:
   - (a) a new payment request;
   - (b) the same request with a new nonce and `step_up_required`;
   - (c) skip the trust engine's nonce check for step-ups.
4. Where a High payment waits:
   - (a) in the payment request service;
   - (b) in the transaction engine's HELD state, with a decision endpoint.
5. Where a payment declined by risk is recorded:
   - (a) only on the payment request;
   - (b) handed over to the transaction engine as DECLINED.

## Decision
- **1(b): the payment request service calls the risk engine.** The trust engine stays a pure
  verifier, and only proven approvals are scored. Nothing reaches the engine without a risk
  decision. The service sends scores only (match and deepfake), the FPID and device the trust
  engine proved, and the `step_up` the phone signed, never what the request row asked for.
- **2(b): fail closed.** `RISK_UNAVAILABLE` (503) rolls the approval back. The retry with the
  same Idempotency-Key is the same approval: the trust engine accepts it again because the
  digest matches, and the risk engine answers it once. A risk engine that is up but has no
  model scores with rules only, at least Medium (ADR-0023): it never silently approves.
- **3(b): a step-up uses the same request with a new nonce and `step_up_required`.** The answer
  is `403 STEP_UP_REQUIRED`. The phone reads the request again, looks again and signs
  `step_up: true`, and the trust engine checks it. The 120-second window does not restart, and
  the request stays bound to the same merchant, terminal and amount. The risk engine approves a
  Medium step-up. A second step-up request is a programming error: the answer is 500 and
  nothing is recorded.
- **4(b): High payments wait in the transaction engine's HELD state.**
  - The hold ends at `min(hold_until, 15 minutes)`. No decision by then declines the payment
    as `HOLD_EXPIRED` (BR-06), and the bank is never asked.
  - Only the payer's bank decides, through
    `POST /internal/v1/payments/{id}/hold-decisions` (`release` or `decline`). The dashboard's
    `decideHold` (gateway-v1) will route there.
  - The engine emits `payment.held` and `payment.hold_decided`. The state machine does not
    change.
- **5(b): a risk decline is handed over as DECLINED.** The transaction engine records it
  (`CREATED -> DECLINED`, reason `RISK_CRITICAL`, `LIMIT_EXCEEDED` or `DEVICE_BLOCKED`). The POS
  and the merchant then see it through `getPayment`, and the account reference is dropped. The
  phone gets 403 with the same code.
- **Failed face checks name the device.** The trust engine adds `device_id` to a refusal only
  when the signature has already proved the device, which means evidence refusals (step 8).
  The payment request service reports these refusals to `recordFaceCheckFailure` (FF-08). This
  is best effort: the phone gets its answer even if the risk engine does not.
- **End-to-end tests serve a fixed model.** Options: (a) the synthetic baseline, with scenarios
  chosen for its scores; (b) a small LightGBM model, built at test time by
  `tests/e2e/risk_model.py`, whose share follows only the deepfake score the test phone reports
  (5, 20 or 60 points). We chose (b). The baseline's `night` feature moves the same payment by up
  to 56 points, so (a) passes by day and fails by night, and no scenario keeps its band at both
  hours. With (b) every band comes from the rules plus a known share, through the real model
  server, the V2 call and the reasons. The baseline's quality is tested in `ml/risk`, and the
  engine's scoring in its own tests.
- **Contract (payment-v1, additive):**
  - `PayerPaymentRequest.step_up_required`;
  - the risk outcomes and a `503` on `submitApproval`.

  No field carries a score or a reason to the phone or the POS. Customer messages are plain
  words.

## Consequences
- An approval now waits for two internal calls: the trust engine, then the risk engine. The
  risk engine's p95 budget is 100 ms (k6 test in `tests/load/`), and its client timeout is
  500 ms.
- The local stack and `make e2e` run the risk engine and the model server. The e2e needs
  Python with `ml/risk/requirements.txt`. Each risk case in the e2e uses its own seeded
  customer, so FPID histories (velocity, 24-hour amounts) do not leak from one case to another.
- The trust engine change is in a red zone (security lead). It adds a field to refusals that
  come after the signature check, and changes no check and no order.
- The engine's payments table gains `risk_score`, `risk_band` and `risk_model_version` for the
  fraud centre: scores only.
- Open items:
  - The SDKs show their generic decline text for `STEP_UP_REQUIRED`, `RISK_CRITICAL`,
    `LIMIT_EXCEEDED` and `DEVICE_BLOCKED`. Starting the second look by themselves is SDK work
    for the next SDK release.
  - The FPID vault's per-customer limits (`per_payment`, `per_day`) are not yet checked in
    the payment path; the risk engine checks the bank's limits.
  - The dashboard's `decideHold` route is built with the bank dashboard.
