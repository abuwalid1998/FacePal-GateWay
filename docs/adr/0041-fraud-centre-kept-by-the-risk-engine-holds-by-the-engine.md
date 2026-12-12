# ADR-0041: The Fraud centre is kept by the risk engine; held payments stay with the engine

Status: Accepted (stage U part 5b)
Deciders: solution architect, fraud lead, ML lead, security lead (contracts, gateway-api)
Related: ADR-0023 and ADR-0024 (risk engine, bands, FF codes), ADR-0026 (gateway-v1, the BFF,
maker-checker), ADR-0033 (501 for operations without an owner), ADR-0040 (face checks), BRD
"Fraud centre requirements" FD-01 to FD-10, "Service levels", "Users, roles and permissions"

## Context
gateway-v1 has had the Fraud centre's operations since stage C, but nothing serves them:
`getPaymentRisk`, `listFraudAlerts`, `updateFraudAlert`, `decideHold`, `createFraudCase`,
`getFraudCase`, `updateFraudCase`, `getWatchlists`, `putWatchlists`, `listFraudRules` and
`proposeRuleChange` all answer 501. The risk engine already scores every payment, keeps every
assessment (`risk_assessments`) and writes `FRAUD_ALERT_RAISED` (P1 for Critical, P2 for High
and for repeated failed checks), but keeps no alert. The transaction engine holds High-band
payments and takes the bank's decision (`/internal/v1/payments/{id}/hold-decisions`); a hold
nobody decides declines at its end (BR-06).

The stage C schemas are too thin for the BRD: alerts have no type, service level or outcome;
cases cannot be listed and hold no parties, timeline, notes, tasks or evidence; watchlists have
no expiry; rule thresholds are numbers, which money must never be; nothing gives fraud
statistics (FD-09) or a suspicious transaction report draft (FD-10). There is no list of held
payments (FD-03). CI refuses a breaking change to a contract (`contracts.sh breaking`).

## Options considered
1. Who keeps alerts, cases, watchlists, rules and statistics: (a) a new fraud case service;
   (b) the risk engine; (c) the BFF.
2. Who lists and decides held payments: (a) the risk engine, from its assessments; (b) the
   transaction engine, which owns the payment's state.
3. How the schemas grow: (a) replace them (breaking); (b) add members and values, keep the old
   ones as deprecated.
4. Case evidence files: (a) stored by FacePal; (b) kept in the bank's own document store,
   FacePal keeps a reference and the file's SHA-256.
5. Rule changes: (a) a proposal changes the bank's settings at once; (b) the change runs only
   after a fraud manager approves it in the dashboard (maker-checker), bank-level settings then
   take effect within FacePal's limits, and model-level settings wait for FacePal.
6. Which watchlists the risk engine matches: device, FPID, merchant and account.

## Decision
- **1(b).** The risk engine runs in the payer's cell next to the bank's payments, raises the
  alerts, and needs the outcomes (fraud or genuine) as training labels, as with ADR-0040. A
  new service (a) would add a database and a deployment per cell for data that is read with
  the assessments. The BFF (c) is outside the cells (ADR-0032) and must hold no customer data.
- **2(b).** Only the transaction engine knows whether a payment is still held. New
  `listHeldPayments` (`GET /fraud/holds`, newest first, with `hold_until`) and `decideHold` go
  to the engine under `/internal/gateway`, alongside the stage S route. The browser counts the
  time left from `hold_until`; the engine declines at the end and records why (FD-03).
- **3(b).** Every change to gateway-v1 is additive:
  - **Alerts.** `FraudAlert` gains `type` (`RISK_HIGH`, `RISK_CRITICAL`, `FACE_CHECKS_REPEATED`,
    `WATCHLIST_HIT`), score and band, FF code, amount, acknowledgement and resolution due
    times, `escalated_at`, `closed_at`, `case_id`.
  - **Alert statuses.** The BRD's statuses are added: `NEW`, `IN_REVIEW`, `ESCALATED`,
    `CLOSED_FRAUD` and `CLOSED_GENUINE`. The old `ASSIGNED` and `CLOSED` stay in the enum,
    are deprecated and are never sent. In an update, `ASSIGNED` means `IN_REVIEW`; `CLOSED` is
    refused because it does not say which outcome.
  - **Thresholds.** Rule thresholds and proposals gain `value`, a decimal string with a unit
    (and a currency for amounts); `threshold` and `proposed_threshold` are deprecated.
    `proposeRuleChange` takes its own request schema (`RuleProposalCreate`), so that the
    proposal it answers keeps `proposed_threshold`. For an amount that number is given in
    minor units, an integer, never a fraction.
  - **New operations.** `listFraudCases`, `addFraudCaseEntry` (notes, tasks, evidence, linked
    payments and parties), `referFraudCase` (FD-10, the report draft) and
    `getFraudStats` (FD-09).
