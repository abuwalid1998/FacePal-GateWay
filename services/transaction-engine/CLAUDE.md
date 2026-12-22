# services/transaction-engine

The transaction engine (design 4.5, ADR-0006, ADR-0016): runs every approved payment once,
through the state machine, to a defined end. `GET /v1/payments/{paymentId}` (payer or merchant
bank), `POST /internal/v1/payments` (hand-off from payment requests), `POST /v1/bank-results`
(payment-v1 `submitBankResult` from a bank's connector, only from the bank that was instructed)
and `POST /internal/v1/bank-results` (the simulator's callback, `bank-mode: sim`).
The dashboard's reads (ADR-0027) are `gateway/GatewayReads.kt` under `/internal/gateway/v1/`
(`searchPayments`, `getPaymentDetail`, `getPaymentJourney`, `getStats`), reached only through
gateway-api, for the payer's bank only. `searchPayments` takes `device_id` (up to 20): a
customer's payments are their devices' (CU-05, ADR-0043). Read-only: the journey is derived from
`payment_transitions`; never return the account reference.
- Exceptions (ADR-0028, `exceptions/Exceptions.kt`): raised only through `Payments.raiseException`,
  inside the payment's transaction, once per payment and type (EX-01, EX-02, EX-03, EX-07, EX-10 so
  far). EX-08 is the one a person opens (ADR-0063): gateway-v1 `openDispute`
  (`Payments.openDispute`, `disputes` table, CREDITED, FINAL or REFUNDED only, one per payment
  ever, a scheme case number on card payments only); resolving it needs an `outcome`, and the
  events carry `dispute_kind` and `dispute_outcome`, never the note. gateway-v1 `listExceptions`, `updateException` (maker) and `applyExceptionFix` (maker
  and checker, from `X-FacePal-Actor-*` and `X-FacePal-Checker-*`, which gateway-api sets after
  verifying the signed headers). Every change is a row in `exception_changes` (RS-08) and an
  `exception.updated` event (status and owner, never the reason; ADR-0038).

- Integration status (ADR-0029, `integrations/`): every 30 seconds (where the worker runs) the
  `IntegrationMonitor` pings each bank connector's `connector.health_url` (tenant file, or
  CONNECTOR_HEALTH_URLS; the simulator's `/healthz` in sim mode) and works out iBURAQ's state
  from the pacs.002 answers in `payment_transitions` (card payments excluded). States live in
  `integration_status`, incidents in `integration_incidents` (IN-03); gateway-v1
  `getIntegrationStatus` reads them. Codes and numbers only.
- Reports (ADR-0030, ADR-0050, `reports/Reports.kt`): gateway-v1 `getReportData` serves RP-01
  to 07, 25 and 30 as aggregates worked out in SQL, for the payer's bank; every cell a string
  (counts, decimal amounts, 4-decimal rates) or null, never a customer field. Days are counted in
  the request's `time_zone`. The BFF adds the watermark and keeps the file. RP-02's capacity is
  the bank's `rate_limits.per_second` (tenant file); RP-07's channel comes with the hand-over
  (`payments.channel`, null before ADR-0050); RP-25 counts a refund's checker; RP-29 counts disputes per kind, channel and outcome
  (`refunds.checker_sub`, dashboard refunds only). Hand-overs are read strictly: deploy this
  engine before payment requests when the hand-over gains a field.
- Risk (stage S, ADR-0024): a hand-over carries the risk verdict. HOLD waits in HELD until the
  payer's bank decides (`POST /internal/v1/payments/{id}/hold-decisions`, release or decline)
  or the hold runs out (HOLD_EXPIRED, at most 15 minutes); DECLINE is recorded as
  CREATED -> DECLINED and the bank is never asked. The Fraud centre (ADR-0041) reads the same
  queue through gateway-v1 `listHeldPayments` (ending soonest first) and decides through
  `decideHold` (`POST /internal/gateway/v1/fraud/holds/{id}/decision`, signed acting user and
  Idempotency-Key), which calls the same `Payments.decideHold`; the note is never stored here.
- Cards (stage T, ADR-0025): a payment whose source is a `ctr_` card reference is fixed to the
  card rail at hand-over (`payments.rail`). Its instruction goes to the token service
  (`TokenServiceRail`), which answers like a bank; CREDITED arrives on
  `POST /internal/v1/card-results` (card payments only). The state machine is unchanged. Card
  refunds are refused with `CARD_REFUND_NOT_SUPPORTED` until acquirer refunds exist.
- Reconciliation (ADR-0034, `reconciliation/ReconciliationRecords.kt`): in-cell, for the
  reconciliation service only. `GET /internal/v1/reconciliation/records` streams a bank's
  account payments (card payments never cross iBURAQ, ADR-0035) and the refunds it sent as CSV
  (IDs, amounts, codes); `POST /internal/v1/reconciliation/outcomes` moves matched payments CREDITED to FINAL
  (`Payments.reconciled`, `payment.final`) and raises EX-07 for breaks
  (`Payments.reconciliationBreak`, the break kind as the reason). Both are repeat-safe and only
  touch the named bank's payments.
- Billing (ADR-0036, `billing/`): `Payments.reconciled` bills the payment in the transaction that
  makes it FINAL: one `payment_fees` row (merchant's plan from the merchants file, rate from
  platform/billing/fee-plans.yaml, the payer's bank's `billing.revenue_share_percent`), and
  `payment.final` and the merchant's fact carry the fee. `BigDecimal`, half-even to the cent.
  A plan the merchant's bank (`billing.merchant_plans`) lists differently or not at all raises
  EX-09; the fix `adjust_fee` re-bills on the bank's plan (`Payments.adjustFee`,
  `payment.fee_adjusted`). The engine does not start without fee plans and billing terms.
  Both events carry the whole bill (plan, rate, status, the bank's plan, share, merchant's
  bank; ADR-0038) for the statements in the lakehouse; other payment events leave it null.
