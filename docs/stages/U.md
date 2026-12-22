# Stage U: Bank dashboard

Status: In progress. Parts 1 to 4 are built and await review. Parts 5a (Face recognition), 5b (Fraud centre), 5c (Customers), 5d (Merchants), 5e (Administration), 5f (Notifications), 5g (the money actions) and 5h (the reports, 30 of 32) are built, and disputes (ADR-0063). The BRD acceptance run, two regulatory reports and what waits on the pilot bank are still to do; see [skipped.md](skipped.md).

Goal: The console from the Bank Dashboard BRD, ready for bank staff

Depends on: L, N, S

Build: React front end and Kotlin backend-for-frontend; Keycloak sign-in; eleven roles with OPA policies; maker-checker; overview, live monitor with the transaction journey animation, transactions, face checks (scores only), fraud centre, exceptions EX- 01 to EX-10 with allowed fixes, 32 reports, integration status for PMA services, SDK and gateway; SSE live updates

Tasks:

- [x] U.1 dashboard-bff with OPA roles and maker-checker
- [x] U.2 Keycloak sign-in, eleven roles
- [ ] U.3 Modules in BRD order, one requirement ID per test (6 of 12 modules)
- [x] U.4 Live monitor with the journey animation over SSE
- [ ] U.5 Exceptions EX-01 to EX-10 with allowed fixes (EX-01, 02, 03 and 10 are raised)
- [x] U.6 Accessibility checks

Agent prompt:

```text
Read docs/design/dashboard-brd.md and contracts/openapi/gateway-v1.yaml. Build web/dashboard (React, TypeScript) and services/dashboard-bff (Kotlin). Enforce roles and maker- checker in the BFF with OPA, never in the browser. Build one module at a time in the BRD's order and turn each BRD requirement ID into a test name.
```

Done when:

- [ ] The BRD's acceptance tests pass (for the modules built so far)
- [x] an action that moves money cannot complete without a second approver
- [x] accessibility checks pass

Human review: Product owner, a pilot bank's operations and fraud teams

What was built and what changed from the plan:

Built in four parts. The decisions are ADR-0026 to ADR-0033.

- Part 1 (ADR-0026): the BFF core:
  - OpenID Connect sign-in with PKCE against the bank's Keycloak realm, with a second factor
    required (`amr`);
  - sessions that follow AD-04, a `__Host-` cookie and CSRF tokens;
  - the eleven roles and the BRD matrix as an OPA policy that fails closed;
  - maker-checker with eight action states;
  - actor and checker headers signed with ES256 through Vault Transit;
  - a hash-chained audit log that cannot be changed.
- Part 2: `services/gateway-api`, gateway-v1 inside each cell. Only the bank's dashboard client
  may call it. It verifies the signed headers against the bank's keys and the makers and
  checkers of each operation, keeps a replay store, and forwards each call to its owner.
- Part 3 (ADR-0027): reads through gateway-v1 and `web/dashboard`, a React console in English
  and Arabic: Overview, the live monitor over SSE with the journey animation, Transactions and
  the journey replay.
- Part 4:
  - exceptions in the engine with the Exceptions page and the approvals inbox (ADR-0028);
  - integration status (ADR-0029);
  - reports RP-01, 03, 04, 05, 30, 31 and 32, watermarked, hashed and kept (ADR-0030);
  - role changes through Keycloak groups, a database role that cannot change the audit log,
    SIEM forwarding and one signing key per bank (ADR-0031);
  - the pages served by the BFF with a strict CSP, migrations in a PreSync job, and one release
    per bank (ADR-0032);
  - the dashboard end to end (ADR-0033).
- End to end (`tests/e2e/dashboard_test.go`, ADR-0033), against every service:
  - Sandbox Bank B's staff sign in through `sim/signin`; without a second factor the sign-in is
    refused;
  - an operator finds a payment that was just credited, through the edge with an OAuth token,
    the cell router, gateway-api and the engine, with no customer identifier reaching the
    browser; a viewer reads it too but may not start an action;
  - one person proposes a refund and another approves it. gateway-api verifies both headers,
    signed with the bank's own Vault key, whose public half `actor-keys` wrote into the tenant
    file;
  - the audit chain verifies, and a page arrives with the security headers.

Changed from the plan:

