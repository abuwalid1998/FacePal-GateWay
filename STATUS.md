# FacePal: where we stopped and where to start again

Development paused on 2026-12-12 at the product owner's request and resumed on 2026-12-16 with
stage U parts 5d (Merchants), 5e (Administration), 5f (Notifications), 5g (the money actions) and 5h (the reports),
then stage W (Hardening) from 2026-12-18. Everything is committed and pushed to the
one branch **`claude/great-ritchie-7fjfbh`** (head at the time of writing: the commit that updates
this file). No pull request has been opened. Nothing is
merged into the default branch.

To hand the work to a coding agent, paste the prompt in [RESUME_PROMPT.md](RESUME_PROMPT.md).

Read this file first when work resumes, then [CLAUDE.md](CLAUDE.md), then the stage card you
pick up in [docs/stages/](docs/stages/README.md).

## 1. Where we are

21 of the 26 stages are built and wait for review by their named human reviewers. Stage U is
part-built. Stage W is built locally but not done: its staging runs are
open; finding W4-07 (High) is fixed (part 5b), and so are W4-15 (Envoy to the router) and
W4-16 (the risk engine to its models). X, Y and Z are built as far as code goes (approval pack, alerts and runbooks, production layout, go-live pack, pilot summary and rollout ladder); what remains is for people. Milestone 1 (a sandbox payment end to end, `make e2e`)
passes; milestone 2 needs people and devices (see section 3).

| Stage | Name | State |
|---|---|---|
| A to T | Architecture, tooling, contracts, local stack, infrastructure, security, edge, service template, simulators, trust engine, FPID vault, transaction engine, merchant API, notifications, bank connector, phone SDK, POS and checkout, FaceReader, risk engine and ML, card tokens | Built, awaiting review |
| U | Bank dashboard | Parts 1 to 4 and 5a to 5h built (every module, its money actions, disputes and 30 of the 32 reports); part 5 not finished (below) |
| V | Reconciliation | Built, awaiting review; milestone 2 still to run |
| W | Hardening | Built locally in seven parts and 5b (W4-07 fixed); not done until staging runs (below) |
| X | Approvals | Drafted (PMA pack, pen test scope, lab and bank test plans); approvals and outside tests are with people |
| Y | Production | Built as far as code goes (ADR-0055, ADR-0056); ceremonies, production apply, smoke payment and game day for people |
| Z | Pilot and scale | Tools built (ADR-0057): daily summary with proposals, rollout ladder, tenant readiness, pilot procedures; the pilot itself is for people |

Every stage card in `docs/stages/` ends with a write-up of what was built. Decisions are in
`docs/adr/` (0001 to 0081).

### The last work done (founder brief and interactive background, ADR-0068)

The website's founder section is now a short brief (no career figures, timeline, skills or
certificates). The page has an interactive background: a field of dots that leans towards the
pointer and ripples on a click, a hero face that turns to look at the pointer, and cards that
light up and tilt under it. All of it is off under reduced motion.

### Before that: applications by email, ADR-0067

The website's apply form now emails every application to the founder through FormSubmit, one
table row per detail (role, organisation, name, email, place, volume, message, the path being
read, the time), with Reply-To set to the applicant. If delivery fails the page offers the
reader's own email app with the same details. FormSubmit is activated for the site and the form posts to its private alias; what is left is
in item 17 under stage Z in [skipped.md](docs/stages/skipped.md).

### Before that: website redesign, ADR-0066

The website now uses the brand of the solution design document: its blue gradient and its
smiling mark, redrawn as SVG for the bar, the hero (where it draws itself), the footer and the
favicon. Every scroll-driven figure eases towards the scroll position, so pinned sections glide.
New sections: the business (who does what, the three fee plans from `fee-plans.yaml`, a fee
calculator that rounds half to even in whole agorot, revenue streams and the road ahead), how to
apply (bank, merchant and customer paths, and a form that writes an email in the reader's own
email app, storing nothing) and documentation (links into the repository, code examples, FAQ).
`make test-site` checks the new facts; the Pages workflow republishes on push.

### Before that: project website, ADR-0065

