# Stage Z: Pilot, then scale

Status: Tools built (ADR-0057); the pilot itself is run by people

Goal: Real customers paying with a look, safely, then more banks

Depends on: X, Y

Build: Rollout through the SDK settings: staff, then 1%, 10%, 50% and 100% of the pilot bank's customers; daily review of fraud, failures and customer feedback; the first operations agents (investigation drafts, exception repair proposals) behind approval; post-pilot backlog; the second bank onboarded from its tenant file; a new cell added when a cell passes 60% of its tested peak

Tasks:

- [ ] Z.1 Rollout staff, 1%, 10%, 50%, 100% through SDK settings (ladder, gates, cohort file and the staff cohort built, ADR-0058; the steps themselves are for people)
- [x] Z.2 Daily pilot summary (propose, never apply): `ops/pilot/pilot_summary.py`
- [ ] Z.3 Operations agents behind approval (only the summary's proposals; investigation drafts and repair proposals not built)
- [ ] Z.4 Second bank from its tenant file; new cell at 60% of peak (readiness check, procedures and the capacity alert built; no second bank yet)

Agent prompt:

```text
Read docs/stages/Z.md and the dashboard metrics. Each morning, summarise yesterday's pilot: volumes, approvals, declines by reason, face check results by group, exceptions and their state. Propose, never apply, changes to thresholds or rollout percentage, each with the evidence behind it.
```

Done when:

- [ ] Milestone 4: 100% of the pilot bank's customers enabled
- [ ] service level objectives met throughout an agreed observation period
- [ ] wrongly declined genuine payments under 0.5%
- [ ] no customer funds lost

Human review: Founder, the pilot bank, fraud lead

What was built and what changed from the plan:

Built (ADR-0057); the pilot itself has not run.

- `ops/pilot/pilot_summary.py` (Z.2): reads the reports the dashboard shows, exported as
  gateway-v1 ReportData files, for yesterday and for the time since the current step began, and
  writes a Markdown summary: volumes, declines by reason, face checks by step, device groups,
  fraud, genuine customers declined, exceptions and integrations. It then proposes the next step,
  staying, stepping back (when funds are lost) or a face check threshold review, each with its
  evidence and the exact change, and writes nothing else. Money and rates stay decimal strings.
- `ops/pilot/rollout.yaml` (Z.1): the ladder, minimum days and payments per step, and the
  stage's limits (genuine customers declined under 0.5%, no funds lost, 99.99% availability, no
  exception past due). `ops/pilot/cohorts.yaml` records each bank's step and start day; the
  summary refuses to run when it and the tenant file disagree.
- `ops/pilot/tenant_ready.py` (Z.4): lists what a bank's tenant file lacks before production
  (on the sandbox banks it names five gaps each).
- `docs/pilot/README.md`: the morning review, moving a step, a threshold review, the second bank
  and a new cell; the cell capacity runbook points to it.
- Tests: `tests/pilot/` (20, `make test-pilot`, in CI).

**Staff cohort (ADR-0058).** The signed settings carry `cohorts` (from `sdk.cohorts` in the
tenant file); the bank's app names its signed-in customer's cohort with `FacePal.setCohort`, kept
in memory only. A listed cohort gets FacePal whatever `rollout_percent` says; the kill switch and
minimum version still apply. Contract, payment-request, both SDKs (shared cases in
`contracts/examples/sdk-rollout.vectors.json`), the summary and the readiness check changed
together. FacePal holds no staff list.

**Rollout on the dashboard (ADR-0059).** The Integrations page shows the bank app's rollout read
only to the fraud manager, engineer and auditor: on or switched off, the share offered, cohorts,
the oldest SDK allowed, the fallback and the face-check thresholds. payment-request serves the
same values it signs; gateway-api routes `getSdkSettings` to it; gateway-v1 gained `cohorts` and
decimal-string `face_check` without a breaking change.

**Rollout changed on the dashboard (ADR-0060).** The bank's engineer proposes a new share, groups
or kill switch on the same page ("Change rollout"), sent with the version on screen; the bank's
fraud manager approves. gateway-api routes `putSdkSettings` to payment-request with the maker and
checker; payment-request refuses a stale version (409), keeps every version with who made and
approved it, and signs the new settings at once. FacePal's own kill switch in the tenant file
always wins; thresholds and the oldest SDK version stay FacePal's. The pilot summary takes the live
rollout (`--rollout`) and proposes the step as a dashboard change.

**Rollout history (ADR-0061).** Under the rollout, the page lists every approved change with
who made and approved it, ending with FacePal's starting values (gateway-v1
`listSdkSettingsHistory`, served by payment-request). "Roll back to change N" proposes that
version's values again through the same approval.

**Phones reached (ADR-0062).** The signed settings name the change they carry
(`rollout_version`); each approval's evidence echoes it (`settings_version`), and the risk engine
keeps it with the face check. Between the rollout and its history, the page says how many of the
bank's phones that approved in the last 30 days hold the change in force, then counts by change
and by SDK version, marking versions below the oldest allowed (gateway-v1 `getSdkDeviceSummary`).
Counts only; no phone is named.

Changed from the plan: the operations agents beyond the summary are not built (docs/stages/skipped.md, C12).
The reports can be fetched by `ops/pilot/fetch_reports.py` once a bank agrees (ADR-0087).