- Refunds and recalls through the dashboard reach gateway-api and are verified there. No cell
  service takes them yet, so they end FAILED with OPERATION_NOT_AVAILABLE. A 501 is now final
  instead of being sent again (ADR-0033).
- Reports: 7 of the 32 run. The rest are listed in the catalogue but not served yet.
- Exceptions: the engine raises EX-01, EX-02, EX-03 and EX-10. EX-04 to EX-09 need stage V
  (reconciliation) and the connector's reports.

Part 5a, Face recognition (FC-01 to FC-06, ADR-0040):

- The risk engine keeps one `face_checks` row per check, in the payer's cell, written in the
  same transaction as the assessment or the refused check, so a check is listed as soon as
  the phone has its answer (FC-03). The trust engine now reports the evidence of a refused
  check as well as an accepted one: scores, rPPG pulse, camera integrity, attestation, device
  and the time of each step. There is no field for an image, a template or an embedding
  anywhere (FC-05).
- gateway-api sends `listFaceChecks`, `getFaceCheck`, `labelFaceCheck` and the new
  `getFaceCheckStats` to the risk engine.
- The BFF rebuilds each check from an allow-list. The FF classification and the fraud
  queue need `face_fraud_queue.view`, and device IDs are masked without `customer.unmasked`.
  Labels are the action `label_face_check` (FRA, FRM, CMP, no checker). The reason is kept as
  the label's note and never goes into the `face_check.labelled` event.
- `/face-checks` in the dashboard shows:
  - every check, with the FC-01 filters;
  - a detail with a step timeline that names the failing step (FC-02);
  - the face fraud queue, with counts per FF type (FC-03);
  - statistics with integer-arithmetic rates (FC-04);
  - a privacy notice on every view (FC-05);
  - the label form for the roles that may label (FC-06).

Part 5b, Fraud centre (FD-01 to FD-10, ADR-0041, ADR-0042):

- The risk engine keeps the alerts, cases (with their timeline), watchlists, rule overrides and
  proposals in each cell's own database. Alerts carry their acknowledgement and resolution
  times (P1 5 minutes and 1 hour, P2 15 minutes and 4 hours), and a check every 30 seconds
  escalates the late ones. Watchlists are matched at assessment and raise a P2
  `WATCHLIST_HIT`. Statistics use the definitions the fraud reports must share.
- The transaction engine lists the held payments and takes the hold decision (FD-03).
- gateway-v1 grew additively. `updateFraudCase` and `proposeRuleChange` carry an optional
  checker header (ADR-0042); the risk engine refuses a closing without an FRM or CMP checker,
  a reopening by anyone but FRM, and a rule change looser than FacePal's limits.
- The BFF reads every Fraud centre answer through an allow-list, behind `fraud_scores.view`.
  FPIDs and device IDs are masked, and notes withheld, without `customer.unmasked`. Each
  answer carries its `allowed_actions`.
- `/fraud` in the dashboard shows:
  - the alert queue, nearest service level first, with countdowns; an unassigned P1 pulses,
    and stays marked but still with reduced motion (FD-01);
  - the fraud score panel on an alert and on every payment in Transactions; it is absent for
    roles without the permission (FD-02);
  - held payments with the time left and Approve or Decline (FD-03);
  - cases with payments, parties, open tasks and a timeline; evidence is the bank's own
    reference and a SHA-256, never a file (FD-04);
  - case actions: block, recall and suspend on the case's unmasked parties (FD-05);
  - closing with a reason code, sent for FRM or CMP approval, and reopening for FRM (FD-06);
  - watchlists with expiries, changed on the page and sent whole (FD-07);
  - rules with FacePal's limits, and proposals checked against them before they are sent
    (FD-08);
  - statistics with integer-arithmetic rates, time to close and value saved (FD-09);
  - referral to compliance with the report draft (FD-10).

Part 5c, Customers (CU-01 to CU-06, ADR-0043):

- The FPID vault serves the profile, blocks, limits and re-enrolment requests through
  gateway-v1 (`getCustomer`, `blockCustomer`, `unblockCustomer`, `changeCustomerLimits`,
  `forceReEnrolment`). Payment methods are ID, type, label and masked reference; nothing is
  decrypted for the dashboard, and there is no card number or face data anywhere (CU-01).
