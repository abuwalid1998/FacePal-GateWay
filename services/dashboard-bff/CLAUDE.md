# services/dashboard-bff (red zone parts: `policy/`, `signing/`)

The bank dashboard's backend-for-frontend (stage U, ADR-0026). One per bank, outside the cells
(ADR-0032); the browser talks only to it, and it talks to the FacePal Gateway (gateway-v1)
through the edge as an OAuth client. Roles and maker-checker are decided here, never in the browser.

- `auth/`: OpenID Connect code flow with PKCE against the bank's Keycloak realm
  (`platform/security/keycloak/realm-bank-<tenant>.json`). The ID token must show a second
  factor in `amr` (MFA_REQUIRED otherwise). Sessions (AD-04): 15 minutes idle, 8 hours at most,
  one per user; `__Host-` cookie, HttpOnly, Secure, SameSite=Strict; the table stores only the
  token's SHA-256. Writes also need `X-CSRF-Token` (from `GET /api/me`).
- `policy/` (folder at the service root): the OPA sidecar's bundle. `data.json` is the BRD
  permission matrix, approval rules and role families; `dashboard.rego` reads it;
  `dashboard_test.rego` holds an independent copy of the BRD matrix. `policy/Policy.kt` asks
  OPA before every read and action and **fails closed** (POLICY_UNAVAILABLE).
- `actions/`: maker-checker. `Catalog` maps each action to its gateway-v1 operation and checks
  parameters; `Actions` keeps PENDING / EXECUTING / DONE / FAILED / REJECTED / RETURNED /
  CANCELLED / EXPIRED. The action ID comes from the maker's Idempotency-Key and is the
  Idempotency-Key sent to the gateway; a stuck EXECUTING action is sent again with the same key
  (no answer, 429 or a 5xx; a 501 OPERATION_NOT_AVAILABLE fails it at once, ADR-0033).
- `signing/`: `X-FacePal-Actor` and `X-FacePal-Checker`, ES256 through the bank's own Vault
  Transit key `dashboard-bff-<tenant>` (ecdsa-p256, not exportable), 60 seconds, unique `jti`;
  the checker header binds the action ID and the SHA-256 of the exact body. The public halves
  reach the bank's tenant file with `libs/go/actor/cmd/actor-keys` (ADR-0031).
- `audit/`: append-only `audit_log` (a trigger refuses UPDATE, DELETE, TRUNCATE), hash chained;
  `GET /api/audit/verify` recomputes it. Entries hold IDs and codes, never customer data.
  The pods log in as a member of the app role (`dashboard_bff_<tenant>_app`, Flyway placeholder
  `app_role`), which may only SELECT and INSERT on `audit_log`; only the migration login owns
  the schema (ADR-0031). Every new table needs its grant to `${app_role}` in its migration
  (`AppRoleTest`). `SiemForwarder` sends each entry to the bank's SIEM as RFC 5424 syslog over
  TLS every 5 seconds, at least once, from `siem_cursor` (AD-06); `dashboard_siem_lag_seconds`.
