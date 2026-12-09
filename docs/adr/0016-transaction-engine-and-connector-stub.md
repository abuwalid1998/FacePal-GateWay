# ADR-0016: Transaction engine, the connector stub and compensation

- Status: proposed (solution architect and security lead: red zone)
- Date: 2026-12-09
- Deciders: solution architect, security lead, payments lead
- Stage: L

## Context
Design 4.5 fixes the states, transitions and timeouts (ADR-0006). It does not say how a verified
approval reaches the engine, how the engine talks to a bank before the real connector exists,
what "compensation that releases holds" means when a bank never answers, when an inquiry counts
as one of the three, where the debtor account reference lives while a payment runs, or which
cell a payment belongs to. Building milestone 1 also showed that the end-to-end ID's random part
(2 characters, ADR-0005) collides within a second under load.

## Options considered
1. Hand-off from payment requests: (a) an outbox event the engine consumes; (b) a synchronous
   call inside the approval transaction, refused approvals stay retryable.
2. Bank access before stage O: (a) build the connector now; (b) a stub that calls the bank
   simulator's instruction API, with account tokens rather than IBANs.
3. A bank that never answers the instruction: (a) leave the payment SUBMITTED for an analyst;
   (b) ask the bank to cancel the instruction, and decline only once it confirms.
4. Counting inquiries: (a) count every attempt; (b) count only inquiries the bank answered, and
   raise EX-01 by elapsed time.
5. The debtor account reference: (a) plaintext in the payments table; (b) encrypted with a
   derived Transit key (context = payment ID) and deleted once the bank has accepted.

## Decision
1b. `PaymentRequests.authorised` calls `POST /internal/v1/payments` (Idempotency-Key = request
   ID) before it records the approval. If the engine does not answer 202 the approval answers
   503 `ENGINE_UNAVAILABLE` and nothing is recorded, so the phone may retry with the same
   signature. A synchronous hand-off tells the phone "submitted" only when the engine has the
   payment; an event would add a consumer and a gap the customer can see.
2b. `SimBankConnector` posts `/v1/instructions`, `/v1/instructions/{id}/inquiries` and
   `/v1/instructions/{id}/cancellations` to the bank simulator, every call with an
   Idempotency-Key (`ins-<id>`, `inq-<id>-<n>`, `cxl-<id>`). The debtor account is a token
   (`acct_tok_<customer>_<n>`), never an IBAN, so the engine stores no account number. The
   creditor IBAN and BIC come from `merchants.yaml` and `tenants/` until the merchant API.
3b. After three instruction attempts without an answer the engine sends a cancellation. The
   bank answers CANCELLED (it never saw the instruction, and refuses it if it arrives later) or
   the instruction's real status. Only CANCELLED, or "unknown instruction", declines the payment
   with `BANK_TIMEOUT`; any other answer is applied as the bank's answer to the instruction. The
   engine never declines a payment the bank may have sent.
4b. An inquiry counts once the bank answers it; an unreachable bank is retried with the same
   key. EX-01 is raised once, when 60 s after send plus the SENT timeout have passed without an
   outcome. Counting attempts let three lost inquiries strand a payment in UNKNOWN with no
   exception (found by the chaos test).
5b. Key `transit/keys/transaction-engine`, derived, not exportable. `source_ref_enc` is cleared
   on SENT and on every terminal state.

Also decided:
- A payment belongs to the payer bank's cell (`tenant_id` = payer bank); the merchant's bank may
  read it (`GET /v1/payments/{id}` with either tenant), every other tenant gets 404.
- Work is claimed with `SELECT ... FOR UPDATE SKIP LOCKED` on `next_action_at`; the bank call
  runs outside the transaction and its answer is applied only if the payment is still in the
  state that made the call. Any number of engine replicas may run.
- New event `PAYMENT_DECLINED` on `facepal.payment.v1` (contracts/events/payment.avsc): refused
  before money moved. Bank and iBURAQ outcomes reuse the existing `facepal.bank.v1` and
  `facepal.iburaq.v1` types. Events carry IDs and amounts, never account references.
- A bank result that does not fit the state (e.g. CREDITED for a DECLINED payment) changes
  nothing and raises EX-03 for an analyst.
- End-to-end ID: `FPL` + `yyyyMMddHHmmss` + 16 random base32 characters (33 characters, under
  the 35-character ISO 20022 limit; amends ADR-0005).

## Consequences
- An approval needs the engine up; an engine outage is visible to the customer as "try again".
- If the approval transaction fails to commit after the engine accepted, the engine runs a
  payment whose request still shows CREATED. The phone's retry returns the engine's answer for
  the same key, so no second payment is made, but the request's status is wrong until then.
- The bank simulator gains token lookup and cancellations; the real connector (stage O) must
  offer the same three calls.
- Every payment's audit row (`payment_transitions`) is written in the transition's transaction.

## Follow-ups
- Stage O: the real connector replaces `SimBankConnector`; ISO 20022 pacs.008/pacs.028 mapping.
- Stage M: creditor accounts from the merchant API instead of `merchants.yaml`.
- Reconcile request status from engine events, closing the commit gap above.
- HELD, FINAL and REFUNDED are in the table and tested; their drivers (risk, reconciliation,
  refunds) arrive with their stages.
