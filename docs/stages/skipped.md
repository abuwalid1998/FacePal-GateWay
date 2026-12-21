# Skipped steps to return to

Work that was set aside to keep the stages moving. Each entry says where it was left, what is
already in place and where to start when we come back. Remove an entry once it is built.

## Stage U part 5: the remaining dashboard modules

Skipped on 2026-12-11, after part 4g (commit de5513f), at the product owner's request. Stage U
stays "In progress" until these are built and the BRD acceptance run is done.

Already in place: the BFF, OPA policy and maker-checker, sign-in, the six built modules, the
gateway-api verification of signed actor headers, and the end-to-end test (ADR-0026 to 0033).
Every gateway-v1 operation without an owner in `services/gateway-api/upstreams.yaml` answers
501 OPERATION_NOT_AVAILABLE, and the BFF fails such an action at once (ADR-0033). Eight have
none yet, none of them a money action: `getPaymentEvidence`, `getPaymentMessages`,
`getIntegrationSettings`, `putIntegrationSettings`, `getSdkSettings`, `putSdkSettings`,
`listSdkDevices` and `streamEvents` (served by notifications through the cell router).

Face recognition checks (FC-01 to FC-06) were built on 2026-12-12 (ADR-0040), and the Fraud
centre (FD-01 to FD-10) the same day (ADR-0041, ADR-0042). Customers (CU-01 to CU-06) followed
on 2026-12-12 (ADR-0043), Merchants (ME-01 to ME-03) on 2026-12-16 (ADR-0044), and
Administration (AD-02, AD-03, AD-05, AD-07, IN-08) the same day (ADR-0045), and Notifications
(NT-01 to NT-03) on 2026-12-18 (ADR-0046). Every module is built, and since part 5g the same
day (ADR-0047) the money actions (inquiry, refund, recall, retry) have an owner in the cell.

Still left:

- Reports (part 5h, ADR-0050): 30 of the 32 run (RP-29 since ADR-0063). Left, and what each needs:
  - **RP-26** (Financial Follow-Up Unit) and **RP-27** (PMA activity return): the regulators'
    file formats, which the compliance officer is to obtain. Start with a ReportDef in the BFF and
    the query in the service that holds the data; both stay "not available" until then.
  - **Scheduling, PDF and Excel output and the report builder** (RP-F2, RP-F6).
  - **FD-09 counts value saved per alert.** The Fraud centre's statistics add a payment's amount
    once for each confirmed alert; RP-16 counts each payment once, so the two can differ. Start in
    `Alerts.kt` (the stats query), with `DISTINCT ON (payment_id)` as RP-16 does.
  - **RP-18 has no history.** The watchlist is replaced whole, so a removed entry no longer
    appears, with its past hits. Keeping removed entries (a `removed_at`) would fix it.
  - **RP-12** counts only an FPID's latest re-enrolment request (the vault overwrites it); its
    "without iDplus link" is always zero, as the vault enrols only verified customers.
  - **RP-28** can judge breaches only for assessments made since migration V8; older ones are
    counted as "limits not recorded".
  - **Deploy order**: the transaction engine reads the hand-over strictly, so it must be deployed
    before payment requests start sending `channel` (ADR-0050).
  - **A flaky risk test**: ApplicationTest's shadow-model test once got MEDIUM instead of LOW under
    parallel load (the 40 ms model budget ran out); it passed on reruns. If it recurs, give that
    test a longer `risk.model-timeout`.
- Exceptions EX-04 to EX-09: they come from reconciliation (stage V) and the connector's
  reports; once raised, check their allowed fixes in the dashboard.
- The BRD acceptance run with a pilot bank's operations and fraud teams.
- Fraud centre, left out of part 5b (ADR-0041):
  - **Account watchlists** (FD-07 names accounts). The risk engine never sees the debited
    account. Start by having the connector report it with the payment's outcome, then accept
    `account` entries in `Watchlists.kt` and in the BFF's `update_watchlists` check.
  - **P2 service levels in working hours.** They run on the clock until the bank calendar
    (BR-13) exists; then count only its working hours in `Alerts.kt`.
  - **FacePal's confirmation of model-level proposals.** They wait as `AWAITING_FACEPAL`;
    nothing in FacePal's own console confirms them yet.

- Customers, left out of part 5c (ADR-0043):
  - **Limits at enrolment.** `createEnrolment` takes limits without checking them against the
    ceiling; only `changeCustomerLimits` does. Start in `Enrolments.kt` with `Customers.ceiling`.
  - **Fraud-centre rule overrides in the ceiling.** The vault's ceiling reads the tenant file's
    `risk.limits` only, not the risk engine's `fraud_rule_overrides` (FD-08). Have the risk
    engine publish its effective limits, or ask it, before relying on the vault's 422.
  - **"Last used" without face checks.** A device's last use is its newest face check, so
    roles without `face_checks.view` see none. Record `last_used_at` in the vault from the
    trust engine's lookup if that matters.
  - **iOS strings** for FACEPAL_BLOCKED and REENROLMENT_REQUIRED were not run here (no Swift);
    `make sdk-ios` on macOS or Linux with Swift checks them.

