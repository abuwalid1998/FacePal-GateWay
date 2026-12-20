# ADR-0058: Cohorts in the signed settings, named by the bank's app, let staff pay first

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, security lead, mobile lead, the pilot bank
- Stage: Z (Z.1)

## Context

The pilot rolls out to staff first, then 1%, 10%, 50% and 100% of the pilot bank's customers
(ADR-0057). The SDK decides from the signed settings: it places each installation in a bucket
from a hash of the bank and a random installation ID, and offers FacePal when the bucket is under
`rollout_percent`. That cannot pick out staff: at 0% nobody can pay. The staff step needs a way
in for named customers without FacePal holding a list of the bank's employees, and without
publishing anything about them in settings any phone can fetch.

## Options considered

1. **A staff build of the bank's app** with its own app ID, listed in the settings. Banks usually
   test with the same app ID (TestFlight, Play internal testing), so staff would need a second
   app; and the app ID list would be public.
2. **A staff list at FacePal** (FPIDs or installation IDs) with per-customer settings. The
   settings endpoint is public and signed per bank; per-customer settings need authentication,
   signing per customer, and FacePal would hold who is staff.
3. **Cohorts named by the bank's app.** The bank already knows which of its signed-in customers
   are staff. The settings carry `cohorts`, a short list of names such as `staff`; the bank's app
   calls `setCohort("staff")` after its own sign-in; the SDK offers FacePal when the bucket is
   under `rollout_percent` or the app's cohort is listed. FacePal learns nothing about who is
   staff, and the public settings name only the cohort.

## Decision

Option 3. `contracts/sdk-settings.schema.json` gains an optional `cohorts` (at most 8 distinct
names, `^[a-z][a-z0-9_]{1,19}$`); `sdk.cohorts` in the tenant file feeds it (payment-request signs
it, empty when the bank sets none). Both SDKs read it, refuse settings whose `cohorts` is not such
a list, and keep the app's cohort in memory only, so it never outlives the bank's sign-in. The
kill switch, expiry and the minimum SDK version are checked first: a cohort skips only the
rollout bucket. Shared cases in `contracts/examples/sdk-rollout.vectors.json` keep Android and iOS
in step. The pilot's staff step is `rollout_percent: 0` with `cohorts: [staff]`; the summary and
the tenant readiness check refuse a staff step or a new bank without it.

## Consequences

- The rollout was never a security control and still is not: a tampered app could claim a cohort,
  as it could already skip the bucket. Every payment still needs the device key, attestation, the
  face check against the bank's thresholds, the risk engine and the bank's own confirmation.
- Settings without `cohorts` stay valid, and SDKs released before this ignore the field (their
  parsers skip unknown claims), so staff on an old SDK version wait for the percentage. Raise
  `sdk.min_version` to the release with cohorts before the staff step.
- The bank's app must call `setCohort` after every sign-in and clear it on sign-out; the bank
  decides who is staff and answers for it.
- The dashboard's Integrations page (gateway-v1 "Device rollout") does not show cohorts yet.
