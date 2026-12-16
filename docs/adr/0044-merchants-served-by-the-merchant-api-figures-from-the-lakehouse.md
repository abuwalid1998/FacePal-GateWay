# ADR-0044: The merchant API serves Merchants; their figures come from the lakehouse

Status: Accepted (stage U part 5d)
Deciders: security lead (contracts, gateway-api, dashboard policy), fraud lead (risk level,
suspension), head of operations, finance lead (figures against the merchant statement)
Related: ADR-0017 (merchant API), ADR-0026 (gateway-v1, maker-checker), ADR-0036 (fees),
ADR-0038 and ADR-0039 (lakehouse, reports through gateway-v1), ADR-0041 (Fraud centre),
ADR-0043 (Customers, the pattern followed), BRD "Merchants (ME)"

## Context
gateway-v1 has had `listMerchants`, `getMerchant`, `suspendMerchant` and `reinstateMerchant`
since stage U part 1, but nothing serves them (501). The BRD asks for:

- ME-01 the merchants that receive FacePal payments into the bank's accounts, with volume, value,
  refund rate and risk level; totals match the merchant settlement report;
- ME-02 a merchant's account, category, onboarding date, fee plan, recent payments, refunds,
  disputes and fraud alerts, every count linking to a filtered payment list;
- ME-03 suspend or reinstate a merchant, with approval; a suspension blocks new payments within
  5 seconds.

A merchant's payments run in the payer bank's cell, so the merchant's bank holds none of them in
its transaction engine; its cell has the merchant API, which keeps every request its merchants
made and the engine's facts about them. The merchant statement (`rpt_merchant_statement`, stage V)
is built each morning in the lakehouse from every cell's events. Nothing defines a merchant's
risk level, and no dispute is recorded anywhere yet.

## Options considered
1. Owner of the merchant reads and of suspension: (a) the merchant API, which holds the registry
   and already refuses a suspended merchant's credentials; (b) a new merchant service.
2. Where volume, value and refunds come from: (a) the merchant API's own requests; (b) the
   lakehouse, from the same events and rules as the merchant statement, served by the
   reconciliation service as RP-21 to RP-24 are (ADR-0039); (c) both: the lakehouse for the
   month's figures, the merchant API for the recent payments.
3. The risk level: (a) from the risk engine's alerts and watchlist, which see only the payer
   bank's own cell; (b) from the refund rate in the lakehouse, across every cell, with bands the
   fraud lead sets; (c) left out until a rule exists.
4. What a suspension does to requests already waiting for approval: (a) nothing, they may still be
   approved within their 120 seconds; (b) cancel them through the payment request service, as the
   merchant's own cancel does.
5. Who reinstates: the BRD's matrix names one permission, "Suspend merchant" (FRA and CMP make,
   FRM approves), and ME-03 says "suspend or reinstate ... with approval".
6. "Every count links to the filtered transaction list": the bank's Transactions list shows only
   payments its own customers made, so a merchant's counts cannot point there.

## Decision
1. **(a) The merchant API.** It serves `listMerchants`, `getMerchant`, the new
   `listMerchantPayments`, `suspendMerchant` and `reinstateMerchant` under
   `/internal/gateway/v1/merchants`, for the merchants of the bank in `X-FacePal-Tenant` only.
   The registry gains the category code, fee plan, onboarding date and the account's last four
   characters from the merchants file (never the IBAN), and a `merchant_suspensions` table.
   The detail carries the payment counts of the last 30 days by status and the last 20 refunds,
   which the merchant API now records from the engine's `REFUND_CREATED` facts.
2. **(c) Both.** The new gateway-v1 `listMerchantActivity` (`GET /merchant-activity?month=`) is
   served by the reconciliation service from a new model `rpt_merchant_activity`: the statement's
   own lines (`fct_payment_bills` and the refund events) for the bank's merchants and the month,
   with the refund rate. Its totals equal `rpt_merchant_statement` by construction, and dbt tests
   say so. Like RP-21 to RP-24 it is as of the morning's build (`generated_at`). The recent
   payments come from the merchant API, current to the second.
3. **(b) The refund rate in the lakehouse, by count, for the month**: low below 2 %, medium from
   2 %, high from 5 % (dbt variables `merchant_risk_medium_from` and `merchant_risk_high_from`).
   These bands are provisional until the fraud lead confirms them; RP-19 (merchant risk) must use
   the same model. Disputes and confirmed fraud join the rule when they reach the lakehouse.
4. **(b) Cancel them.** In the transaction that suspends, the merchant's waiting requests are
   cancelled at the payment request service and closed with the `payment.cancelled` webhook; new
   requests are refused 403 `MERCHANT_SUSPENDED` from the next call. Payments already approved
   run to their end: suspension stops new money, it never reverses money.
5. **The same permission and pair.** `reinstate_merchant` is a new dashboard action on
   `merchant.suspend`: FRA or CMP make, FRM approves, within 24 hours, as `suspend_merchant`.
   The merchant API refuses either without a checker who is not the maker. The BRD matrix is
   unchanged.
6. **The merchant's own payment list.** The Merchants page lists the merchant's payments from the
   merchant API, filtered by status and dates; every count links there. A payment made by one of
   the bank's own customers still opens in Transactions.
7. Fraud alerts on the detail are the bank's cell's own (`listFraudAlerts` gains a `merchant_id`
   filter), shown to roles with `fraud_scores.view`. Alerts raised in other banks' cells are not
   visible to the merchant's bank.

## Consequences
- ME-03 holds at once: the merchant API reads the status on every call and nothing caches it.
- The month's figures lag by up to a day; the page says "Figures as of" the build, as reports do.
- Merchant data is not customer data: nothing is masked, but no account number, IBAN, webhook
  secret or credential leaves the merchant API, and payments carry no customer field.
- Disputes (ME-02) are not shown: there is no dispute record yet. Recorded in docs/stages/skipped.md.
- Contracts change additively (oasdiff clean): `Merchant` gains fields, `Suspension` gains who
  made, approved and lifted it, `listMerchants` takes `status` and `q`, two operations are new
  (`listMerchantPayments`, `listMerchantActivity`), and `listFraudAlerts` takes `merchant_id`.
- Every gateway-v1 operation that carries an acting user now has a dashboard role; the gateway
  still refuses one that has none (OPERATION_NOT_PERMITTED), tested with a rig that removes them.