- Merchants, left out of part 5d (ADR-0044):
  - **Disputes** are built (ADR-0063): the merchant's month carries the disputes opened and
    their rate. The page shows counts, not the list of disputes; the Exceptions queue (type
    EX-08) is the list.
  - **The risk bands are provisional.** Low below 2 %, medium from 2 %, high from 5 % of
    payments refunded, by count (dbt vars `merchant_risk_*_from_e4`). The fraud lead decides
    them; RP-19 (merchant risk report) reads the same model, so changing them moves both.
  - **Alerts from the bank's own cell only.** A merchant paid by customers of banks in other
    cells has alerts there too; the page lists the reader's bank's alerts, which is all its
    roles may see. A cross-cell view would need the lakehouse.
  - **A suspended merchant cannot refund either.** The merchant API refuses every call from a
    suspended merchant (`Registry.caller`, MERCHANT_SUSPENDED), refunds included. If the bank
    wants refunds allowed while suspended, let `createRefund` through in `caller()`.
  - **Terraform checks were not run here** (registry.terraform.io is not reachable); the helm
    renders for merchant-api and gateway-api were run by hand instead.
  - **The real-model-server test** in the risk engine (`RISK_PYTHON`) timed out once on a cold
    start and passed on the rerun; it is older than this part. Raise its start-up budget if it
    recurs in CI.

- Administration, left out of part 5e (ADR-0045):
  - **Holidays do not move service levels yet** (AD-07's acceptance criterion). The settings
    keep business days and holidays in the BFF, but the exception and fraud service levels run
    in the cells on the clock. Start with a gateway-v1 operation that hands the bank calendar to
    the cell (a contract change, so an ADR), then count working time in the exception and alert
    timers; the P2 working-hours entry above is the same work.
  - **The logo and masking rules are not settings.** Masking stays the policy's; a logo needs a
    file store the CSP allows (ADR-0032).
  - **The audit log has no client IP and no before and after values** (AD-05). Both change the
    hashed fields, so they need a second chain version in `AuditLog.hashOf` and `verify`.
  - **Integration settings forms (IN-04 to IN-07)** are not built: `change_integration` exists in
    the policy, and the Integrations page still says forms come with IN-04.
  - **A clone needs its group created by the bank.** The BFF's Keycloak client has no realm
    management, so `dashboard-<name>` and the realm role come from the realm configuration; the
    Roles tab says when one is missing.
  - **Times in the forms are the device's.** The window and audit filters read `datetime-local`
    in the browser's time zone, while times are shown in Asia/Hebron; use the bank's time zone
    setting for both once the settings feed the page.
  - **`make e2e` was not extended** to the new actions; `tests/e2e/dashboard_test.go` still
    covers sign-in, reads and the refund flow only.

- Notifications, left out of part 5f (ADR-0046):
  - **Escalation clocks run on the clock**, not the bank's working hours; the same calendar work
    as the P2 and holiday entries above.
  - **Not raised yet:** held payments (the High band, FD-03) and certificate expiry warnings
    (IN-07). Add them to `CellNotifier.poll` with a plan in `PLANS`.
  - **Chat goes through the bank's relay only.** No direct chat tool (Teams, Slack) is wired.
  - **No per-user mute or quiet hours.** Routes are per role or contact.
  - **Only the first 100** open alerts and exceptions are read each poll. Chains are closed only
    when the page is whole, so nothing is closed wrongly, but a 101st waits until others close.
  - **The relay itself is the bank's.** The chart sends `RELAY_URL` and the CA from Vault; a
    bank without a relay gets in-app notifications only.
  - **`make e2e` was not extended** to notifications.

How to add a served operation (rules from `services/gateway-api/CLAUDE.md`, red zone):
serve it under `/internal/gateway` plus the gateway-v1 path in the owning service, then add
the owner to `upstreams.yaml`, the service to `allowEgressToServices` in
`services/gateway-api/deploy/values.yaml`, and regenerate `operations.json` with
`go test ./services/gateway-api -run TestOperationsAreCurrent -update`. Record the owner
choice in an ADR. Test names start with the BRD requirement ID.

- The money actions, left out of part 5g (ADR-0047):
  - **Retrying a payment the till was told was declined** (ADR-0049). EX-10 offers no retry
    any more; EX-02's retry (BRD) re-sends a REJECTED payment that the till shows as DECLINED.
    The head of payments operations confirms with the pilot bank that this is wanted, and
    whether the merchant and customer are told first (RS-09).
  - **Recalls in reconciliation** (deferred on 2026-12-18 by the product owner until the pilot
    bank's formats are known). An accepted recall moves money (the merchant's bank returns it
    with a pacs.004), but nothing reconciles that return: sim/iburaq's file and sim/bank's
    records leave it out, and the engine's export (`ReconciliationRecords.kt`) lists payments
    and refunds only. The original payment still matches (REFUNDED counts as moved). The
    three-way join is keyed by end-to-end ID alone, and a pacs.004 carries the original
    end-to-end ID plus a return ID (RtrId) that only the merchant's bank assigns. Ask the
    pilot bank and iBURAQ:
    1. How a return appears in iBURAQ's daily file (its own row? which ID? a message type column?).
    2. How the merchant's bank lists it in the records its connector forwards (ADR-0035).
    3. Whether the return's RtrId reaches the payer's bank in the camt.029 or pacs.004, so the
       connector could report it with the recall's answer.
    Then: add the return to the engine's export (kind `return`, the merchant's bank as debtor,
    the amount the bank returned), let `Matcher.kt` treat a completed return like a refund,
    key the join by what the answers give, and change the simulators to match. One ADR.
  - **Card payments.** No recall or retry on the card rail; refunds of card payments are still
    refused. Both wait for acquirer refunds and chargebacks.
  - **Dashboard refunds and the merchant's terms.** The bank asks for a refund on the merchant's
    behalf; confirm with a pilot bank and its merchants that this matches the merchant
    agreement before production.
  - **Pull requests above 400 lines.** Part 5g (3/7) is 456 lines, (4/7) 760 and (5/7) 619: the
    bank sim, iBURAQ and engine changes each needed their tests in the same commit. Review them
    in the order of their commits.

