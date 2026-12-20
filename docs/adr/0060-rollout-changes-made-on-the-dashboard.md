# ADR-0060: Rollout changes are made on the dashboard, with a maker and a checker

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, security lead, fraud lead, dashboard lead
- Stage: Z (follows ADR-0058 and ADR-0059)
- Related: ADR-0045 (actions run by maker and checker), ADR-0057 (rollout ladder), ADR-0058
  (cohorts), ADR-0059 (rollout shown read only); BRD IN-04, IN-05, the "Bank mobile app SDK"
  table ("Rollout: ENG with FRM") and approval rule 5

## Context

ADR-0059 shows the bank app's rollout on the Integrations page. Every rollout step (staff, 1%,
10%, 50%, 100%) is still a reviewed change of `tenants/<bank>.yaml`, made by FacePal. The BRD
gives the rollout to the bank: the integration engineer changes it and the fraud manager
approves. The dashboard already has that pair as the action `change_sdk_settings`
(`putSdkSettings`, makers ENG, checkers FRM, 24 hours to approve). It had nowhere to go.

## Decision

1. **Only the rollout.** A dashboard change sets `rollout_percent`, `cohorts` and `kill_switch`.
   The minimum SDK version, the fallback and the face-check thresholds stay in the tenant file and
   change through review. A PUT that sends any of them must send the value in force; otherwise it
   is refused with 400 `SETTING_NOT_CHANGEABLE`. Weakening a face check (BRD rule 5) therefore
   cannot happen here.
2. **Kept by the signer.** payment-request keeps approved changes in `sdk_rollout_changes`, one row
   per version, with the maker's and the checker's subject IDs (never names). The highest version
   is applied over the tenant file. A change is signed at once: a signature is reused only while
   the settings are the same.
3. **The tenant file's kill switch always wins.** FacePal's emergency stop in the file turns the app
   off whatever the dashboard says. The bank's own kill switch is the dashboard's `kill_switch`.
4. **No lost updates.** `SdkSettings.version` counts approved changes, and 0 means the tenant file
   alone. A change carries the version it was made from. If another change was approved in
   between, it is refused with 409 `VERSION_CHANGED`, so an approval given late cannot undo a newer
   change. The insert is `ON CONFLICT DO NOTHING` on (bank, version), so two concurrent approvals
   cannot both apply.
5. **Checks on every hop.** The BFF checks the parameters before anyone is asked to approve.
   gateway-api verifies the signed maker and checker. payment-request checks again that both are
   present and different, under the Idempotency-Key.
6. **The contract grows, additively.** gateway-v1 `SdkSettings` gains `version` and `changed_at`
   (read only). gateway-api routes `putSdkSettings` to payment-request on the path ADR-0059 opened.

## Options considered

- **Make the approved change a pull request on the tenant file.** Rejected for now: the cell
  would need write credentials to the repository, and the bank would wait on FacePal's review
  for a change the BRD gives to the bank.
- **Let the dashboard change everything in the form IN-04 describes.** Rejected: thresholds and the
  minimum version need FacePal's range checks and evaluation (ADR-0057's threshold review). The
  rollout is what the pilot moves day to day.
- **Last write wins.** Rejected: a 24-hour approval window makes stale approvals likely.

## Consequences

- The bank steps its own rollout without a FacePal deployment, and the phone sees the step at its
  next settings fetch.
- The tenant file is no longer the only record of the step. After the first dashboard change, the
  file's `rollout_percent` and `cohorts` are the starting values, not the current ones. The pilot
  summary is told the live rollout (`--rollout`, the JSON the Integrations page reads).
- IN-05's history view and one-click rollback are not built. Every version is kept, and a
  rollback is a new change to the earlier values.
- Tests: payment-request (signing, precedence, version, maker and checker, refusals), gateway-api
  (owner and identities), the BFF (parameters and allowed actions), the web form, and the pilot
  summary.
