# Skipped steps to return to

Work that was set aside to keep the stages moving. Each entry says where it was left, what is
already in place and where to start when we come back. Remove an entry once it is built.

## Stage U part 5: the remaining dashboard modules

Skipped on 2026-12-11, after part 4g (commit de5513f), at the product owner's request. Stage U
stays "In progress" until these are built and the BRD acceptance run is done.

Already in place: the BFF, OPA policy and maker-checker, sign-in, the six built modules, the
gateway-api verification of signed actor headers, and the end-to-end test (ADR-0026 to 0033).
Every gateway-v1 operation without an owner in `services/gateway-api/upstreams.yaml` answers
501 OPERATION_NOT_AVAILABLE, and the BFF fails such an action at once (ADR-0033).

To build, in BRD order (docs/design/dashboard-brd.md):

1. **Face recognition checks** (FC-01 to FC-06; BRD lines about 766 to 860).
   - gateway-v1: `listFaceChecks`, `getFaceCheck`, `labelFaceCheck` (schemas `FaceCheck`,
     `FaceCheckLabel`). Likely owner: the trust engine, under `/internal/gateway`.
   - Scores and context only; no image, template or embedding field anywhere (FC-05, CLAUDE.md).
   - Result labels Passed / Step-up / Failed / Blocked; attempt types FF-01 to FF-09.
   - Web: `/face-checks`, then set `built: true` for `face_recognition` in
     `web/dashboard/src/modules.ts`.
2. **Fraud centre** (FD-01 to FD-10).
   - gateway-v1: `getPaymentRisk`, `listFraudAlerts`, `updateFraudAlert`, `decideHold`,
     `createFraudCase`, `getFraudCase`, `updateFraudCase`, `getWatchlists`, `putWatchlists`,
     `listFraudRules`, `proposeRuleChange`.
   - Owners: `decideHold` maps to the transaction engine's hold decisions
     (`/internal/v1/payments/{id}/hold-decisions`, stage S); risk, alerts, cases, watchlists
     and rules to the risk engine.
   - Bands: Low 0-39, Medium 40-69, High 70-89 (hold up to 15 minutes), Critical 90-100.
     Scores shown only with `fraud_scores.view`.
   - Policy: `decide_hold` already exists (makers FRA, FRM, CMP; no checker).
   - Web: `/fraud`, then `built: true` for `fraud_centre`.
3. **Customers**, 4. **Merchants**.
5. **Administration**: users and where each role comes from, settings (IN-04), maintenance
   windows (IN-08).
6. **Notifications**, including email alerts.

Also left:

- The cell services that take dashboard refunds, recalls, inquiries and repairs. When they
  exist, change `tests/e2e/dashboard_test.go` to expect the approved refund to end DONE
  instead of FAILED with OPERATION_NOT_AVAILABLE.
- 25 of the 32 reports (7 run today).
- Exceptions EX-04 to EX-09: they come from reconciliation (stage V) and the connector's
  reports; once raised, check their allowed fixes in the dashboard.
- The BRD acceptance run with a pilot bank's operations and fraud teams.

How to add a served operation (rules from `services/gateway-api/CLAUDE.md`, red zone):
serve it under `/internal/gateway` plus the gateway-v1 path in the owning service, then add
the owner to `upstreams.yaml`, the service to `allowEgressToServices` in
`services/gateway-api/deploy/values.yaml`, and regenerate `operations.json` with
`go test ./services/gateway-api -run TestOperationsAreCurrent -update`. Record the owner
choice in an ADR. Test names start with the BRD requirement ID.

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

## Housekeeping

- An empty `/policy` directory was left on the build machine by a failed script during part
  4g (outside the repository). Remove it with `rmdir /policy` if it is still there.