`site/` is a public page about FacePal: the idea, one payment scrolled step by step, the
solution design with a packet travelling through every component and a detail card per
component, deep dives (FaceReader, the signed challenge, the trust checks, the state machine,
risk bands, ISO 20022), the targets, how the repository was built, and the founder's profile
from their CV. Light and dark follow the device, with a toggle; under reduced motion nothing is
pinned. `make test-site` checks its facts against the repository and scrolls it in Chromium at
phone, tablet and desktop widths. `.github/workflows/pages.yml` publishes it once Pages is
switched on: item 17 under stage Z in [skipped.md](docs/stages/skipped.md).

### Before that: Windows scripts, ADR-0064

Four commits. `scripts/windows/` gives administrators and testers on Windows one command per
job, each a PowerShell script with a `.bat` launcher: `setup`, `test`, `lint`, `build`, `dev-up`,
`dev-check`, `dev-down`, a `prepare-<server>` for each of the 18 servers and `prepare-all`,
`start-server`, `stop-server`, `status`, `logs`, `clean` and `e2e` (through WSL). Servers and
tools are described once, in `servers.psd1` and `tools.psd1`; everything the scripts make goes
to the git-ignored `.local/`. `make test-scripts` (24 tests) runs them with PowerShell 7 on any
platform. `LocalPostgres` now also finds PostgreSQL on Windows. The `windows-scripts` workflow
runs them on a Windows runner (PowerShell 7 and 5.1, `cmd`, the runner's PostgreSQL): see
item 16 under stage Z in [skipped.md](docs/stages/skipped.md).

### Before that: disputes, ADR-0063

Seven commits, `1ac2520` to the one that updates this file; the first and fifth touch
`contracts/` and start "SECURITY REVIEW:". A customer dispute is an EX-08 exception opened on a
payment from the dashboard, worked in the Exceptions queue and closed with an outcome. The engine
serves RP-29; the lakehouse adds disputes to RP-08, RP-19 and the Merchants page. What was left
out is item 15 under stage Z in [skipped.md](docs/stages/skipped.md).

### Earlier: stage W, Hardening, ADR-0051

Eight commits, `32f4602` to the one that updates this file. Part 5 touches red zones (the
connector's TLS, the bank realm in `platform/security/`) and starts "SECURITY REVIEW:". Part 3 has an extra work-in-progress commit (`bf21b18`).

1. Decision (ADR-0051): every scenario, experiment and drill runs here scaled down against the
   real services and again in staging; the k6 phone library and the load population.
2. k6 in-store, online and refund scenarios with the ledger check; the engine's worker drives
   due rows side by side (`WORKER_PARALLELISM`).
3. LitmusChaos experiments (pod, node, cell, site), the engine's state gauges, the local chaos
   drill.
4. Database drills: latency per round trip, restore to a named point, failover; runbooks.
5. ASVS level 3 and MASVS checklists, stack security checks, threat model review, and fixes for
   8 of the 14 findings.
6. The evidence report [docs/evidence/W-report.md](docs/evidence/W-report.md), written from the
   outputs by `scripts/w-report.py` and checked in `make test`.
7. These docs.

Results on one 4-CPU machine: 20 payments a second meets every target that can be measured
there (gateway work p95 196 ms, tap to Approved median 1.05 s, risk p95 20.7 ms), every unknown
iBURAQ status under the chaos drill was resolved within 60 s, and no run that finished lost or
doubled a payment. 25 a second runs out of CPU. 2,000 a second, the Litmus experiments, site
failover and the three-location database latency need staging.

Last test results (all passing): transaction engine 262, risk engine 79 (1 skipped: the real
model server needs `RISK_PYTHON`), FPID vault 69, trust engine 55, dashboard BFF 126, payment
requests 26, merchant API 19, reconciliation 34, service-kit 14, web dashboard unit 160, e2e 19,
stack security checks 8, the checklist checker, report tests 8 and its staleness check. The
Android screen-protection test compiles but did not run (Robolectric's jar is on a host this
environment's proxy refuses). Parts 2 to 6 are over the 400-line guide (skipped.md says what to
review first in each).

### Before that (stage U part 5h, the reports, ADR-0050)

Eight commits, `0483260` to the one that updates this file. Commits 1 and 3 to 6 touch red zones
(contracts, gateway-api, the risk engine, the FPID vault) and start "SECURITY REVIEW:". The plan
was seven parts; the risk engine's fraud reports were split in two, so it became eight.

1. Decision: which service answers each remaining report (ADR-0050); gateway-v1 report IDs.
2. Transaction engine RP-02, RP-06, RP-07 and RP-25; the channel now comes with the hand-over
   (`V14`); `ReportPeriod` later moved to service-kit.
3. Risk engine face reports RP-09, RP-10, RP-11 and RP-13.
4. Risk engine fraud reports RP-14, RP-16, RP-17 and RP-20.
5. Risk engine RP-15, RP-18 and RP-28; assessments keep the limits they applied (`V8`).
6. RP-12 from the FPID vault; RP-08 and RP-19 from the lakehouse through reconciliation.
7. An e2e test that runs every available report through its owner.
8. These docs.

Last test results (all passing): transaction engine 256/256, risk engine 79 (1 skipped: the real
model server needs `RISK_PYTHON`), FPID vault 69/69, reconciliation 34/34, payment requests 26/26,
service-kit 9/9, dashboard BFF 124/124, gateway-api passing, dbt models and served queries 36/36,
web dashboard unit 159/159 and browser 77/77, e2e 19/19 with the DLP scan clean. Commits 5 and 6
are over the 400-line guide (538 and 439 lines, about half tests and labels).

### Before that (EX-10 offers no retry, ADR-0049)

The dashboard offered "Retry technical reject" on EX-10, which could only fail: EX-10 is raised
after the bank confirmed the cancellation, the payment is DECLINED and the till was told so. The
BFF now offers only assign, resolve and write off on EX-10; the engine's automatic retries with
the same key are unchanged. ADR-0049 also flags that EX-02's retry, which the BRD asks for,
re-sends a payment the till shows as declined. Dashboard BFF 124/124.

### Before that (the e2e risk tests, ADR-0048)

The two e2e risk tests that failed since part 5c pass again. Their customers had been enrolled at
500.00 a payment and paid 2500.00 and 1000.00, so the risk engine declined them on the customer's
limit before any band. They now enrol at the iBURAQ cap (1000.00), the High case pays 1000.00, and
Sandbox Bank B holds a new device's payment from 1000.00 (stricter than FacePal's 2000.00, which no
capped customer can reach). Whether FacePal's own defaults should come down is left to the fraud
lead (skipped.md).

### Before that (stage U part 5g, the money actions, ADR-0047)

Seven commits, `a188706` to the one that updates this file. Commits 1 to 5 touch red zones and
start "SECURITY REVIEW:".

1. Decision: the transaction engine serves `sendStatusInquiry`, `createRefundForPayment`,
   `requestRecall`, `getRecall` and `retryTechnicalReject`.
2. The engine's manual inquiry and dashboard refunds; owners in gateway-api.
3. The connector's `recall` act and optional `Recaller`; camt.056 and camt.029 in sim/bank and
   sim/iburaq.
4. The engine's recalls (`V12`): sent, asked again on a timer, ACCR refunds the payment, EXPIRED
   after 7 days.
5. The retry of a technical reject: REJECTED -> SUBMITTED once within 30 minutes (state machine,
   design 4.5, `V13`). The payer's account reference is now kept, encrypted, until the outcome is
   known. ADR-0047 first said it was cleared on terminal states, while the engine cleared it at
   SENT, which made a retry impossible. The ADR was amended (option A) together with design 4.5,
   the engine's CLAUDE.md and its test.
6. The payment detail in the BFF and the dashboard: days left to recall, the refund suggestion,
   until when a retry is possible, the recalls and refunds; an e2e recall through the dashboard.
7. These docs.

Last test results: transaction engine 252/252, dashboard BFF 123/123, connector (`-race`, SoftHSM)
and simulators passing, gateway-api passing, web dashboard unit 154/154 and browser 77/77 (axe in
English and Arabic), e2e 16 passed. Two e2e risk tests (`TestRiskHighIsHeldForTheBank`,
`TestRiskCriticalDeclinesAndBlocksTheDevice`) fail as they did before part 5g, with
LIMIT_EXCEEDED from part 5c's customer limits (fixed since, ADR-0048). Commits 3, 4 and 5 are over the
400-line guide (456, 760 and 619 lines).

### Before that (stage U part 5f, Notifications, ADR-0046)

Six commits, `f0349bb` to the one that updates this file:

1. Decision and policy: notifications are made by the BFF from its audit log and the cell's
   reads, and sent through the bank's own relay; the new action `change_notification_routes`.
2. BFF store and API (`V6`): approvals, outcomes and finished reports; list, summary and
   acknowledge.
3. BFF alerts from the cell: fraud alerts, exceptions EX-01, EX-04, EX-07, EX-08 and services
   down, with escalation on a clock; nothing inside a maintenance window.
4. BFF routes and delivery (`V7`): the routes table with versions, an outbox to the bank's relay
   over TLS; chart values, Vault CA and egress for the relay.
5. The web page `/notifications`, the open count in the menu, and the routes in Bank settings.
6. These docs.

Last test results (all passing): dashboard BFF 122/122, OPA policies 28/28, gateway-api (no
change, passing), chart checks and helm lint, kyverno 6 of 6, web dashboard unit 147/147 and
browser 77/77 (axe in English and Arabic).

### Before that (stage U part 5e, Administration, ADR-0045)

Six commits, `882a704` to `a62c513`:

1. Decision and policy: Administration runs in the BFF with no gateway-v1 change; six new
   dashboard actions; the policy now gets the target user, so nobody approves a change to their
   own roles or disables themselves.
2. BFF users and roles: `/api/admin/users` (each role with its source), `/api/admin/roles` (the
   matrix and the bank's clones), `disable_user`, `enable_user`, `change_custom_role`.
3. BFF audit log, bank settings and maintenance windows: `/api/audit`, `/api/admin/settings`
   with versions and rollback (`bank_settings`), `/api/integrations/maintenance` with
   `schedule_maintenance` and `cancel_maintenance` (migration `V5`).
4. and 5. The web page `/administration` (Users, Roles, Audit log, Bank settings) and the
   maintenance windows on the Integrations page, in English and Arabic.
6. These docs.

Last test results (all passing): dashboard BFF 110/110, OPA policies 27/27, gateway-api (no
change, passing), web dashboard unit 139/139 and browser 75/75 (axe in English and Arabic).

### Before that (stage U part 5d, Merchants, ADR-0044)

Six commits, `0112897` to `ae5ae57`:

1. Decisions, contracts and policy: gateway-v1 merchant operations grew additively
   (`listMerchantPayments`, `listMerchantActivity`, `listFraudAlerts` by `merchant_id`); the
   dashboard policy gained `reinstate_merchant`.
2. The merchant API serves Merchants under `/internal/gateway` (migration
   `V4__dashboard_merchants.sql`): list, detail, payments, suspend and reinstate with a checker;
   suspension cancels waiting payment requests and tells the merchant.
3. The month's figures come from the lakehouse model `rpt_merchant_activity` (equal to the merchant
   statement, with refund rate and provisional risk level), served by reconciliation; the risk
   engine lists alerts by merchant.
4. The dashboard BFF reads `/api/merchants`, `/api/merchants/{id}` and `/payments`.
5. The web page `/merchants` in English and Arabic, with its unit and browser tests.
6. These docs.

Last test results (all passing): dashboard BFF 102/102, merchant API 19/19, reconciliation 32/32,
risk engine 67/67, gateway-api 28/28, dbt models and served queries 36/36, OPA policies 24/24,
web dashboard unit 124/124 and browser 67/67, contract lint, tests and mock check, oasdiff (no
breaking change). The risk engine's real-model-server test timed out once on a cold start and
passed on the rerun.

## 2. Where to start again

In this order, each step its own set of commits (keep each under about 400 lines, tests first,
an ADR for every choice):

1. **The rest of stage U**: what part 5g left out (recalls in iBURAQ's reconciliation file, card
   recalls; EX-02's retry to confirm with the pilot bank, ADR-0049); RP-26 and RP-27
   (regulators' formats); the BRD acceptance run with a pilot bank. All of
   these wait on people, so stage W can start alongside.
2. **Milestone 2** (needs people, not only code): follow
   [docs/evidence/milestone-2.md](docs/evidence/milestone-2.md). It is blocked on choosing and
   signing the face models and on real devices.
3. **Finish stage W.** Finding W4-07 (High) is fixed (part 5b, ADR-0052); the first cluster run
   should confirm SPIRE, the CSI driver and the spiffe-helper image (skipped.md, stage W item 13),
   Envoy's SVID over SDS (item 13) and the models behind the workload proxy (item 25).
   Then the staging column of
   [docs/evidence/W-report.md](docs/evidence/W-report.md): copy each run's outputs under
   `docs/evidence/W/` and run `make w-report`.
4. **X, Y and Z** are built as far as code goes. Their remaining items (approvals, key ceremonies,
   production apply, smoke payment, game day, the pilot itself) are for people; see skipped.md, stages X, Y and Z.

Everything set aside on purpose, with where to start on each, is in
[docs/stages/skipped.md](docs/stages/skipped.md). It includes the gaps left in part 5c (limits
are not checked at enrolment, the vault's ceiling ignores Fraud-centre rule overrides, "last
used" comes from face checks, the iOS words for the two refusals were not run) and in part 5d
(provisional risk bands, alerts from the bank's own cell only, a suspended
merchant cannot refund), and in part 5e (holidays do not move service levels yet, no logo or
masking settings, no IP or before and after values in the audit log, no integration settings
forms, clone groups are created by the bank), and in part 5f (escalation on the clock rather than
working hours, no held-payment or certificate warnings, chat only through the bank's relay, no
per-user mute, the first 100 open alerts and exceptions read each poll), and in part 5g (no
retry on EX-10 since ADR-0049, recall returns missing from iBURAQ's file, no card
recalls or refunds, dashboard refunds to confirm against the merchant's terms), and in part 5h
(RP-26 and RP-27, no scheduling or PDF output, the Fraud centre's value saved counted per
alert, no watchlist history, RP-28 breaches only since its migration).

## 3. Waiting on people, not code

- Review and sign-off of every built stage by its named reviewers (`.github/CODEOWNERS`).
  Red-zone commits are marked "SECURITY REVIEW:" in their message: contracts, crypto, the
  transaction engine's state machine, FaceReader core, ML, the connector, infrastructure,
  platform security, gateway-api, the trust and risk engines, the BFF's `policy/` and `signing/`,
  and the FPID vault's field encryption and device lookup.
- CI has never run on GitHub (stage B); run it once the branch has a pull request.
- The face models' licences (`ml/models/LICENSES.md`): the ML lead proposes, legal approves.
- A staging cell, a test POS and real phones for milestone 2.
- Staging for stage W: four cells in two sites and a tie-breaker, YugabyteDB across the three
  locations, load generators next to the edge, a device farm for MASVS, and a pen test.

## 4. How to resume in a fresh session

Check out the branch, then read the commands in [CLAUDE.md](CLAUDE.md).

```bash
git fetch origin claude/great-ritchie-7fjfbh && git checkout claude/great-ritchie-7fjfbh
```

What the build machine used (JDK 21, Go 1.24, Node 22, Python 3.13) and the tools the tests look
for on PATH or through variables:

| Tool | Version used | Needed by |
|---|---|---|
| `vault` (`VAULT_BIN`) | 1.18.3 | Kotlin services that encrypt (FPID vault, transaction engine, dashboard BFF) |
| `opa` (`OPA_BIN`, `FACEPAL_REQUIRE_OPA=1` in CI) | 1.4.2 | Dashboard BFF tests, `scripts/policies.sh` |
| `oasdiff` | main | Breaking-change check on `contracts/` |
| `terraform`, `helm`, `kyverno`, `cosign` | 1.9.8, 3.16, 1.13.2, 2.4.1 | `infra/` and `platform/` checks |
| PostgreSQL binaries | 16 | Kotlin service tests (embedded) |
| `redis-server` (`FACEPAL_REQUIRE_REDIS=1`) | 7 | Trust engine and risk engine tests |
| Swift | 6.0.3 (toolchain from download.swift.org) | `make sdk-ios` |
| Android SDK (`ANDROID_HOME`) | | `make sdk-android`, `make pos` |
| `k6` | 1.4.2 | `make load`, `make chaos-drill`, `make db-drills`, `make load-risk` |
| PyYAML and pytest | | `make test-evidence`, `scripts/*.py` |

Working notes from the build:

- Kotlin: run `./gradlew :services:<name>:ktlintFormat` on its own first, then
  `ktlintCheck` and `test` together; lines are at most 140 characters.
- In MockMvc's Kotlin DSL pass the request block as `dsl = { ... }`; passed positionally it
  becomes a URI variable and the Idempotency-Key header is lost.
- gateway-api: after adding an owner, regenerate `operations.json` with
  `go test ./services/gateway-api -run TestOperationsAreCurrent -update`.
- web/dashboard: format new files with `npx prettier --print-width 180`; don't reformat files
  you did not create. Never run `playwright install`; the browser is already on the machine.
- SDK strings: edit `sdk/strings/facepal-strings.json`, then `python3 scripts/sdk-strings.py`.
- The empty `/policy` directory left on the old build machine (see skipped.md, Housekeeping)
  does not exist in a fresh container.
