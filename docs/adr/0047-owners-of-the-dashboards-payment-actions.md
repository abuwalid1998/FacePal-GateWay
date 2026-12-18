# ADR-0047: The transaction engine serves the dashboard's inquiries, retries, recalls and refunds

Status: Accepted (stage U part 5g)
Deciders: head of payments operations (fixes and their windows), solution architect (contracts,
state machine), security lead (instruction claims, the payer's account reference), the pilot
bank's payments team (camt.056 and camt.029 at the bank)
Related: ADR-0006 (payment states), ADR-0017 (refunds), ADR-0019 (signed instructions to the
connector), ADR-0026 (BFF and maker-checker), ADR-0028 (exceptions), ADR-0033 (operations without
an owner answer 501), BRD "Exceptions and resolution" (EX-01 to EX-10, RS-04 to RS-08),
"Business rules" BR-05

## Context
gateway-v1 has had four money actions since stage C, and the dashboard offers them through
maker-checker since stage U part 4. None of them has an owner in the cell, so each answers 501
OPERATION_NOT_AVAILABLE and the BFF fails the approved action (ADR-0033):

| Action (BRD) | gateway-v1 | Maker, checker, approval expires |
|---|---|---|
| Send status inquiry (pacs.028) | `sendStatusInquiry` | OPS, SUP, FRA, FRM; none |
| Retry technical reject | `retryTechnicalReject` | OPS; SUP; 30 minutes |
| Request recall (camt.056) | `requestRecall`, `getRecall` | OPS, FRA; SUP or FRM; 24 hours |
| Request refund | `createRefundForPayment` | OPS, FRA; SUP or FRM; 24 hours |

What the BRD asks of them: RS-04 every money-moving fix goes to the bank's orchestrator through the
gateway with an idempotency key, and the same action sent twice has one effect; RS-06 the recall
sends camt.056, tracks the camt.029 answer, shows the days left in the 3-day window, and is refused
after the window with a refund suggested instead; RS-07 the refund goes through FacePal's refund
API and appears as a linked payment with its own journey; EX-02 a technical reject is retried
once, with the same approval, within 30 minutes; "money movement actions (recall, refund, manual
retry) must go through the bank's payment orchestrator, never directly to iBURAQ".

What exists: the engine already sends pacs.028 inquiries on its own at 10, 30 and 60 seconds
(BR-02) through the payer's bank connector (`act: inquire`), refunds merchants ask for through the
merchant API (`Refunds`, ADR-0017: the merchant's bank sends the money back, named by the original
end-to-end ID), and the payment states of ADR-0006, in which REJECTED is terminal and the payer's
account reference (`fpid_bank_ref`) is cleared once the bank accepts the instruction (SENT,
ADR-0016), so a rejected payment no longer has it.
The connector's signed instruction (ADR-0019) knows `instruct`, `inquire` and `cancel`; no part of
FacePal can ask a bank for a camt.056.

## Options considered

Who serves the four operations:

| | Option | For | Against |
|---|---|---|---|
| A | The transaction engine, which owns the payment, its state, its bank connector client and its refunds | One owner of money state; the same idempotency and bank-call rules as payments | The engine grows |
| B | A new resolution service in the cell | Keeps the engine small | Two writers of a payment's state, or a second copy of it; a new red-zone service |

How a recall reaches the bank:

| | Option | For | Against |
|---|---|---|---|
| A | A new instruction act `recall` to the payer's bank connector; the bank sends camt.056 and answers SENT; asking again with the same idempotency key returns the camt.029 answer | The bank stays the only sender to iBURAQ; no new API on the connector; the engine already polls inquiries this way | The engine polls for an answer that may take days |
| B | The same act, with the answer pushed to the connector's results API | No polling | The results API carries a transfer's final status; a second kind of result there changes what every adapter reports |
| C | Send camt.056 from FacePal | | Forbidden by the BRD: never directly to iBURAQ |

Who sends the money for a refund asked from the dashboard:

| | Option | For | Against |
|---|---|---|---|
| A | The engine creates the refund as `Refunds` does for a merchant: the merchant's bank sends it back to the payer, the merchant is told by its `refund.created` webhook | RS-07 as written; one refund path and journey; the merchant's bank can still decline | The merchant does not consent first: the bank and FacePal act under the merchant agreement |
| B | The dashboard only asks the merchant (a `refund.requested` webhook); the merchant refunds through merchant-v1 | The merchant decides | Not RS-07; nothing happens when the merchant does not act; gateway-v1's `Refund` answer would be a request |
| C | Only when the payer's bank is also the merchant's bank | No other bank's merchant touched | Most payments cross banks; the BRD names no such limit |

How a technical reject is retried:

| | Option | For | Against |
|---|---|---|---|
| A | REJECTED may go back to SUBMITTED once, within 30 minutes of a technical reject (the EX-02 codes), with a new instruction key and the same end-to-end ID; the payer's account reference is kept for those 30 minutes | "Retry once with the same approval"; the payment keeps its ID, journey and approval | Changes the state machine (ADR-0006); keeps an account reference past a terminal state |
| B | A new payment linked to the rejected one | No state machine change | Not the same approval: the customer's signed approval names the first payment |
| C | Leave it to the customer to pay again | Nothing to build | Not EX-02 |

## Decision
Option A in all four.

- **Owner.** The transaction engine serves `sendStatusInquiry`, `retryTechnicalReject`,
  `requestRecall`, `getRecall` and `createRefundForPayment` under `/internal/gateway`, for the
  payer's bank (the gateway's tenant), and gateway-api lists it as their owner.
