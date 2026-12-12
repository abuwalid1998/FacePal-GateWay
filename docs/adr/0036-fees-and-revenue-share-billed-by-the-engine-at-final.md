# ADR-0036: Fees and the bank's revenue share are billed by the engine when a payment becomes FINAL

Status: Accepted (stage V part 3)
Deciders: solution architect, finance lead; security lead for the contract changes
Related: ADR-0028 (exceptions), ADR-0034 (reconciliation), ADR-0035, design 4.4 and 4.5,
solution overview "Business model", BRD EX-09 and "Events", stage V

## Context
Design 4.4: a matched payment moves to `FINAL` "and the FacePal fee (0.75%–1.0% by merchant
plan) and the bank's revenue share are calculated". `FINAL` means "Reconciled and fee billed",
and the BRD's `payment.final` event carries the fee. Merchants pay the fee; the bank whose
customer paid earns a share of it; customers pay nothing (solution overview). The BRD lists
EX-09, "FacePal fee differs from the bank's fee plan", fixed by "Adjust fee record with
approval" (maker OPS, checker SUP).

A payment lives in its payer bank's cell (ADR-0016); reconciliation runs in the same cell and
tells the engine which payments matched (ADR-0034).

## Decisions

### 1. The engine bills, in the transaction that moves the payment to FINAL
`Payments.reconciled` writes one row in `payment_fees` and moves CREDITED to FINAL in the same
database transaction, so a payment is FINAL exactly when its fee is billed and `payment.final`
carries the fee. Reconciliation decides *when* (its outcomes, ADR-0034); the engine decides
*how much*, from the payment it holds.

Rejected: the reconciliation service works out fees and sends them with its outcomes (two
copies of every fee, a wider internal contract, and an EX-09 fix that would have to reach
across two services to change one number). Design 1's component table still names
`services/reconciliation` for billing; this ADR moves the calculation, not the batch.

### 2. Where the numbers come from
- **FacePal's fee plans**: `platform/billing/fee-plans.yaml`, a plan name and a rate in percent.
  Every rate must lie between 0.75 and 1.00 (the business model) or the engine refuses to
  start. The sandbox plans are `standard` 1.00, `growth` 0.90 and `volume` 0.75.
- **The merchant's plan**: `fee_plan` in FacePal's merchant record (the merchants file,
  sim/seed/data/merchants.yaml in the sandbox; BRD "Merchant ... fee plan"). A merchant without
  a known plan stops the engine from starting: no payment can reach FINAL unbillable.
- **The bank's revenue share**: `billing.revenue_share_percent` in the payer bank's tenant file,
  0 to 100, required.
- **The bank's fee plan**: `billing.merchant_plans` in the merchant's bank's tenant file, the
  plan the bank agreed with each merchant it serves. This is what EX-09 compares with.

### 3. Arithmetic
`fee = amount × rate ÷ 100` and `share = fee × revenue_share_percent ÷ 100`, in `BigDecimal`,
each rounded half-even to two places (the currency's minor unit; `Money` has two places).
FacePal keeps `fee − share`. Half-even, so a million payments rounded one at a time do not
drift one way. Never a float. Amounts are stored as decimal strings, like `payments.amount`.

### 4. EX-09
When the merchant's bank lists a different plan for the merchant, or none, the fee is billed on
FacePal's plan, the row's status is `MISMATCH` (it is `BILLED` otherwise), and EX-09 is raised on
the payment (reason `fee_plan_differs` or `fee_plan_missing`) in the same transaction. The
payment still becomes FINAL: it reconciled, and the money is where it should be.

The fix `adjust_fee` (gateway-v1 `applyExceptionFix`, maker and checker, ADR-0028) bills the
payment again on the bank's plan: rate, fee and share change, the status becomes `ADJUSTED`,
and `payment.fee_adjusted` is published with the new fee. It is refused with
`FEE_PLAN_UNKNOWN` when the bank's plan is missing or not one of FacePal's plans; the bank's
file is then wrong, and the exception is resolved or written off instead.

EX-09 is raised, like every exception, in the payment's own queue: the payer's bank
(ADR-0028). When the merchant's bank is another bank, it sees the difference in its fee
statement (part 4), not in its exceptions queue.

### 5. Events and webhooks
- `payment.final` carries `fee` (already in payment.avsc).
- `payment.fee_adjusted` is a new payment event type: a symbol added to the enum, readable by
  every consumer on the new schema (backward compatible). It carries the new `fee`.
- merchant-v1's webhook body gains an optional `fee` on `payment.final`; the engine's fact to
  the merchant API carries it. Additive. The merchant API is deployed first.
- gateway-v1 `PaymentDetail.fee` (already in the contract) is filled from `payment_fees`.

### 6. What is not billed
- Card payments: they never cross iBURAQ, so reconciliation never makes them FINAL (ADR-0035
  decision 4); card fees are the acquirer's.
- Refunds do not return the fee: it pays for a payment that happened. A refund after FINAL
  leaves the fee row as it is.
- A payment that never reaches FINAL (declined, rejected, expired, cancelled, refunded before
  reconciliation) is never billed.

### 7. Statements come from the lakehouse
A merchant is paid by customers of every bank, and their payments live in the payer banks'
cells. The merchant statement (V.4) and the fee and revenue share statements (RP-23, RP-24)
therefore read the fee events in the lakehouse (part 4), not one cell's database.

## Consequences
- One source of truth for a fee: `payment_fees`, next to the payment, written with FINAL.
- Changing a plan's rate changes the fee of payments reconciled from then on; billed rows keep
  the rate they were billed at.
- Every tenant file and merchant record must now carry billing data, or the engine does not
  start. The sandbox files carry it.
- `payment.fee_adjusted` widens the payment event enum: consumers must use the new schema before
  the engine publishes it (schema registry, backward compatibility).

## Security review
Contracts change (payment.avsc, merchant-v1, both additive), so the security lead reviews.
No account data is read or written: fee rows hold IDs, plan names, rates and amounts. Logs name
the payment ID and the status, never an amount of a named customer.