- A block or a re-enrolment request makes the trust engine's device lookup answer SUSPENDED
  with a `refusal` (FACEPAL_BLOCKED or REENROLMENT_REQUIRED). The next approval is refused with
  that code, so a block holds at the gateway as soon as it is written (CU-03), and the SDKs
  have words for both (CU-06). Older trust engines read SUSPENDED and refuse all the same.
- Customer limits travel vault, trust engine, payment requests, risk engine; the lower of the
  customer's and the bank's limits applies. The vault refuses limits above the iBURAQ caps or
  the bank's product limits with 422 and a named code, and the page says which before sending
  (CU-04).
- A customer's payments and face checks are their devices' (`device_id` on `searchPayments`
  and `listFaceChecks`), so the history is what a transaction search finds (CU-05).
- The BFF masks the FPID, device and payment method IDs and withholds block notes without
  `customer.unmasked`, offers no actions then, and audits each unmasked profile. A masked
  reader opens a customer by one of their payments. Lifting a block and changing limits wait
  for an FRM; blocking and re-enrolment run at once.
- `/customers` in the dashboard shows the profile, limits beside their ceilings, payment
  methods, devices with attestation history and their last 10 face checks (CU-02), blocks with
  their reason codes, and the payment and face check history. Transactions links each payment
  to its customer, and the Fraud centre's block says "fraud suspected".

Part 5d, Merchants (ME-01 to ME-03, ADR-0044):

- The merchant API serves `listMerchants` (status and name or ID), `getMerchant`,
  `listMerchantPayments`, `suspendMerchant` and `reinstateMerchant` under `/internal/gateway`
  (migration `V4__dashboard_merchants.sql`). The settlement account is kept as its last four
  digits only; no IBAN, webhook URL or secret leaves the service.
- Suspension needs a checker (FRM) who is not the maker. From the commit the merchant's
  credentials are refused, and its waiting payment requests are cancelled with the merchant told
  (`payment.cancelled`); the worker's sweep retries a cancel that failed (ME-03). Reinstating takes
  the same permission and pair.
- The month's figures (ME-01) come from the lakehouse: `rpt_merchant_activity` is the merchant
  statement's own lines plus the refund rate by count (integer ten-thousandths) and a
  provisional risk level (low below 2 %, medium from 2 %, high from 5 %, dbt vars). A dbt test
  holds it equal to `rpt_merchant_statement`; reconciliation serves it as `listMerchantActivity`.
- The risk engine's `listFraudAlerts` takes `merchant_id`, so a merchant's page lists the bank's
  own alerts on it (ME-02).
- The BFF joins the list to the month's lines and adds the totals by currency, decimal by
  decimal, so they match the statement; without the lakehouse the list still answers
  (`activity_available: false`).
- `/merchants` in the dashboard: the month's totals and list with risk in words, one merchant's
  dossier (masked account, category, fee plan, counts that open its payment requests, refunds,
  suspensions, alerts) and its payment requests; suspend and reinstate through `ActionForm`.

Part 5e, Administration (AD-02, AD-03, AD-05, AD-07, IN-08, ADR-0045). Everything runs in the
BFF: no gateway-v1 or cell change.

- Users (`GET /api/admin/users`): the bank realm's users, 50 a page, each role with its source,
  "directory" (a realm role the bank's identity provider maps at sign-in) or "dashboard" (a
  `dashboard-<role>` group granted here). Never the email. Users appear at their first sign-in;
  the dashboard creates no accounts (AD-01). `disable_user` and `enable_user` need a second
  administrator; disabling also ends the user's Keycloak and BFF sessions. Nobody changes or
  disables their own account: the BFF now sends the target user to the policy, which also
  closes an older gap where a checker could approve a change to their own roles.
