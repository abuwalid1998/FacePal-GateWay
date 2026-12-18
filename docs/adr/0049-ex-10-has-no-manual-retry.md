# ADR-0049: EX-10 has no manual retry from the dashboard

Status: Accepted (stage U, after part 5g); the head of payments operations confirms it with the
pilot bank
Deciders: head of payments operations (fixes), solution architect (state machine)
Related: ADR-0006 (payment states), ADR-0028 (exceptions and their fixes), ADR-0047 (retry of a
technical reject), BRD "Exception types and allowed fixes" (EX-10), solution design 4.5

## Context
The BRD gives EX-10, "Connector or gateway error", the fix "Automatic retry with the same
idempotency key; then manual retry". The dashboard has offered `retry_technical_reject` on EX-10
since part 4 (ADR-0028), but no approved retry can succeed. The engine retries only a REJECTED
payment (ADR-0047), and an EX-10 payment is DECLINED:

1. The engine sends the instruction and, with no answer, sends it again with the same key every
   10 seconds up to `maxSubmitAttempts` (the BRD's automatic retry).
2. Still unanswered, it asks the bank to cancel (L.4), and declines only once the bank confirms
   the cancellation.
3. The payment is DECLINED, the till and the checkout are told DECLINED, and EX-10 is raised.

By then the merchant has acted on the answer, and the customer has usually paid another way.

The same is true of EX-02: a REJECTED payment also reads DECLINED at the till
(`Views.posResult`). Its retry stays, because the BRD asks for it in so many words ("retried
once, with the same approval, within 30 minutes", ADR-0047) and it needs no change to a final
state; but it carries the same risk, and is flagged below.

## Options considered

| | Option | For | Against |
|---|---|---|---|
| A | No manual retry on EX-10; the dashboard offers only assign, resolve and write off | Nothing reverses an answer the till has acted on; no double payment; no state machine change | Reads the BRD's "then manual retry" as the customer paying again, not a button |
| B | DECLINED (BANK_TIMEOUT) -> SUBMITTED by a person, within a window | Literal reading of the BRD | Charges a customer who was told the payment failed and may have paid again; the merchant is not waiting for it; a red-zone change to a terminal state |
| C | Raise EX-10 while the payment is still SUBMITTED, so a person can retry before the cancellation | Retry before any answer | The automatic retries and the cancellation take seconds; nobody can act in time, and holding the till for a person breaks the checkout's time limit |

## Decision
Option A. The BFF lists no fix for EX-10 beyond those every exception has (`update_exception`,
`write_off_exception`). The engine keeps refusing a retry of a DECLINED payment (409
PAYMENT_NOT_RETRIABLE), so a request from anywhere else fails the same way. The automatic
retries with the same key stay as they are.

## Consequences
- An operator resolves an EX-10 with a reason, usually once the bank's connector or gateway
  fault is fixed; the integration status page shows the fault.
- If the pilot bank wants a person to re-send these payments, it is a new decision (option B),
  with the merchant told first.
- EX-02's retry (ADR-0047) re-sends a payment the till was told was declined. The head of
  payments operations confirms with the pilot bank that this is wanted, and whether the
  merchant and customer must be told before the retry (RS-09 notifications are not built yet).