- `admin/` (ADR-0031): `change_user_roles` runs here, not through the gateway. Once a second
  administrator approves, `UserRoles` adds or removes the user's `dashboard-<role>` groups in
  the bank's Keycloak realm (client `dashboard-bff-admin`, service account only) and ends their
  sessions; nobody changes their own roles. Roles from the bank's directory change at the bank.
  The same folder runs the other Administration actions (ADR-0045), each a `DashboardAction`
  (`names`, `check`, `execute`) that `Actions` dispatches to once approved: `Users`
  (`disable_user`, `enable_user`; disabling ends the Keycloak and BFF sessions), `Roles`
  (`change_custom_role`; the policy's `define_role` is asked again before it is stored),
  `Settings` (`change_bank_settings`, each change a whole new version in `bank_settings`;
  `rollback_to` an earlier one) and `Maintenance` (`schedule_maintenance`, `cancel_maintenance`
  in `maintenance_windows`, migration `V5`). The policy gets the target user, so nobody acts
  on their own account. `AuditReads` serves the audit log and audits each read.
- `notify/` (ADR-0046): notifications made here. `AuditNotifier` tails `audit_log` every second
  (approvals, outcomes, finished reports); `CellNotifier` reads fraud alerts, exceptions and
  integration status every 2 seconds and escalates unacknowledged chains (`PLANS`), skipping a
  service inside a maintenance window. `Notifications` stores them (`notifications`, migration
  `V6`; the ID is a hash, so raising twice keeps one row). `Routes` is the action
  `change_notification_routes` (versions in `notification_routes`, `V7`); `BankRelay` posts
  role notifications to the bank's relay (`RELAY_URL`, CA in `RELAY_CA_FILE`) from the
  `notification_deliveries` outbox. Never keep an address or phone number: a route names the
  bank's list or rota.
- Files (ADR-0080): `reports/PaymentExport` makes the Transactions list as CSV or Excel while the
  user waits and keeps nothing. Every file, reports included, needs `data.export`; above the bank's
  `export_approval_rows` it also needs an approved `export_data` action (`ExportApprovals`).
  `notify/UnmaskedViews` names a user over `unmasked_views_per_day` to the supervisors (BR-10).
- `notes/PaymentNotes` (TX-07, ADR-0081): notes and one PDF or text file each, for roles with
  `customer.unmasked`; the author corrects for 15 minutes, which a trigger in `V12` enforces too.
- `web/` and deployment (ADR-0032): the BFF serves web/dashboard's built pages from its own
  origin (`DASHBOARD_STATIC_DIR`, set in the image): `/assets/**` cached for a year, any other
  page path answers `index.html`. `SecurityHeaders` sets the headers in
  `src/main/resources/security-headers.json` (strict CSP, HSTS, no framing, no referrer) on
  every response; the dashboard's browser tests serve the same file and fail on any CSP
  violation. `FACEPAL_MIGRATE_ONLY=true` runs the migrations and exits (`Migrate.kt`): the
  chart's Argo CD PreSync job, as Vault role `dashboard-bff-<id>-migrate`; the pods run with
  Flyway off as `dashboard-bff-<id>`. One release per bank in namespace `dashboard-<id>`
  (`platform/charts/dashboard-bff`, ApplicationSet `dashboards`, images and the bank's SIEM in
  `deploy-bank/`), reached at `<id>.dashboard.<domain>` through the edge's `dashboards`
  listener. The OPA sidecar is its own signed image (`policy/Dockerfile`).

API (the dashboard's own, not a contract: only `web/dashboard` calls it): `GET /auth/login`,
`GET /auth/callback`, `POST /auth/logout`, `GET /api/me`, `POST /api/actions`,
`GET /api/actions[?status=]`, `GET /api/actions/{id}`, `POST /api/actions/{id}/approve|reject|return|cancel`,
`POST /api/actions/approve-bulk` (at most 50), `GET /api/audit/verify`.
`GET /api/actions` marks each PENDING item `may_decide` (asked of the policy; never for your own), so the
approvals inbox lists only what the reader may approve; the BFF still checks again on approve.
Reads (`reads/`, ADR-0027): `GET /api/stats`, `GET /api/payments`, `GET /api/payments/{id}`,
`GET /api/payments/{id}/journey`. Each asks the policy first, passes an allow-listed query to
gateway-v1 and rebuilds the answer from an allow-list of fields: customer identifiers masked for
a masked view, `risk_band` only with `fraud_scores`. Unmasked views are audited (BR-10).
A payment's detail also carries `recall_until`, `retry_until` and its recalls and refunds
(ADR-0047), each object through its own allow-list; refund amounts stay decimal strings.
`GET /api/exceptions` (RS-02, RS-03, ADR-0028) adds to each item the fixes its type allows
that the user's roles may start (`allowed_actions`, asked of the policy); the fixes themselves
are actions (`update_exception`, `match_reconciliation`, `adjust_fee`, `write_off_exception`).
EX-08 disputes (ADR-0063): `open_dispute` (OPS, SUP, FRA, FRM; no checker) is offered in a
payment's `allowed_actions` while it is CREDITED, FINAL or REFUNDED; an exception keeps its
`dispute` (kind, channel, scheme case number, outcome); `update_exception` to RESOLVED on an EX-08
needs `outcome`. RP-29 comes from the engine; merchant lines and totals carry `disputes`.
`GET /api/integrations/status` (IN-01, ADR-0029) puts first a `gateway` entry measured from the
BFF's own gateway calls (`reads/GatewayHealth.kt`, the last 5 minutes, in memory), then what
the cell reports; with no answer from the gateway it still answers, `reported: false`.
`GET /api/integrations/sdk` (IN-09, ADR-0059, permission `integrations.sdk`: FRM, ENG, AUD) is the
bank app's rollout from gateway-v1 `getSdkSettings`, the listed fields only, with `allowed_actions`.
`change_sdk_settings` (IN-04, ADR-0060; ENG proposes, FRM approves) sends `version`, `min_version`,
`rollout_percent`, `cohorts` and `kill_switch` to gateway-v1 `putSdkSettings`; nothing else is changed.
`GET /api/integrations/sdk/history` (IN-05, ADR-0061, same permission) is gateway-v1
`listSdkSettingsHistory`: each version's values with who made and approved it, page by page.
`GET /api/integrations/sdk/devices` (IN-09, ADR-0062, same permission) is gateway-v1
`getSdkDeviceSummary`: counts of phones by rollout version and SDK version, the listed fields only;
nothing that names a device is passed on.
Reports (`reports/`, ADR-0030): `GET /api/reports` (the catalogue cut to what the roles may
run), `POST /api/reports/runs` (Idempotency-Key; every report but RP-26, 27 and 29 from gateway-v1
`getReportData`, which gateway-api routes path by path to its owner (ADR-0050): the transaction
engine, the risk engine (face and fraud reports, RP-28), the FPID vault (RP-12), and the lakehouse
through the reconciliation service (RP-08, RP-19, RP-21 to RP-24, ADR-0039); RP-31 and RP-32 from
this BFF's own tables; a lakehouse that is not built answers 503 REPORT_NOT_READY),
`GET /api/reports/runs` (your own runs), `GET /api/reports/runs/{id}` and `/file?format=csv|xlsx|pdf&lang=en|ar` (stored, `X-Content-SHA256`; ADR-0072), and `/api/reports/custom` (the report builder, `Shape.kt`, ADR-0073) and `/api/reports/schedules` (`Schedules.kt`, `BankSftp.kt`, ADR-0074). Each
report's columns are allow-listed; the CSV carries the watermark first and last, and is kept
in `report_runs` with its SHA-256 for 13 months (regulatory 10 years). Runs and downloads are
audited.
Face checks (ADR-0040): `GET /api/face-checks` (FC-01; filters passed on from an allow-list),
`GET /api/face-checks/{id}` (FC-02) and `GET /api/face-checks/stats` (FC-04), from the risk
engine through gateway-v1. They need `face_checks.view`; the FF code, the fraud queue
(`fraud_only`, `fraud_type`) and the FF counts need `face_fraud_queue.view`; device IDs are masked
without `customer.unmasked`. The list says `fraud_queue` (whether the roles open the queue)
and a check says `allowed_actions` (`label_face_check` when the roles may label). Scores,
device and step durations are rebuilt member by member, so nothing about a face can pass
(FC-05). FC-06 is the action `label_face_check` (FRA, FRM, CMP,
no checker; the reason is sent as the label's note).
Fraud centre reads (`reads/FraudReads.kt`, ADR-0041): `GET /api/fraud/alerts` (FD-01, filters
from an allow-list), `/api/payments/{id}/risk` (FD-02), `/api/fraud/holds` (FD-03),
`/api/fraud/cases` and `/api/fraud/cases/{id}` (FD-04 to FD-06; an unmasked case is audited),
`/api/fraud/watchlists` (FD-07), `/api/fraud/rules` (FD-08), `/api/fraud/stats` (FD-09). All need
`fraud_scores.view`; FPIDs and device IDs are masked, and notes and timeline texts withheld,
without `customer.unmasked` (masked users may not edit the watchlists either). Each answer
carries `allowed_actions` from the policy; a case's depend on whether it is open or closed.
Fraud centre actions (ADR-0041, ADR-0042): `update_fraud_alert`, `create_fraud_case` (the target
is the first payment), `update_fraud_case` (INVESTIGATING or a note), `add_case_entry` (the
reason is the note's or task's text; evidence is a reference and a SHA-256, never a file),
`refer_case_to_compliance`, `update_watchlists` (the whole list; no account entries) with no
checker; `reopen_case` (FRM alone); `close_case_as_fraud` (status CONFIRMED_FRAUD or CLOSED with
its reason code, FRM or CMP checks) and `propose_rule_change` (the target is the rule; FRM
checks). `decide_hold` sends the hold decision to the transaction engine.
Customers (`reads/CustomerReads.kt`, ADR-0043): `GET /api/customers/{ref}` (CU-01, CU-02: the
FPID vault's profile, each device with its last 10 face checks and `last_used_at` when the roles
have `face_checks.view`), `/api/customers/{ref}/payments` and `/face-checks` (CU-05: the transaction
search and the face checks for the customer's device IDs, at most 20). `{ref}` is the FPID or, for
a masked reader, one of the customer's payment IDs. They need `transactions.view`; without
`customer.unmasked` the FPID, device and payment method IDs are masked, block reasons withheld and
no action offered; an unmasked profile is audited (`customer.view`). Payment methods are ID, type,
label and masked reference only. Actions: `block_customer` (with `reason_code`; device scope
needs `device_id`), `unblock_customer` (only while a block is active), `change_customer_limits`
(FRA makes, FRM checks) and `force_re_enrolment`; none once FacePal is switched off.
Merchants (`reads/MerchantReads.kt`, ADR-0044): `GET /api/merchants` (ME-01: the merchant API's
list, `status`, `q` and pages passed on, joined to `listMerchantActivity` for `?month=YYYY-MM`,
the current UTC month by default; `totals` by currency over every line of the month, decimal by
decimal, so they match the merchant statement; `activity_available: false` when the lakehouse
does not answer), `/api/merchants/{id}` (ME-02: masked account, category, fee plan, onboarding
date, counts by status, refunds, suspensions, the month's lines, and the bank's alerts on it with
`fraud_scores.view`) and `/api/merchants/{id}/payments` (status and dates). They need
`transactions.view`. Merchant data is not customer data: nothing is masked or audited as an
unmasked view, but every answer is rebuilt from an allow-list (no IBAN, webhook URL or customer
field). Actions: `suspend_merchant` while ACTIVE, `reinstate_merchant` (param `suspension_id`)
while a suspension is active; FRA or CMP make, FRM checks (ME-03).
Administration (`admin/`, ADR-0045): `GET /api/admin/users` (AD-02: the realm's users, 50 a page,
`?q=`, each role with its source, `directory` or `dashboard`; never the email), `GET
/api/admin/roles` (AD-03: the policy's `matrix` decision for the standard roles and the bank's
clones, each saying whether its `dashboard-<name>` group exists), `GET /api/admin/settings`
(AD-07: the version in force and the last 50), `GET /api/audit` (AD-05: newest first, `event`,
`user`, `from`, `to`, `cursor`, 50 a page; anything else is INVALID_REQUEST) and `GET
/api/integrations/maintenance` (IN-08: windows with their state). Inside an active window the
status answer's item carries `maintenance: {id, ends_at}` beside the measured state.
Notifications (`notify/`, ADR-0046): `GET /api/notifications` (`state=open|all`, `cursor`, 50 a
page, the user's own and their roles'), `GET /api/notifications/summary` (`open`, `critical`,
`latest`), `POST /api/notifications/{id}/acknowledge` (Idempotency-Key; audited; for a role it
counts for everyone in it and stops the escalation) and `GET /api/admin/notification-routes`
(the routes in force, the last 20 versions, the recipients).
`GET /api/events` (LM-01) relays gateway-v1 `streamEvents` as unnamed SSE frames rebuilt from
an allow-list (`reads/Events.kt`); it needs `journey.view`, and the browser reconnects with
`Last-Event-ID` when the gateway ends a stream.

Commands: `./gradlew :services:dashboard-bff:test` (needs PostgreSQL binaries, `vault` and
`opa` on PATH or VAULT_BIN / OPA_BIN; CI sets FACEPAL_REQUIRE_OPA=1),
`./scripts/policies.sh test` for the Rego alone. `make e2e` runs Sandbox Bank B's BFF against
every service, signed in through `sim/signin` (`tests/e2e/dashboard_test.go`, ADR-0033).

Rules:
- Change `policy/data.json` only from the BRD, and change `dashboard_test.rego`'s copy of the
  matrix in the same commit; CatalogTest keeps the catalog, the policy and gateway-v1 in step.
- Never log tokens, the CSRF token, signed headers or customer data.
- `ProofReads` (ADR-0075, ADR-0076) shows a message's fields to roles without customer data from an
  allow-list of ISO element names. Add a name only when it can never hold a person or an account.
- A connection setting that looks like a secret is refused before the proposal is stored
  (`Catalog.someSettings`, ADR-0077); never repeat the value in an answer or a log.
- Never give the app role UPDATE, DELETE or TRUNCATE on `audit_log`, and never run the pods
  as the owner.
- Never add an inline script or style, or a script, style, font or connection from another
  origin, without changing `security-headers.json` (the CSP) and saying why in an ADR.
- Never give the pods the migrate Vault role or `FACEPAL_MIGRATE_ONLY`; only the PreSync job
  migrates (`platform/charts/dashboard-bff/ci/check.sh`).