- **Service levels** (BRD table). A P1 alert must be acknowledged within 5 minutes and resolved
  within 1 hour, a P2 within 15 minutes and 4 hours. Taking an alert (`IN_REVIEW` with an
  assignee) acknowledges it. A P1 not acknowledged in time becomes `ESCALATED` (to FRM, then
  the head of risk); so does any alert past its resolution time.
  - The risk engine checks every 30 seconds and writes `FRAUD_ALERT_ESCALATED`.
  - The dashboard makes unassigned P1 alerts flash.
  - P2's "working hours" use the clock until the bank calendar (BR-13) is built.
- **Cases** (FD-04 to FD-06).
  - A case holds 1 to 500 payments and the customers (FPID), devices and merchants linked to
    them, a timeline, notes, tasks and evidence references.
  - Statuses: `OPEN`, `INVESTIGATING`, `CONFIRMED_FRAUD` (closed as fraud) and `CLOSED`, with a
    closure reason code.
  - Closing as fraud is the existing action `close_case_as_fraud`: FRA proposes and FRM or CMP
    approves, so gateway-api requires the checker header.
  - Reopening is a new action, `reopen_case`. Only FRM may do it, and the risk engine also
    checks that the actor's role is FRM.
  - The case actions in FD-05 are the existing actions (`block_customer`, `request_recall`,
    `suspend_merchant`) plus `refer_case_to_compliance`. Any of them whose owning service does
    not exist yet answers 501, as before (ADR-0033).
- **4(b).** Banks keep investigation files under their own retention rules. FacePal holds no
  customer documents. An evidence entry is a name, a reference in the bank's store and a
  SHA-256.
- **5(b).** A proposal has no effect until it is approved (FD-08). `propose_rule_change` has
  FRA and FRM as makers and FRM as checker, so the risk engine receives a proposal only once it
  is approved.
  - Bank-level settings take effect at once. These are rule points and thresholds, limits and
    the hold time. They are checked against FacePal's limits with the same rules as the tenant
    file (ADR-0023), and a change looser than FacePal allows is refused.
  - Model-level settings wait as `AWAITING_FACEPAL` until FacePal confirms them. These are the
    band edges and the model version.
- **6.** The risk engine matches device, FPID and merchant watchlists at assessment and raises
  a P2 `WATCHLIST_HIT` on the next use (FD-07). It never sees an account. Account entries are
  not accepted yet; they need the connector to report the debited account (noted in
  `docs/stages/skipped.md`). An entry may carry an expiry; an expired entry is ignored.
- **Statistics** (FD-09, and RP-14 to RP-16 must use the same definitions):
  - alerts by type and priority;
  - the true positive rate is alerts closed as fraud out of all closed alerts; the false
    positive rate is the rest;
  - value saved is the amount of the payments on alerts closed as fraud that FacePal stopped
    (declined, or held and not released), per currency;
  - time to close is the median from raised to closed.
- **Report draft** (FD-10). Referring a case to compliance marks it referred and answers a
  draft: every payment in the case (ID, time, amount, merchant), every party, and the timeline.
  The draft is built from the risk engine's own records, so it holds no name or account.
- **Roles**:
  - Alerts, cases, entries and watchlists need `fraud_alerts.work` (FRA, FRM, CMP). As actions,
    `update_fraud_alert`, `create_fraud_case`, `add_case_entry`, `refer_case_to_compliance` and
    `update_watchlists` have no checker.
  - The hold decision `decide_hold` already exists. `update_fraud_case` for non-closing changes
    has no checker.
  - The scores and reasons (`getPaymentRisk`, FD-02) need `fraud_scores.view` and are hidden in
    exports for everyone else.

## Consequences
- The risk engine gains tables for alerts, cases (with entries), watchlists, rule overrides and
  proposals, in each cell's own database. Alert and case notes are kept there and never
  written to events or logs, because they may name the customer.
- gateway-api sends the Fraud centre's operations to the risk engine, and `listHeldPayments`
  and `decideHold` to the transaction engine. The BFF reads them through the allow-lists, as
  with face checks.
- `FRAUD_ALERT_RAISED` events now carry the alert ID that the list shows. Consumers of the
  older event see new optional fields only.
- Account watchlists, the bank calendar for P2 service levels, and the services behind
  `block_customer`, `request_recall` and `suspend_merchant` are left for later parts.