- Risk thresholds under the iBURAQ cap (ADR-0048):
  - **FacePal's ILS defaults.** With customers capped at 1000.00 a payment, the default
    `new_device_hold_from` (2000.00) can never apply and `high_value_from` (1000.00) applies only
    at the cap. Sandbox Bank B lowers the hold to 1000.00 so the tests reach High. The fraud
    lead decides whether to lower the defaults in `RiskPolicy.DEFAULT_LIMITS` (USD, EUR and JOD
    have the same question against their caps), with the risk model's evaluation behind it.

## Stage V: what is not built yet

Stage V is built (docs/stages/V.md); these were left out on purpose and are recorded there.

1. **Card settlement.** Card payments never cross iBURAQ (ADR-0035), so nothing matches them
   against the acquirer's settlement files. Start from the acquirer simulator in `sim/` (stage
   T) for a file format, add it as a fourth source in `services/reconciliation` (`Parsers.kt`,
   `Matcher.kt`, ADR-0034's rules table and a new ADR), and seed card breaks in
   `MillionPaymentDayTest`.
2. **Narrower lakehouse access** (ADR-0039): Trino row filters or a user per cell, and the
   reports build's Kubernetes API egress narrowed to each cluster's API addresses.
3. **Milestone 2**: a session with real devices, after the face models are chosen and the
   sample app can select `NativeFaceReader` (docs/evidence/milestone-2.md).

## Stage W: what is left (built locally, not done)

Stage W's seven parts are built (docs/stages/W.md, ADR-0051). Items 1, 5, 8, 9, 13 and 17
keep its "done when" items open; the rest are notes for review and staging.

1. **The staging load column.** 2,000 payments a second across four cells and 1,000 a second on
   one cell need staging (four cells, a load generator next to the edge). `tests/load/README.md`
   has the commands; one k6 cannot hold every phone at those rates, so split the run over load
   generators by `CUSTOMER_OFFSET`. Locally, 20 a second passes and 25 runs out of CPU
   (ADR-0051, As built).
2. **The scenario mix.** `MIX=70,25,5` (in store, online, refunds) is an assumption; replace it
   with the launch banks' forecast.
3. **The engine's worker parallelism in a cell.** `WORKER_PARALLELISM` defaults to 8, under the
   10-connection pool. Size the two together in staging at 1,000 a second per cell.
4. **Part 2 is above 400 lines** (about 1,260 without the evidence files): the k6 script, its
   local harness and the ledger check only prove anything together. Review in this order:
   `tests/load/lib/plan.js`, `payments.js`, `ledger/`, the two scripts, then the engine worker.
5. **The chaos experiments have not run on a cluster.** `platform/chaos/run.sh pod|node|cell|site`
   in staging, each with the load running and the ledger check after. Check there that the
   `litmus-admin` role is enough and that the network-loss helper pods are allowed by the
   Kyverno policies in the litmus namespace.
6. **The local drill proves the money, not availability.** Each service runs once locally, so
   about 14% of approvals failed while a process was down (`chaos-local/`); in a cell other
   replicas carry them, which the pod and node experiments check.
7. **Not killed in the local drill:** Vault (dev mode keeps its transit keys in memory) and the
   iBURAQ simulator (its transfers live in memory). Staging covers Vault with the site loss.
8. **No YugabyteDB cluster is deployed by the platform.** The charts and Argo CD applications
   point the services at a database address, but nothing in `platform/` or `infra/` creates the
   three-location YugabyteDB cluster (only `platform/local/docker-compose.yml` runs a single
   node). Add it (operator or Helm chart, RF3 placement across Site A, Site B and the
   tie-breaker, backups to object storage) before the staging drills in
   `docs/runbooks/site-failover.md` and `docs/runbooks/backup-restore.md` can run.
9. **The database drills ran on PostgreSQL, not YugabyteDB.** The local drills
   (`db-drills-local/`) prove the services survive a slow, restored or switched database; the
   latency between the real locations, tablet leader moves and a YugabyteDB restore need the
   staging cluster. ADR-0003 stays open until that latency test runs.
10. **Part 3 is above 400 lines** (about 1,130 without evidence): experiments, their RBAC and
   Argo CD application, the engine gauges the probes read, and the local drill. Review in this
   order: `platform/chaos/experiments/`, `chaos_test.go`, `rbac/`, the engine gauges, then
   `tests/load/chaos-local.sh`.
11. **Part 4 is above 400 lines** (about 900 without evidence): the proxy, the three drills
   and two runbooks only prove anything together. Review `tests/load/dbproxy/`, then
   `tests/load/db-drills.sh`, then `docs/runbooks/`.
12. **One tap of 602 was refused in the local failover** (`db-drills-local/failover/k6.txt`):
   its request was on the connection the kill cut. No money moved for it, and POS core treats such a
   failure as worth repeating with the same Idempotency-Key (`pos/core/.../MerchantApi.kt`); check
   in staging that the terminal and the phone repeat it without the cashier starting again.

13. **Finding W4-07 (High) is fixed (part 5b, ADR-0052); what is left runs on a cluster.**
   Every service serves mutual TLS with its SVID and answers only the callers
   `contracts/callers.yaml` names; `make e2e` runs that way. The chart, SPIRE values, Kyverno
   policy and the rebuilt `platform/images/spiffe-helper` image were checked by rendering and by
   the policy tests only: on the first cluster, check that the SPIRE chart (0.24) enables its
   CSI driver with these values, that pods start once the helper's `/ready` passes, that the
   helper image built and signed by build-sign.yml runs as uid 65532 and renews the SVID, and that
   `require-workload-identity` refuses a Deployment without it. The image was not built here:
   the container blobs come from a host the proxy refuses and no Docker daemon runs. The hop not
   covered is finding W4-17 (the BFF to Keycloak with a client secret). The chaos and database drills were not re-run over mutual
   TLS (part 5b.4). Envoy to the router (W4-15) is fixed by ADR-0053, and on the first cluster
   also check that Envoy Gateway accepts `platform/edge/manifests/router-mtls.yaml` (the policy's
   status says so), that Envoy gets `spiffe://<td>/ns/edge/sa/envoy` from SPIRE over SDS, and
   that a request through the edge reaches the router; the patch and the cluster names follow
   Envoy Gateway v1.2.4's source and were not run against a live Envoy here.
14. **The Android screen-protection test did not run here** (`FlowTest`,
   `masvsPlatform3TheScreensCannotBeCapturedOrTappedThroughAnOverlay`). It and the fix compile
   and pass ktlint, but Robolectric's `nativeruntime-dist-compat` jar is served from a Maven
   Central CDN host this environment's proxy refuses. Run `make sdk-android` where that host is
   reachable.
15. **MASVS on real devices and the staging pen test.** The MASVS resilience controls (finding
   W4-13) and the stack checks over the real edge, with TLS and Envoy in front, need the device
   farm and staging. The checklists say which verdicts are local.
16. **Part 5 is above 400 lines** (about 1,100 without evidence and ID lists): the two
   checklists alone are 330 lines. Review `docs/security/findings.md` first, then the fixes
   (`libs/go/httpkit/`, `libs/service-kit/`, the connector, the BFF, the realm, the SDK screen),
   then `tests/security/`, then the checklists.
17. **Two 4.12 targets have no measurement yet** (`docs/evidence/W-report.md`). Availability
   (99.99% a month) needs production traffic. Live event display (< 2 s p95) has no stage W run:
   add a k6 or Playwright probe that times an event from the engine to the dashboard's live list
   in staging, add its output under `docs/evidence/W/`, and teach `scripts/w-report.py` to read it.
   Every staging cell of the report says "Not run yet" until staging runs.
18. **Part 6 is above 400 lines** (about 800 without the generated report and charts):
   `scripts/w-report.py` is 700 of them. Review its `targets()` and `done_when()` first (the
   verdicts), then `report()`, then the chart helpers, then `tests/evidence/`.
19. **Part 5b.1 is above 400 lines** (about 1,200; 520 of them tests): review
   `contracts/callers.yaml` first (who may call what), then `workload/Callers.kt` (zones and
   matching), then the `CallerFilter` and `ServerIdTrustManager` in `workload/WorkloadTls.kt`.
20. **Part 5b.2 is above 400 lines** (about 1,100; 410 of them tests and 130 the test CA):
   review `libs/go/workload/callers.go` against service-kit's `Callers.kt` first (they must agree),
   then `verify`, `ServerTLS`, `Authorize` and `clientTLS` in `workload.go`, then `source.current`
   (reloading).
21. **Part 5b.3 is above 400 lines** (about 640 changed; 290 of them tests): review the cell
   router's `router.go` and `device.go` first (it chooses the server for each request), then
   `services/token-service/workload.go` (the scheme port and the engine per cell), then the
   Kotlin `Application.kt` changes, which only swap the request factory.
22. **Part 5b.4 is above 400 lines** (about 680 changed; 220 of them tests and 160 the run
   script): review `tests/e2e/run.sh` first (which process gets which SVID, and the https URLs),
   then the edge stand-in's `cellSide` and `tunnel`, then `workloadtest.StackTransport`, then the
   two refusal tests in `tests/e2e/workload_test.go`. Not covered: the chaos and database drills
   (`tests/load/run-chaos.sh`, `run-db-drills.sh`) were not re-run over mutual TLS in this part;
   they use the same URLs and forwarders as the load run.
23. **Part 5b.5 is above 400 lines** (about 550 changed, most of it docs and the regenerated
   report): review `platform/security/kyverno/policies/require-workload-identity.yaml` and the
   chart's `deployment.yaml` and `spiffe-helper.yaml` first, then `scripts/policies.sh` (the
   rendered-chart check), then `platform/images/spiffe-helper/Dockerfile`.