- Roles (`GET /api/admin/roles`): the BRD matrix for the eleven standard roles with what each
  family may never hold (the policy's new `matrix` decision), and the bank's clones.
  `change_custom_role` defines, changes or removes a clone; the policy's `define_role` checks it
  when proposed and again before it is stored. A clone is held through a `dashboard-<name>` group
  the bank creates in its realm; the page says when it is missing.
- Audit log (`GET /api/audit`, AD-05): newest first, by event, user and time; reading it is
  itself an entry. The page checks the chain on request (`/api/audit/verify`).
- Bank settings (`GET /api/admin/settings`, AD-07): name, time zone, currencies, business days
  and holidays, each approved change a whole new version in `bank_settings` (the app role may
  only add rows); `rollback_to` proposes an earlier version through the same approval.
- Maintenance windows (`GET /api/integrations/maintenance`, IN-08): `schedule_maintenance`
  (ENG, a second ENG approves, at most 72 hours, starting within 90 days) and
  `cancel_maintenance` (ENG, no checker). Inside a window the status answer carries
  `maintenance` beside the measured state, and the health strip raises nothing for it.
- `/administration` in the dashboard: Users, Roles, Audit log and Bank settings tabs; the
  Integrations page lists the windows and plans and ends them.

Part 5f, Notifications (NT-01 to NT-03, IN-08, ADR-0046). Made in the BFF from what it already
reads; no gateway-v1 or cell change.

- The store (`notifications`, migration `V6`): one row per notification for a user or a role,
  each in a chain (`action:<id>`, `report_run:<id>`, `fraud_alert:<id>`,
  `exception:<type>:<id>`, `integration:<service>:<since>`). The ID is a hash of what it says,
  so raising twice keeps one row. One acknowledgement counts for the role and stops the chain.
- From the BFF's own audit log, every second: an action waiting for its checkers, its
  rejection, return, expiry, success or failure for the maker, a finished report run.
- From the cell, every 2 seconds: new fraud alerts (P1 critical, P2 high, P3 normal) and their
  escalation to FRM and the head of risk; exceptions EX-01, EX-04, EX-07, EX-08 and a service
  DOWN, escalated on a clock when nobody acknowledges them (EX-01: OPS, after 5 minutes SUP, then
  iBURAQ operations; a service down: engineers and the on-call engineer, after 5 minutes the
  CIO). A service inside a maintenance window raises nothing, and fixed work closes the chain.
- `GET /api/notifications`, `/summary` and `POST /api/notifications/{id}/acknowledge`
  (Idempotency-Key, audited).
- Routes (NT-02, migration `V7`): `change_notification_routes` (ADM, a second ADM approves) keeps
  a whole table per version: for each role or contact, from which severity, which channels
  (email, SMS, chat), the bank's list or rota name and the language. Messages go to the bank's
  own relay over TLS with the bank's CA (`RELAY_URL`, Vault `relay`): an outbox row per message,
  retried with backoff. No address or phone number is kept here.
- `/notifications` in the dashboard (the menu shows the open count, asked every 3 seconds) and
  the routes in Administration's Bank settings tab.

Part 5g, the dashboard's money actions (RS-04, RS-06, RS-07, EX-02, BR-05, ADR-0047). The four
gateway-v1 money operations, which answered 501 since part 4, are served by the transaction engine.

- `sendStatusInquiry` (`POST /internal/gateway/v1/payments/{id}/inquiries`): a pacs.028 asked by a
  person, bank key `inq-<id>-m-<Idempotency-Key>`; the answer moves the payment only from SENT
  or UNKNOWN, as the engine's own inquiries do.
- `createRefundForPayment` (`POST /internal/gateway/v1/refunds`): the same refunds as the merchant
  API (ADR-0017), sent by the merchant's bank. Card payments are refused
  (CARD_REFUND_NOT_SUPPORTED), and so is a refund while a recall is open (RECALL_OPEN).
- `requestRecall` and `getRecall` (migration `V12`): a new instruction act `recall` to the payer's
  bank connector (original end-to-end ID and a reason: DUPL, FRAD, TECH, CUST, AM09). The bank sends
  camt.056 and FacePal asks again after 1, 5 and 15 minutes, then hourly, under the same key
  `rcl-<id>`. ACCR moves the payment to REFUNDED; a refusal keeps the bank's reason; no answer in 7
  days is EXPIRED. Only within 3 days of CREDITED, bank rail only, one open recall at a time, a
  maker and a different checker.
- `retryTechnicalReject` (migration `V13`, red zone): the state machine gains
  REJECTED -> SUBMITTED, once, within 30 minutes, for technical reject codes only, with keys
  `ins-<id>-r1`, `inq-<id>-r1-<n>`, `cxl-<id>-r1` and the same end-to-end ID. EX-02 is resolved
  when the retry is sent and opened again if the bank rejects it again. To make this possible
  the payer's account reference is now kept, encrypted, until the outcome is known (CREDITED,
  DECLINED, a REJECTED that cannot be retried, or the end of the window); ADR-0047 records the
  choice.
