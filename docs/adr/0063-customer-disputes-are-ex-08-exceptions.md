# ADR-0063: Customer disputes are EX-08 exceptions a person opens on a payment

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, security lead, operations lead, fraud lead, compliance lead, dashboard lead
- Stage: U (follows ADR-0028 and ADR-0050)
- Related: ADR-0026 (dashboard roles and policy), ADR-0028 (exceptions in the transaction engine),
  ADR-0030 (report figures), ADR-0039 (lakehouse), ADR-0044 (merchants), ADR-0049 (recalls);
  BRD EX-08, RP-08, RP-19, RP-29, ME-02

## Context

The BRD names EX-08 "Customer dispute": a customer reports an unauthorised payment or goods not
received. The fix is to open a case, recall within 3 days with the merchant's agreement, or
otherwise refund through the merchant. The service level is a response within 4 working hours and
a resolution within 3 business days, owned by SUP and FRM. Card scheme dispute systems are out of
scope: "the dashboard records the case and links out".

The engine already knows the EX-08 type, its 3-day due time and its alert plan (ADR-0028), and the
dashboard already offers recall and refund as its fixes. Nothing opens one: every other type is
raised by the engine, and EX-08 starts with a person. RP-29 "Complaints and disputes" (outcome and
time to close, for compliance and executives) and the dispute columns of RP-08, RP-19 and ME-02
have no data.

## Options

1. Where a dispute lives: (a) a new disputes service; (b) a new table in the dashboard BFF;
   (c) an EX-08 exception in the transaction engine, with a `disputes` row beside it for the
   dispute's own fields.
2. How many disputes per payment: (a) any number; (b) one, closed for good when resolved.
3. Which payments can be disputed: (a) any; (b) only payments that took the customer's money
   (CREDITED, FINAL or REFUNDED).
4. What the dispute records: (a) free text only; (b) a kind (unauthorised, goods not received,
   other), the channel the customer used (call centre, branch, bank app, written), a card scheme
   reference for card payments, and an outcome when closed (recalled, refunded, chargeback, not
   upheld, withdrawn).
5. Who opens one: (a) any role that can see the payment; (b) the roles that can inquire on a
   payment (OPS, SUP, FRA, FRM), one person, no checker; (c) a maker and a checker.
6. Where RP-29 comes from: (a) the lakehouse; (b) the engine, as aggregates.
7. How merchant dispute counts (RP-08, RP-19, ME-02) are found: (a) a new engine read;
   (b) the lakehouse counts exception events of EX-08 by the merchant of their payment.

## Decision

1(c), 2(b), 3(b), 4(b), 5(b), 6(b), 7(b).

- gateway-v1 gains `openDispute`: `POST /payments/{id}/disputes`, with `X-FacePal-Actor` and an
  `Idempotency-Key`. The body is `kind`, `channel`, an optional `scheme_reference` and a `note`
  (1 to 500 characters). It answers 201 with the new `ExceptionItem`.
  - A second dispute on the same payment answers 409 `DISPUTE_EXISTS`, even once the first is
    closed. The unique (payment_id, type) index of ADR-0028 enforces it.
  - A payment that did not take the customer's money answers 409 `PAYMENT_NOT_DISPUTABLE`.
  - A `scheme_reference` on an account payment answers 400. It is the case number in the card
    scheme's own system (`^[A-Za-z0-9-]{1,40}$`), never a card number.
- `ExceptionItem` gains an optional `dispute` object: kind, channel, scheme_reference, outcome and
  closed_at.
- `ExceptionUpdate` gains `outcome`. Resolving an EX-08 needs one (400 `OUTCOME_REQUIRED`), and any
  other type refuses one (400 `INVALID_REQUEST`). A write-off (applyExceptionFix, two supervisors)
  closes a dispute with no outcome; reports show it as `written_off`.
- The person who opens the dispute is recorded in the RS-08 history as the first change, and the
  note is that change's reason.
- `exception.v1` events gain `dispute_kind` and `dispute_outcome`. Both are nullable with a default
  of null, so readers on either schema read both kinds of event.
- The dashboard policy gains `open_dispute`: permission `payment.inquiry`, made by OPS, SUP, FRA or
  FRM, with no checker. Opening a case moves no money; the recall or refund that may follow keeps
  its own maker and checker. CSA has no `payment.inquiry` in the BRD matrix, so the call centre asks
  operations to open the case (docs/stages/skipped.md).
- RP-29 joins the `getReportData` enum. The engine serves it for disputes opened in the period, per
  kind, channel and outcome (`open` until closed):
  - how many were opened, and how many are closed
  - how many were closed by their due time
  - the median whole hours to close
  These are counts only, so executives can read it.
- The lakehouse counts a dispute in the month its `exception.raised` event was opened, against the
  merchant and currency of its payment (dbt `stg_disputes`, `rpt_merchant_activity`). A month
  with disputes and no statement line gets a line of its own with no money in it, so the
  statement's totals still hold. RP-08 gains `disputes`; RP-19 gains `disputes` and
  `dispute_rate` (disputes per payment, by count, four decimals, none without payments); and
  gateway-v1 `MerchantActivityLine` gains both as optional fields for ME-02. The risk level stays
  on the refund rate (ADR-0044) until the fraud lead sets dispute bands.

## Consequences

- No new service, store or role. The queue, the due time, the alert plan, the RS-08 history and
  the recall and refund fixes are all the ones EX-08 already has.
- A dispute cannot be reopened. A customer who comes back after a closed case gets a new note on
  the history, read from the closed exception; a second case on the same payment would need a new
  decision.
- No customer data enters the dispute. The note is staff text, held like every other exception
  reason, and the logs never carry it.
- The lakehouse needs no new topic; it already mirrors `facepal.exception.v1`.
- Release order: the engine first, which reads the new fields and writes the event fields; then
  gateway-api and the dashboard BFF; then the web console. An old BFF never sends `outcome`, so it
  cannot resolve an EX-08 once the engine is upgraded. Release the BFF in the same window.
