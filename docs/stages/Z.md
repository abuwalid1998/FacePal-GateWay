# Stage Z: Pilot, then scale

Status: Not started

Goal: Real customers paying with a look, safely, then more banks

Depends on: X, Y

Build: Rollout through the SDK settings: staff, then 1%, 10%, 50% and 100% of the pilot bank's customers; daily review of fraud, failures and customer feedback; the first operations agents (investigation drafts, exception repair proposals) behind approval; post-pilot backlog; the second bank onboarded from its tenant file; a new cell added when a cell passes 60% of its tested peak

Tasks:

- [ ] Z.1 Rollout staff, 1%, 10%, 50%, 100% through SDK settings
- [ ] Z.2 Daily pilot summary (propose, never apply)
- [ ] Z.3 Operations agents behind approval
- [ ] Z.4 Second bank from its tenant file; new cell at 60% of peak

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

_Filled in when the stage is done._
