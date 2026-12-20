# ADR-0059: The bank app's rollout is shown read only on the Integrations page

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, security lead, dashboard lead
- Stage: Z (follows ADR-0058)
- Related: ADR-0020 (signed SDK settings), ADR-0026 (dashboard BFF and gateway-api), ADR-0052
  (callers file), ADR-0057 (rollout ladder), ADR-0058 (cohorts); BRD IN-01, IN-04, IN-09 and the
  role table's "Mobile SDK settings" row

## Context

ADR-0058 put cohorts such as `staff` in the signed settings, set from the bank's tenant file. The
pilot steps through staff, 1%, 10%, 50% and 100% (ADR-0057), and the bank's people want to see
which step their app is on without asking FacePal. The BRD lists Mobile SDK settings under
Integrations (IN-09: show the settings pushed to the bank app) and gives the row to the fraud
manager (proposes), the integration engineer (approves) and the auditor (views).

gateway-v1 has had `GET /sdk/settings` and `PUT /sdk/settings` since stage C, with no owner (501).
Its `SdkSettings` schema predates ADR-0020 and ADR-0058: no cohorts, thresholds as JSON numbers,
and a fallback spelled `bank-confirmation` with no `none`.

## Decision

1. **Read only, from the signer.** payment-request, which signs the settings from the tenant file,
   serves `GET /internal/gateway/v1/sdk/settings` for the bank in `X-FacePal-Tenant`. The values
   are the ones the phone is signed: `min_version`, `rollout_percent`, `cohorts`, `kill_switch`,
   `fallback` and `face_check`. There is no signature and no device policy. gateway-api routes
   `getSdkSettings` there (`upstreams.yaml`), may reach payment-request (`allowEgressToServices`),
   and `contracts/callers.yaml` admits gateway-api to that one path alone.
2. **The contract grows; nothing is removed.** gateway-v1 `SdkSettings` gains `cohorts` (the
   same names and limits as `contracts/sdk-settings.schema.json`) and `face_check`, whose
   thresholds are decimal strings (`Threshold`, the same pattern). `fallback` gains `none`.
   `thresholds` stays, marked deprecated and never served, because removing or retyping it would
   break v1 (oasdiff: no breaking change, two warnings for the new enum value). The served
   fallback keeps the contract's hyphen: `bank_confirmation` in the tenant file is
   `bank-confirmation` here.
3. **Who sees it.** The BFF serves `GET /api/integrations/sdk` with the BRD's permission
   `integrations.sdk` (FRM, ENG, AUD), not `integrations.status`, which every role has. It keeps
   only the listed fields and the four threshold names. The page asks for it and shows nothing
   on 403, so the browser holds no copy of the role table. On any other failure it says the
   rollout could not be loaded.
4. **No change from the dashboard yet.** `putSdkSettings` keeps no owner. Rollout changes go
   through the reviewed tenant file (ADR-0058). Making them from the dashboard needs IN-04's form,
   IN-05's history and rollback, and a way for an approved change to reach the tenant file. All
   of that is left for later.
5. **The SDK stays under "Not monitored yet".** That list is about status signals (active
   devices, error rate, check time), which nothing measures yet. The rollout card shows settings,
   not health.

## Options considered

- **Serve the signed JWS and decode it in the BFF.** Rejected: it gives the dashboard a
  signature it has no use for, and the BFF would parse a phone format.
- **Retype `thresholds` to strings in place.** Rejected: a breaking change in v1, which the
  contract promises not to make.
- **Reuse `integrations.status`.** Rejected: it would show the face-check thresholds to every
  role, wider than the BRD's row.
- **Hide the card in the browser by role.** Rejected: custom roles (ADR-0045) would make the
  browser's guess wrong. The BFF's policy decides.

## Consequences

- The fraud manager, engineer and auditor see the pilot step on the page the BRD puts it on.
  The value comes from the same object that signs the phone's copy, so it cannot drift from it.
- Which devices hold the new settings (the rest of IN-09, `listSdkDevices`) is still not served.
- Tests: payment-request (the view and the internal path), gateway-api (owner and path; put has
  no owner), the BFF (the three roles, refusals, field list, gateway failure) and the web page
  (the card, kill switch, unknown cohort, hidden on 403, failure notice).