- The connector and adapters: an optional `Recaller`; an adapter without one answers a recall
  DECLINED/NARR. sim/bank and sim/iburaq carry camt.056 and camt.029, and re-send a rejected
  payment once as a new message.
- The payment's detail (`getPaymentDetail`, BFF and web): `recall_until`, `retry_until`, the
  recalls and the refunds. The dashboard shows the days left to recall, suggests a refund once
  the window has passed, shows until when a retry is possible, and lists the recalls and refunds.
- e2e: the dashboard's refund now ends DONE and the payment REFUNDED, and a recall proposed and
  approved through the dashboard is accepted by the bank and refunds the payment.

Part 5h, the remaining reports (RP-F1, ADR-0050). gateway-v1 `getReportData` is answered by the
service that holds each report's data; gateway-api routes the report paths one by one, and anything
it does not name stays with the transaction engine (which answers 404 for a report it lacks).

- Transaction engine: RP-02 (hourly volume and the busiest minute against the bank's rate limit),
  RP-06 (exception resolution by resolver), RP-07 (channel and funding mix; the channel now comes
  with the hand-over from payment requests, migration `V14`) and RP-25 (recalls and refunds, with
  the dashboard refund's checker).
- Risk engine (`api/Reports.kt`): face reports RP-09, RP-10, RP-11 and RP-13; fraud reports RP-14
  (alerts by age), RP-15 (case register, parties counted), RP-16 (losses and value saved, each
  payment once), RP-17 (false positives per reason), RP-18 (watchlist with hits, IDs masked),
  RP-20 (rule changes, never the justification) and RP-28 (regulatory: limit declines and
  breaches). For RP-28 each assessment now keeps the limits it applied and the day's total (`V8`).
- FPID vault: RP-12 (enrolments, devices added and re-enrolments per week).
- Lakehouse, through the reconciliation service: RP-08 (merchant activity) and RP-19 (merchant
  risk), from `rpt_merchant_activity`, so they agree with the merchant statement and the Merchants
  page. Periods are checked by `ReportPeriod` in service-kit, shared by the Kotlin owners.
- BFF and web: the definitions and columns, labels in English and Arabic, and formats; the e2e test
  runs every available report through its owner.

Part 5, still to build and noted in [skipped.md](skipped.md) with where to start:

- What part 5g left out (recalls in iBURAQ's reconciliation file, card recalls). EX-10 offers no
  retry since ADR-0049; EX-02's retry is to be confirmed with the pilot bank.
- RP-26 (Financial Follow-Up Unit) and RP-27 (PMA activity return), which wait on the
  regulators' formats.
- The BRD acceptance run with a pilot bank's operations and fraud teams.

Disputes (EX-08, RP-29, ME-02, ADR-0063):

- A dispute is an EX-08 exception a person opens on a payment that took the customer's money
  (CREDITED, FINAL or REFUNDED): gateway-v1 `openDispute` with its kind (unauthorised, goods not
  received, other), the channel it came in by, a card scheme case number on card payments only,
  and a note that stays in the history. One per payment, ever. OPS, SUP, FRA and FRM open it
  from the payment's detail; it is worked in the Exceptions queue like any exception, and
  resolving it needs an outcome (recalled, refunded, chargeback, not upheld, withdrawn).
- The engine keeps the case in `disputes` (`V16`) and puts the kind and the outcome, never the
  note, on `exception.v1`. It serves RP-29: disputes opened in the period per kind, channel and
  outcome, how many closed, closed by their due time and the median hours to close.
- The lakehouse counts disputes per merchant and month (`stg_disputes`, `rpt_merchant_activity`):
  RP-08 gains the count, RP-19 the count and the rate, and the Merchants page shows both in the
  merchant's month and the count in the totals.

## Files, columns and unmasked views (ADR-0080)

- Transactions: a column chooser (TX-02) and the list as CSV or Excel (TX-08), masked like the page.
- `data.export` is now needed for every file, and one above the bank's row limit (10,000 unless the
  bank changes it) needs a supervisor or a fraud manager first (BR-11, action `export_data`).
- A user who opens more unmasked customer data in a day than the bank's limit is named to the
  supervisors (BR-10).
- Notes on a payment with at most one PDF or text file each (TX-07, ADR-0081), for the roles that
  see the customer unmasked. The author corrects a note for 15 minutes; then the database fixes it.
