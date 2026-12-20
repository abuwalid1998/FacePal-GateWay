# ADR-0062: Phones report the rollout version they hold; the dashboard shows counts

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, security lead, mobile lead, fraud lead, dashboard lead
- Stage: Z (follows ADR-0060 and ADR-0061)
- Related: ADR-0020 (signed SDK settings), ADR-0040 (face checks kept by the risk engine),
  ADR-0058 (cohorts), ADR-0059 to ADR-0061 (the rollout on the dashboard); BRD IN-09

## Context

ADR-0060 lets the bank change the app's rollout, and ADR-0061 shows each change. A change takes
effect only as phones fetch new signed settings, which they cache for up to a day. Nothing records
which settings a phone holds, so the bank cannot see whether a change, or a rollback, has
reached its customers. IN-09 asks to see the rollout per device.

## Options

1. How FacePal learns what a phone holds: (a) log each anonymous `getSdkSettings` fetch;
   (b) the phone names the settings it applied in the evidence it already sends with each
   approval, and the server keeps it with the face check.
2. What the dashboard shows: (a) a list of devices with their version; (b) counts of devices by
   settings version and by SDK version.
3. Which number names the settings: (a) a hash of the signed payload; (b) the version of the
   approved dashboard change (ADR-0060), 0 for the tenant file alone.

## Decision

1(b), 2(b), 3(b).

- `contracts/sdk-settings.schema.json` gains optional `rollout_version` (whole number from 0).
  payment-request signs it: the version of the change in force, 0 when the tenant file alone sets
  the rollout. A rollback that restores earlier values is a new version, so the signature is
  made again even when the values are unchanged.
- `contracts/liveness-evidence.schema.json` gains optional `settings_version`. Both SDKs read
  `rollout_version` from the verified settings (refusing a value that is not a whole number from
  0) and write it into an approval's evidence after `sdk_version`. Enrolment sends none: a phone
  enrols once, and the count is of phones that approve.
- The trust engine accepts the field (still refusing every unknown one) and returns it in
  `face_check`; payment-request passes it to the risk engine, which keeps it with the face check.
- `contracts/events/face_check.avsc` (`facepal.face_check.v1`) gains `settings_version`, a
  nullable int with default null, after `sdk_version`: on `FACE_CHECK_COMPLETED` from
  payment-request (passed) and the risk engine (refused, when the evidence was read), and on
  `FACE_CHECK_LABELLED`, so labelled checks used for training say which settings applied. Old and
  new schemas read each other's events (tested with the registry's compatibility rules).
- gateway-v1 gains `getSdkDeviceSummary`: phones with a face check in the last 30 days, each
  counted once by its latest check, grouped by settings version and by SDK version, with those
  that reported none counted apart. The BFF serves it with the rollout's permission
  (`integrations.sdk`), and the Integrations page shows it beside the version in force.

## Options rejected

- 1(a): fetches are anonymous by design (ADR-0020), carry no device, and a fetch does not mean the
  settings were applied.
- 2(a): a device list puts customers' device IDs on a page whose readers need only to know how far
  a change has spread; the Customers module already shows one customer's devices to those allowed.
- 3(a): a hash means nothing to the bank and cannot be lined up with the history.

## Consequences

- Release order: the risk engine (migration V9; risk-v1 `FaceCheckContext.settings_version`) first,
  then the trust engine and payment-request, then the SDKs. Each reader refuses unknown fields,
  and payment-request sends the field only when a phone reported it. SDKs ignore unknown
  settings fields, so older phones accept the new signed `rollout_version`.
- A phone that has not approved within 30 days is not counted; the page says so.
- The version is not secret and comes from a phone, so a tampered phone can lie about it; the
  count is a rollout gauge, never a control. The settings themselves stay signed and enforced.
- gateway-v1 grows to 58 operations; the risk engine already admits gateway-api on
  `/internal/gateway/v1/**`, so `contracts/callers.yaml` is unchanged.
- `listSdkDevices` stays unserved (docs/stages/skipped.md). The lakehouse does not take in
  `facepal.face_check.v1` (ADR-0038 mirrors the four report topics only), so no report counts by
  version; the dashboard's count comes from the risk engine.
