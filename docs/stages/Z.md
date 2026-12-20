# Stage Z: Pilot, then scale

Status: Tools built (ADR-0057); the pilot itself is run by people

Goal: Real customers paying with a look, safely, then more banks

Depends on: X, Y

Build: Rollout through the SDK settings: staff, then 1%, 10%, 50% and 100% of the pilot bank's customers; daily review of fraud, failures and customer feedback; the first operations agents (investigation drafts, exception repair proposals) behind approval; post-pilot backlog; the second bank onboarded from its tenant file; a new cell added when a cell passes 60% of its tested peak

Tasks:

- [ ] Z.1 Rollout staff, 1%, 10%, 50%, 100% through SDK settings (ladder, gates and cohort file built; the staff cohort and the steps themselves are not)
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

Changed from the plan: the staff cohort, fetching the reports automatically and the operations
agents beyond the summary are not built (docs/stages/skipped.md, stage Z).
