# Game day (stage Y.5)

Owner: platform-lead. On-call runs a game day before go-live, in staging built like production,
during working hours, with the bank told in advance. The point is people, not software: can the
person on call find the runbook, follow it, and tell the bank, without help?

## Who

- A facilitator (platform lead) who injects failures and keeps time; not on call that day.
- The on-call pair for the first pilot week, who must not see the plan.
- An observer from payments operations who plays the bank's desk.

## Scenarios (pick at least four, one from each group)

| Group | Failure injected | Alert expected | Runbook |
|-------|------------------|----------------|---------|
| Service | Scale payment-request to 0 in a cell | FacePalDeploymentUnavailable | [deployment-unavailable](../../platform/runbooks/deployment-unavailable.md) |
| Service | Release an image that answers 503 on approvals | FacePalErrorBudgetBurnFast | [error-budget-burn-fast](../../platform/runbooks/error-budget-burn-fast.md) |
| Bank | Stop the bank simulator's connector health | FacePalConnectorDown | [connector-down](../../platform/runbooks/connector-down.md) |
| Bank | iBURAQ simulator scenario `drop-pending` for every payment | FacePalIburaqDown, then FacePalUnknownStatusStuck | [iburaq-down](../../platform/runbooks/iburaq-down.md) |
| Risk | Scale the risk model predictor to 0 | FacePalRiskModelUnavailable | [risk-model-unavailable](../../platform/runbooks/risk-model-unavailable.md) |
| Site | The chaos experiment `site-loss` (platform/chaos) | several | [site-failover](../runbooks/site-failover.md) |
| People | The pager does not answer within 5 minutes | escalation to the second on call | [incident](../runbooks/incident.md) |

## For each scenario, record

- when the failure started, when the page arrived, when on call acknowledged it;
- when on call opened the right runbook, and whether its steps worked as written;
- when the bank's desk was told and a status notice posted (rehearsal notice only);
- when service was restored, and whether any payment was lost or doubled (the ledger check).

## After

Every runbook step that did not work as written is fixed the same week. The game day passes when
each scenario was handled from its runbook without the facilitator's help. TODO(platform-lead):
date, participants and results go into the go-live record.
