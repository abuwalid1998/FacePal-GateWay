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

Face recognition checks (FC-01 to FC-06) were built on 2026-12-12 (ADR-0040), and the Fraud
centre (FD-01 to FD-10) the same day (ADR-0041, ADR-0042).

Still to build, in BRD order (docs/design/dashboard-brd.md):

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
- Fraud centre, left out of part 5b (ADR-0041):
  - **Account watchlists** (FD-07 names accounts). The risk engine never sees the debited
    account. Start by having the connector report it with the payment's outcome, then accept
    `account` entries in `Watchlists.kt` and in the BFF's `update_watchlists` check.
  - **P2 service levels in working hours.** They run on the clock until the bank calendar
    (BR-13) exists; then count only its working hours in `Alerts.kt`.
  - **The owners of `block_customer`, `request_recall` and `suspend_merchant`.** The case
    page offers them, and they answer 501 until the customer, payment and merchant services
    take them (they come with the Customers and Merchants modules).
  - **FacePal's confirmation of model-level proposals.** They wait as `AWAITING_FACEPAL`;
    nothing in FacePal's own console confirms them yet.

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