24. **Part 5b.6 (W4-15) is above 400 lines** (about 620 changed; 230 of them tests and 120 the
   ADR and findings): review `platform/edge/manifests/router-mtls.yaml` and the SPIRE `edge-envoy`
   identity first (what Envoy presents and accepts), then the router's entry in
   `contracts/callers.yaml` and `apiServer` in `services/cell-router/main.go`, then the Kyverno
   rule `envoy-identity-is-reserved`.
25. **W4-16 is fixed (parts 5b.7a and 5b.7b, ADR-0054); what is left runs on a cluster.** The
   risk-model chart was checked by rendering (`ml/risk/tests/test_chart.py`) only. On the first
   cluster check that KServe (0.14) in RawDeployment keeps the predictor's native-sidecar
   `initContainers`, that its Service sends port 80 to the workload proxy (the first container),
   that the storage initializer still fills `kserve-container`, that predictor pods carry
   `serving.kserve.io/inferenceservice` (the NetworkPolicy selects on it), and that the engine's
   canary share follows `models.yaml` within a minute of a sync. Not done: Feast is not deployed
   by this repository (its callers entry and the engine's client are ready for the proxy); the
   `ml` zone is not yet under the default-deny, signed-image and `require-workload-identity`
   policies, which would also need the model image signed: `ml/risk/Dockerfile` is outside
   build-sign.yml's image list today. Part 5b.7a also fixed the cell-router, gateway-api,
   notifications and token-service images, which had not built since part 5b.3 (they did not
   copy `contracts/callers.yaml`, which the workload library embeds); no image was built here.
   Both parts are above 400 lines: review `platform/images/workload-proxy/main.go` and the
   `ml` entries in `contracts/callers.yaml` first, then `CanarySplit` and `V2RiskModel` in the
   risk engine, then the chart's `_helpers.tpl`.

## Stage X: what people must do (drafted in the repository)

Stage X is drafted: the PMA pack, the pen test scope, the liveness lab and bank test plans and
the PCI scoping are in `docs/approvals/`, checked by `tests/approvals/`. None of what follows can
be done by a coding agent; each item names its owner role, and the matching `TODO(role)` lines in
`docs/approvals/` say exactly what is missing.

1. **Submit the PMA pack and get written approval (milestone 3).** Owner: founder, with legal
   counsel. PMA-01 is a gap until the letter arrives; legal counsel first confirms the 16
   requirements against the instruction texts (the pack follows the summary in `techstack.md`).
2. **Provider contracts with the data-location clause (PMA-05)** and the **legal opinion for any
   provider abroad (PMA-06).** Owner: legal counsel.
3. **The Cloud Controls Matrix report (PMA-07).** Owner: security lead; the auditor writes it.
4. **The incident notification deadline and channel (PMA-12).** Owner: legal counsel; the
   incident runbook (stage Y) takes its number from here.
5. **The independent penetration test** from `docs/approvals/pentest/scope.md`, then the retest,
   with no open critical or high finding. Owner: security lead.
6. **The liveness lab test** from `docs/approvals/liveness-lab/test-plan.md`. It needs the face
   models chosen and signed first (milestone 2). Owner: ml-lead.
7. **The pilot bank's iBURAQ tests** from `docs/approvals/iburaq/test-plan.md`: 20 cases, run and
   signed by the bank. Owner: head of payments operations.
8. **Cards in the pilot or not** (`docs/approvals/pci-dss/scope.md`, "Decision: open"). If yes,
   the PCI DSS assessment of the `pci` zone. Owner: founder; record the decision as an ADR.
9. **The bank's own security and change approvals.** Owner: head of payments operations, with
   the bank.
10. **Log retention is 30 days, the design says 90** (`platform/observability/apps/values/loki.yaml`,
   PMA-13). Fixed in stage Y if this change lands there; otherwise still open.

## Stage Y: what is left

Part 1 (alert rules and runbooks, ADR-0055) and part 2 (production layout, paging, status
notices, config in pods, go-live pack, ADR-0056) are built and checked by `tests/runbooks/`,
`tests/golive/`, promtool and amtool. Not done:

1. **The rules have not run against a cluster.** On the first cluster: that the collector's
   `namespace` and `service_name` labels arrive on Go services' metrics, that kube-state-metrics
   and cert-manager publish the series `FacePalDeploymentUnavailable` and
   `FacePalCertificateExpiringSoon` read, and how noisy each threshold is with real traffic.
   Tune thresholds with evidence, never to silence a page. Owner: platform-lead.
2. **The cell's tested peak is the design target** (1,000 payments a second) in
   `facepal:cell_tested_peak_payments_per_second` until the staging load run measures it.
   Owner: platform-lead.
3. **No alert for the SPIRE server, Vault, Kafka or YugabyteDB themselves**; their charts bring
   their own rules, which need reviewing and a runbook each before go-live. Owner: platform-lead.
4. **The local stack's Prometheus loads no rules**; the rules are tested with promtool only.
5. **Part 1 is above 400 lines** (about 1,500, most of it the 16 runbooks): review
   `platform/observability/rules/facepal-alerts.yaml` and ADR-0055 first, then service-kit's
   `MetricsDefaults` (every Spring meter changes), the engine's `PaymentStates`, the collector
   values, then the runbooks.
6. **Site A is not built.** Its hardware, rack and network are not chosen;
   `infra/live/production/site-a/README.md` lists what is needed. `make` targets are ready to
   reuse once the hardware is known. Owner: platform-lead.
7. **Every Kubernetes node group is tainted** (edge, cell, pci) in the k8s module, so add-ons,
   data services and the `ml` zone have no node to land on in production. Add an untainted
   system group (or tolerations) in the module before the first apply; it is a red-zone change.
   Owner: platform-lead.
8. **No operator renders platform Secrets from Vault.** `alertmanager-receivers` and
   `grafana-oauth` are named in values but nothing creates them (External Secrets or the Vault
   agent). Owner: platform-lead with security-lead.
9. **The on-call tool is not chosen.** Receivers are webhooks with URLs in a Secret; the
   operations team picks the product and fills the Secret. Owner: head-of-payments-operations.
10. **Production merchants must not come from the simulator seed** (`sim/seed/data/merchants.yaml`); they are
    loaded through merchant onboarding from the pilot bank's list before go-live. Owner: head-of-payments-operations.
11. **Status notices are manual.** A notice is a reviewed commit; no alert raises one, and a
    notice takes a review and an Argo CD sync (minutes). Owner: platform-lead.
12. **The config ApplicationSet for edge and pci is not run on a cluster**, nor are the
    generated ConfigMaps mounted in a real pod. Owner: platform-lead.
13. **Key ceremonies (Y.2) are for people only.** `docs/golive/key-ceremony.md` is the script;
    nothing was generated. Owner: security-lead with the bank's key custodians.
14. **The production apply, the smoke payment and the game day (Y.5) are not done.** They need
    the hardware, the bank's private links and staff accounts; `docs/golive/` has the
    procedures and the checklist. The retention for the audit bucket (3,650 days) waits for
    legal counsel. Owners: platform-lead, head-of-payments-operations, legal-counsel.
15. **Part 2 is above 400 lines** (about 1,300). Review order: ADR-0056, `scripts/env.sh`,
    `infra/live/production/`, the chart and `scripts/config-maps.py`, the engine's
    `StatusNotices`, Alertmanager values, then `docs/golive/`.

## Stage Z: what is left (tools built, pilot not run)

The daily summary, the rollout ladder, the cohort file and the tenant readiness check are built
(ADR-0057) and tested by `tests/pilot/`. Not done:

1. **The staff cohort is built (ADR-0058) but untried in a bank's app.** The pilot bank's app
   must call `setCohort("staff")` after its sign-in and clear it on sign-out, and ship the SDK
   release that reads cohorts before `sdk.min_version` is raised for the staff step. Not checked
   here: the Android `facepal` library and the iOS UIKit layer that carry `setCohort` (no Android
   SDK here; UIKit does not build on Linux); the rules under them are tested on both. The
   Integrations page shows cohorts read only (ADR-0059). Owner: mobile lead with the pilot bank.
2. **Reports are exported by hand each morning.** Fetching them needs an operations read client
   on gateway-v1; today only the bank's BFF client may call it (platform/security, red zone).
   Owner: platform-lead with security-lead.
3. **Operations agents (Z.3) are not built** beyond the summary's proposals: investigation
   drafts for fraud alerts and exception repair proposals need case-level reads behind the
   bank's approval and their own ADR. Owner: head-of-payments-operations with fraud-lead.
4. **The rollout limits and minimum days are proposals** in `ops/pilot/rollout.yaml`; the
   founder, the fraud lead and the pilot bank must agree them, and the "agreed observation
   period" for the service level objectives. Owner: founder.
5. **Customer feedback is not in the summary**; it needs the bank's complaint and app-review
   feed. Owner: head-of-payments-operations.
6. **The pilot has not run**: no step taken, no second bank onboarded, no new cell. The cell's
   tested peak is still the design target (stage Y item 2). Owners: founder, pilot-bank,
   platform-lead.
7. **The threshold review checks the SDK floors but not the evaluation harness**; running
   `make facereader` at a proposed value is a person's step. Owner: ml-lead.
8. **Stage Z is above 400 lines** (about 870). Review order: ADR-0057, `ops/pilot/rollout.yaml`,
   `ops/pilot/pilot_summary.py` with `tests/pilot/test_pilot_summary.py`, `ops/pilot/tenant_ready.py`,
   then `docs/pilot/README.md`.
9. **The staff cohort change is above 400 lines** (about 530). Review order: ADR-0058,
   `contracts/sdk-settings.schema.json` and the vectors, payment-request `SdkSettings`, the Android
   then iOS `Settings` and `Session`/`Core`, then the pilot tools and docs.
10. **The rollout form changes only the share, the groups and the kill switch (ADR-0060).**
    Thresholds, the oldest SDK version and the fallback stay FacePal's (tenant file); the rest of
    IN-04's form is not built. The history and rollback (IN-05, ADR-0061) cover the rollout
    only; a rollback is a new approved change and is not marked as one in the history (its
    reason is in the audit log). The cohort file is still a reviewed change after a dashboard step. How many phones hold each
    change is shown as counts (`getSdkDeviceSummary`, ADR-0062); the per-device list
    (`listSdkDevices`) stays unserved on purpose, and the SDK's error rate is unmeasured. Not run here: the BFF to gateway-api to
    payment-request path over workload TLS in the e2e harness, read or write; each hop is tested
    on its own. Owner: dashboard lead with the mobile lead.
11. **The rollout card change is above 400 lines** (about 550, a third of it tests). Review order:
    ADR-0059, `contracts/openapi/gateway-v1.yaml` and `contracts/callers.yaml`, payment-request
    `SdkSettings.view` and `GatewaySdkController`, gateway-api `upstreams.yaml`, the BFF
    `Reads.sdkSettings`, then the web `Rollout` section.
12. **The rollout form is three commits, about 1,000 lines with tests.** Part 1 (contract,
    payment-request store, gateway-api owner) is about 480 lines; review ADR-0060 first, then
    `RolloutChanges.kt` and `SdkSettings.change`. Part 2 is the BFF action and the web form;
    part 3 the pilot summary's `--rollout` and these docs.
13. **The rollout history is two commits, about 700 lines with tests.** Review ADR-0061, the
    contract's `listSdkSettingsHistory`, then `SdkSettings.history` and the web `RolloutHistory`.
14. **Phones per rollout version (ADR-0062) is three commits, about 900 lines with tests.** Part 1
    (schemas, payment-request signing, both SDKs, trust engine) is a red-zone change; review
    ADR-0062 first. `facepal.face_check.v1` carries `settings_version` (a fourth commit), but the
    lakehouse does not take in face check events, so no report counts by version. Left out: a
    single face check on the dashboard does not show it; enrolment sends none. Release order matters: risk engine, then
    trust engine and payment-request, then the SDKs (each reader refuses unknown fields). The
    count comes from phones and can be lied about by a tampered one; it is a gauge, not a control.
    The FacePal iOS target (SwiftUI screens) changed one pattern and was not compiled here; the
    macOS CI job judges it. Owner: dashboard lead with the mobile lead.
15. **Disputes (ADR-0063) are seven commits, about 1,500 lines with tests.** Review ADR-0063,
    the contract and `exception.avsc` (red zone), then the engine's `V16__disputes.sql`,
    `Exceptions.openDispute` and `Payments.openDispute`, then the lakehouse's `stg_disputes`.
    Left out on purpose:
    - **The call centre (CSA) cannot open a dispute.** It has no `payment.inquiry` in the BRD
      matrix, so it asks operations. Give CSA `open_dispute` in the policy if the bank wants it.
    - **No reopening.** One dispute per payment, ever; a customer who comes back adds a note to
      the closed case's history. A second case on one payment needs a new decision.
    - **Card chargebacks are a link, not a flow.** The scheme case number is stored and shown;
      the chargeback itself is worked in the acquirer's portal. Connecting to the scheme's
      dispute API is its own stage with the acquirer.
    - **iBURAQ complaints** are recorded the same way, by channel; there is no iBURAQ complaint
      message to send yet.
    - **The risk level ignores disputes.** It stays on the refund rate (ADR-0044) until the
      fraud lead sets dispute bands; the dispute rate is shown beside it.
    - **A dispute counts in the month it was opened**, in the payment's currency; a merchant
      with disputes and no payments that month gets a line with no money and no rate.
    - **RP-29's "closed in time"** uses EX-08's due time from ADR-0028; the regulator's own
      complaint deadline, if different, is to be confirmed by the compliance officer.
    Release order: the transaction engine, then gateway-api and the BFF in one window, then the
    web console; the reconciliation service and dbt any time after the engine. Owner: dashboard
    lead with head-of-payments-operations.
16. **The Windows scripts (ADR-0064) were checked with PowerShell 7 on Linux only.** No Windows
    machine was at hand. The `windows-scripts` workflow covers most of the list below on a
    Windows runner. It was started by hand (run 50655071412): the Linux job and the Windows
    PowerShell 5.1 job passed, the contracts suite included. The PowerShell 7 job hung in its
    Kotlin database step: on Windows the postgres server kept `pg_ctl`'s output pipe open, so
    `LocalPostgres` waited for it forever. It now sends that output to a file, and the Windows
    jobs have a 45-minute limit. The next run (50663052161) passed all three jobs, the Kotlin
    database tests on Windows included. Not tried by any run: Windows PowerShell 5.1 itself (the syntax is
    checked by parser tokens and PSScriptAnalyzer's 5.1 rule), `cmd` running the `.bat`
    launchers (checked as text), `winget` installs, `icacls` on the secret files, the EDB
    installer's PostgreSQL for `LocalPostgres`, and a real `prepare-all`, `start-server -All`
    and `test.bat` run. To do, in order:
    - Run `setup.bat -Group all`, `prepare\prepare-all.bat -DryRun`, then `test.bat` on a
      Windows 11 machine and fix what differs.
    - Read the first `windows-scripts` run and fix what fails. Not in it yet: the whole Go suite
      on Windows (`test.bat -Suite go`), which may hit Unix-only test code, and `winget`
      installs (runners have the tools already).
    - The connector's installer is Linux only (systemd); `prepare-connector` builds and checks the
      binary. A Windows service install for the connector is not planned: banks run it on Linux.
    - The end-to-end run, the load, chaos and database drills and the Kyverno tests run through
      WSL (`e2e.bat`); the WSL distribution needs the Linux tools CI installs.
    - The bash scripts' `make` targets for the phone SDKs, POS and FaceReader have no Windows
      script; Android Studio and the C++ toolchain are set up by hand.
    Owner: platform lead.
17. **The project website (ADR-0065, ADR-0066).** Published by `.github/workflows/pages.yml`
    at https://abuwalid1998.github.io/FacePal-GateWay/ since the owner switched Pages on
    (Settings, Pages, Source: GitHub Actions). Left:
    - The browser test runs in Chromium only; Safari (iOS) and Firefox were not tried. The
      scroll code uses `position: sticky`, `svh` units and `color-mix()`, all in current
      Safari and Firefox.
    - The founder's photo: the page shows a monogram. Add a photo to `site/assets/` if wanted.
    - The CV's phone number is deliberately left off; the email, GitHub and city are shown.
    - A custom domain (a `CNAME` file in `site/`) if FacePal gets one.
    - **Activate the apply form (ADR-0067).** On 2026-12-21 FormSubmit still answered "This form
      needs Activation", so no application is delivered yet. Its emails (from
      submissions@formsubmit.co) land in Gmail's Spam: open "Activate Form" there, press the
      button, mark the email "Not spam", and add a Gmail filter for that sender with "Never send
      it to Spam". Then send a test application and check it arrives. Optionally put
      FormSubmit's random alias in the form's `action` to keep the address out of the page
      source.
    - Applications are emailed, not stored. A stored intake with consent, retention and a CRM
      needs a backend and its own ADR.
    - The plans show the fee rates only; volume thresholds for each plan, and any monthly or
      set-up fees, are not defined in the repository yet.
    Owner: founder.

## Housekeeping

- An empty `/policy` directory was left on the build machine by a failed script during part
  4g (outside the repository). Remove it with `rmdir /policy` if it is still there.