- **Status inquiry.** Allowed on a payment the bank has been sent (SENT, UNKNOWN, CREDITED, FINAL,
  REJECTED, REFUNDED). It sends `act: inquire` with the key `inq-<payment>-m-<idempotency key>`, so
  the same action sent twice asks once. The answer moves the payment only from SENT or UNKNOWN, as
  the engine's own inquiries do. The `Inquiry` answer carries the bank's result.
- **Retry.** Only from REJECTED with a technical reason code (`Exceptions.TECHNICAL`), once, within
  30 minutes of the reject. REJECTED → SUBMITTED is added to the transitions for this case only;
  the engine checks the code, the count and the window before the transition. The new instruction
  key is `ins-<payment>-r1`; the end-to-end ID stays. A technically rejected payment keeps its
  `fpid_bank_ref` until the retry is sent or the 30 minutes pass, then it is cleared as before.
  The EX-02 exception closes when the retry is sent. After the window the answer is 409
  RETRY_WINDOW_PASSED.
- **Recall.** Only for a CREDITED or FINAL account payment, within 3 days of crediting (BR-05),
  one open recall at a time. Outside the window the answer is 409 RECALL_WINDOW_PASSED and the
  dashboard suggests a refund. The engine stores the recall (`rc_` ID, REQUESTED), sends
  `act: recall` with `original_end_to_end_id` and `reason_code` (the camt.056 reason) to the
  payer's bank, and asks again with the same key until the bank answers ACCEPTED or REJECTED, at
  growing intervals (1, 5 and 15 minutes, then hourly), for at most 7 days; then it is EXPIRED.
  A bank that will not send it answers DECLINED: the recall is REJECTED with that reason. An
  ACCEPTED recall moves the payment to REFUNDED (an existing transition; camt.029 ACCR means the
  creditor bank returns the money). `recall.requested` and `recall.answered` go out on
  `facepal.recall_refund.v1`.
- **Refund.** `createRefundForPayment` calls `Refunds.create` with the payment's own merchant, so
  every rule of ADR-0017 holds (credited payments only, never more than is left, no card refunds
  yet) and the merchant hears of it by its webhook. The answer maps SENT to PENDING.
- **Payment detail.** gateway-v1 `PaymentDetail` gains `recall_until`, `retry_until`, `recalls`
  and `refunds` (additive), so the dashboard shows the days left and the linked refunds.

Contract changes (this ADR covers them, per contracts/CLAUDE.md):

- `instruction-claims.schema.json`: `act` gains `recall`; a new claim `reason_code` (DUPL, FRAD,
  TECH, CUST, AM09), allowed only with `recall`; a recall names `original_end_to_end_id` and a
  `pay_` payment and nothing that moves money or names an account. This changes what FacePal
  signs and banks verify: security review.
- `connector-v1.yaml`: the answer's `status` gains `ACCEPTED`. oasdiff warns that a new response
  value can surprise a client; the only client is FacePal's engine, and the value is returned only
  to `act: recall`, which no existing caller sends.
- `gateway-v1.yaml`: `PaymentDetail` gains four optional fields.

When the payer's account reference is dropped, so that a technical reject can be retried (found
while building the retry: the reference is gone at SENT, before any reject):

| | Option | For | Against |
|---|---|---|---|
| A | Keep it, Transit-encrypted as before, from SENT until the outcome: dropped on CREDITED, DECLINED, a REJECTED that cannot be retried, or when a technical reject's 30 minutes end | The retry is the same signed instruction; no contract change | Every payment keeps the reference seconds longer (minutes for UNKNOWN ones) |
| B | A new act `retry` naming only the payment; the bank finds the account from its first instruction | FacePal never keeps the reference past SENT | Another change to the signed claims, the connector, every adapter and the simulators |
| C | Ask the FPID vault for the reference again | | The vault does not keep per-payment references; a new read path for account data |

Option A. ADR-0016's "cleared once the bank accepts" becomes "cleared once the outcome is known".
The banks' simulators take the retry as a real orchestrator must: the bank accepts a rejected
payment again once under a new Idempotency-Key, and iBURAQ accepts the same end-to-end ID as a new
pacs.008 message after a reject (`reject-technical` scenario, RJCT AB05). The retry's own bank
calls carry `-r1` keys (`ins-<payment>-r1`, `inq-<payment>-r1-<n>`, `cxl-<payment>-r1`), so the
first instruction's answers stay with it. A retried payment rejected again reopens its EX-02.

## Consequences
- The engine, the connector (verifying and adapting the recall act), the bank and iBURAQ
  simulators (camt.056 in, camt.029 out) and gateway-api change; all are red zones, each commit
  marked for security review.
- The state machine changes for the first time since ADR-0006: REJECTED is no longer terminal.
  Code that treats terminal states as final must treat a technically rejected payment inside its
  retry window as open: clearing the account reference, reconciliation (a retried payment may be
  credited later, under the same end-to-end ID) and the exception's closing.
- Dashboard refunds move a merchant's money without the merchant's prior consent. The pilot bank
  and FacePal's merchant terms must allow it; until they confirm, the bank can switch the action
  off in its policy (`request_refund`), and the merchant's bank can decline any refund.
- A recall's answer can take days; the engine keeps asking the bank at most hourly. Banks whose
  connector cannot recall answer DECLINED with reason NARR, and the dashboard says so.
- Card payments are recalled and refunded by neither path yet (ADR-0025).
