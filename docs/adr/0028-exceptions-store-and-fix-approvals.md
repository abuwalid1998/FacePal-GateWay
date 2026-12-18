# ADR-0028: Exceptions: where they live, and which updates need a checker

Status: Accepted (stage U part 4)
Deciders: solution architect, security lead, product owner
Related: ADR-0026 (dashboard BFF and gateway-api), ADR-0006 (state machine), BRD RS-01 to RS-08

## Context
The BRD's "Problem resolution" turns every payment that does not end cleanly into an exception
(EX-01 to EX-10) with an owner, a service level and a set of allowed fixes, and asks for a
second person on every fix that can move money. gateway-v1 had `listExceptions` and one
`updateException`, and that operation required `X-FacePal-Checker` for every call, so even
assigning an owner would have needed two people. The engine already decided when EX-01 and
EX-03 happen, but only published an event; nothing kept the exception.

## Options considered
1. Where exceptions live:
   - (a) A new exceptions service fed from the event topics.
   - (b) The transaction engine, in its own database, written in the same transaction as the
     payment change that raises it.
2. Which updates need a checker:
   - (a) Keep one `updateException` that always needs a checker.
   - (b) Let the gateway or the owner decide from the body whether a checker is needed.
   - (c) Two operations: `updateException` (maker only: owner, IN_PROGRESS, RESOLVED with a
     reason) and `applyExceptionFix` (maker and checker: `match_reconciliation`, `adjust_fee`,
     `write_off`).

## Decision
- **1(b).** An exception is raised exactly when the payment change that causes it commits, so
  RS-01's "within 60 seconds" holds by construction and no event can be lost between them.
  One exception per payment and type (`exceptions_payment_type`); raising it again is a no-op. The engine serves
  `listExceptions`, `updateException` and `applyExceptionFix` under `/internal/gateway/v1`,
  for the payer's bank only. Raised in this stage:

  | Type  | Raised when                                                              |
  |-------|--------------------------------------------------------------------------|
  | EX-01 | No outcome 60 seconds after sending, after the automatic pacs.028s       |
  | EX-02 | iBURAQ rejects with a technical code (AB05, AB06, AB09, FF01, TM01, NARR) |
  | EX-03 | The bank declines or iBURAQ rejects for a business reason (any other code), or a late result does not fit |
  | EX-10 | Every submission with the same key went unanswered and the bank confirmed the cancellation |

  EX-04, EX-07 and EX-09 come from reconciliation, EX-05 from the notifications service, EX-06
  needs the customer's FPID at hand-over and EX-08 is opened by a person; each is added with
  its source.
- **2(c).** gateway-v1 decides who signs from the operation alone, as everywhere else, and
  the policy's actions map one to one: `update_exception` (OPS, SUP; no checker) and
  `match_reconciliation`, `adjust_fee`, `write_off_exception` on `applyExceptionFix`. The
  engine checks again that the fix fits the type (RS-03: match only for EX-07, adjust only
  for EX-09, write-off for any) and that a write-off was made and checked by SUP; the BFF
  keeps the elevated flag for the checker (BRD: "Head of operations").
- Service levels (`due_at`): EX-01 1 hour, EX-04 4 hours, EX-07 24 hours and EX-08 3 days, from
  the BRD's table. Where the BRD gives none: EX-02 30 minutes (the retry window), EX-10
  1 hour, the others 4 hours. A bank calendar for "business day" comes with BR-13.
- Every change is a row in `exception_changes` (RS-08: before and after status, owner, fix,
  reason, acting user and checker as bank user IDs). A status change without a reason is
  refused (REASON_REQUIRED). A repeated Idempotency-Key returns the exception as it is,
  without a second change.

- The BFF shows each exception with the fixes its type allows (BRD table) that the user's roles
  may start, asked of the policy (RS-03): EX-01 and EX-04 inquiry; EX-02 and EX-10 retry (EX-10: none
  since ADR-0049);
  EX-05 resend the webhook; EX-06 and EX-08 recall or refund; EX-07 match; EX-09 adjust the
  fee; any type: assign, resolve with a reason, write off.

## Consequences
- gateway-v1 has 47 operations (ADR-0008 counted 46).
- Removing `X-FacePal-Checker` from `updateException` is a relaxation; `oasdiff breaking`
  reports it as a warning, not an error. `WRITTEN_OFF` stays in `ExceptionUpdate` for
  compatibility and answers 409 FIX_NEEDS_APPROVAL.
- gateway-api and the policy change together (red zone; security lead signs off).
- Customers and merchants are not told from here yet (RS-09); the fixes that call the bank
  (`sendStatusInquiry`, `retryTechnicalReject`, recall, refund) get owners in later parts.
