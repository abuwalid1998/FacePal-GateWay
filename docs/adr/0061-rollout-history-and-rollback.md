# ADR-0061: The rollout's history is read where it is kept; a rollback is a new change

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, security lead, fraud lead, dashboard lead
- Stage: Z (follows ADR-0060)
- Related: ADR-0045 (bank settings with history and rollback, IN-05's rule for settings),
  ADR-0059 (rollout shown), ADR-0060 (rollout changed on the dashboard); BRD IN-05

## Context

ADR-0060 lets the bank's engineer change the app's rollout with a fraud manager's approval, and
payment-request keeps every approved version in `sdk_rollout_changes` with who made and approved
it. IN-05 asks for every setting's history and a one-click rollback. Nothing serves the history,
so the dashboard cannot show it, and stepping back means retyping the old values.

## Options

1. Where the history is read: (a) the BFF's own action log (proposals, approvals and their
   parameters); (b) payment-request, which signed every version, through a new gateway-v1 read.
2. What a rollback is: (a) a new operation or a `rollback_to` field on `putSdkSettings`, the
   server copying the old values; (b) an ordinary `change_sdk_settings` proposal carrying the old
   version's share, groups and switch, made from the version in force.
3. Version 0 (the tenant file's values): (a) left out; (b) listed last, so the bank can return to
   FacePal's starting values.

## Decision

1(b), 2(b), 3(b).

- gateway-v1 gains `GET /sdk/settings/history` (`listSdkSettingsHistory`): approved changes
  newest first with `changed_at`, `changed_by` and `approved_by`, then version 0 with the tenant
  file's share, cohorts and own switch and nobody named. `limit` 1 to 100 (20 by default); the
  cursor is the last version shown. Additive: oasdiff reports no breaking change. gateway-api
  routes it to payment-request; `contracts/callers.yaml` admits gateway-api alone.
- The BFF's action log holds proposals that were never approved and runs on another database;
  payment-request holds exactly what phones were signed, so the history comes from there. The BFF
  reads it with the same permission as the rollout (`integrations.sdk`: FRM, ENG, AUD).
- "Roll back to change N" opens the same approval form, filled with version N's values and the
  version in force. Nothing new can be smuggled through a rollback: the same checks, the same
  maker and checker, the same 409 if the rollout changed meanwhile. The reason says why.
- A rollback is not marked as one in the history: it is a change like any other, and its reason
  is in the dashboard's audit log.

## Options rejected

- 1(a): it would show changes the cell never applied, and lose the ones made before the BFF's
  log was kept.
- 2(a): a second write path with its own checks for the same effect, and a contract change to
  `putSdkSettings`.

## Consequences

- The bank sees who changed its rollout and when, and steps back in one approved change.
- User IDs from the bank's directory are shown to the bank's own FRM, ENG and AUD, as the
  approvals inbox already does; they are not logged.
- Tests: gateway-api (owner, page forwarded), payment-request (order, paging to version 0,
  refusals), the BFF (permission and fields), the web table and the rollback form.
