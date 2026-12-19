# Stage W: Hardening: load, failure and security tests

Status: In progress (parts 1–6 of 7: ADR-0051, the k6 load tests with the ledger check and a parallel engine worker; the LitmusChaos experiments, the engine state gauges and the local chaos drill; the database drills (latency, restore, failover) and their runbooks; the ASVS level 3 and MASVS checklists, the stack security checks, the threat model review and the fixes it found, with finding W4-07 (High) still open; the evidence report `docs/evidence/W-report.md`, written from the outputs by `scripts/w-report.py`)

Goal: Evidence that the targets hold under load and when things break

Depends on: V

Build: k6 load tests to 2,000 payments per second across four cells; LitmusChaos experiments (pod, node, cell and site loss); failover drill between sites; backup restore drill; latency test between the three database locations; internal security tests (OWASP ASVS level 3 for the APIs, MASVS for the SDK); threat model review; fixes for everything found

Tasks:

- [ ] W.1 k6 scenarios to 2,000 payments per second
- [ ] W.2 LitmusChaos experiments
- [ ] W.3 Failover and backup restore drills
- [ ] W.4 ASVS level 3 and MASVS tests
- [ ] W.5 docs/evidence/W-report.md

Agent prompt:

```text
Read docs/design/ section 4.12 and docs/stages/W.md. Write tests/load with k6 scenarios for the in-store flow, the online flow and refunds at the target rates. Write LitmusChaos experiments for each failure listed. Produce a report in docs/evidence/W-report.md with charts and every result against its target.
```

Done when:

- [ ] Service level objectives met at 2,000 payments per second
- [ ] site failover with no lost payment and recovery under 5 minutes
- [ ] no open critical or high findings

Human review: Platform lead, security lead, solution architect

What was built and what changed from the plan:

_Filled in when the stage is done._