- The dashboard's money actions (ADR-0047, `api/GatewayController.kt`), each with the signed
  maker (and checker) from gateway-api and an Idempotency-Key:
  `sendStatusInquiry` (`Payments.manualInquiry`, key `inq-<id>-m-<idem>`),
  `createRefundForPayment` (the merchant-API refunds of ADR-0017; RECALL_OPEN while a recall
  is open), `requestRecall` and `getRecall` (`recalls/Recalls.kt`, table `recalls`: act
  `recall`, key `rcl-<recall id>`, asked again after 1, 5, 15 minutes then hourly, EXPIRED after
  7 days; ACCR refunds the payment through `Payments.refunded`; only within 3 days of CREDITED,
  bank rail, one open at a time) and `retryTechnicalReject` (`Payments.retry`: REJECTED ->
  SUBMITTED once, within 30 minutes, technical codes, bank rail; keys `ins-<id>-r1`,
  `inq-<id>-r1-<n>`, `cxl-<id>-r1`; EX-02 resolved when sent, reopened on a second reject).
  Recall and retry refuse a missing checker (CHECKER_REQUIRED) or one who is the maker
  (SAME_PERSON). `getPaymentDetail` carries `recall_until`, `retry_until`, the recalls and the
  refunds. Notes stay in the BFF's audit log.
- `state/Transitions.kt` is the single source of truth for states, transitions and timeouts.
  `TransitionsTest` checks it against the table in docs/design/solution-design.md 4.5, so a
  change to one without the other fails. Red zone: solution architect and security lead.
- Every transition goes through `Payments.transition`: table check, audit row and outbox event
  in one database transaction. Never update `payments.status` anywhere else.
- Bank calls run outside transactions with fixed keys (`ins-`, `inq-<n>-`, `cxl-`); an answer is
  applied only if the payment is still in the state that made the call.
- Never decline a payment the bank may have sent: an unanswered instruction is cancelled, and
  only a confirmed cancellation declines it.
- Bank calls (`bank-mode: connector`, ADR-0019) are ES256 instructions signed with
  `instruction-key-1` in the HSM and sent over mTLS to the bank's connector: a new `jti` each
  time, the fixed key in `idempotency_key`. Only 2xx and 404 say anything about the money.
- The debtor account is a token, encrypted (Transit key `transaction-engine`, context = payment
  ID) and cleared once the outcome is known: CREDITED, DECLINED, a REJECTED that cannot be
  retried, or the end of a technical reject's 30-minute retry window (ADR-0047). No IBANs,
  references or signatures in events or logs.
- The message trail (ADR-0075) is asked of the bank on each read and never stored or logged. The
  signed approval (ADR-0076) is stored only encrypted, in `payment_approvals`, and never leaves the
  engine except to the trust engine, which checks it again.
- Integration settings (ADR-0077): `integrations/IntegrationFields.kt` is the only list of fields
  and rules; the dashboard draws its form from it. Values are references, never secrets, and
  FacePal never resolves one. Mark a field `applied` only when the code uses it.

Commands: `./gradlew :services:transaction-engine:test` (PostgreSQL and a dev Vault; set
`VAULT_BIN` if `vault` is not on PATH; `CHAOS_SEED=n` replays a chaos run). `make e2e` runs
milestone 1 against every service as a local process. `scaleTest` (`-Pengine.scale.payments=n`,
`-Pengine.scale.parallel=n`) times the reconciliation export and outcomes for a day of payments
(`ReconciliationScaleTest`; weekly in `.github/workflows/scale.yml`).
