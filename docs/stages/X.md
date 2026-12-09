# Stage X: External certification and approvals

Status: Not started

Goal: Every outside party that must say yes has said yes

Depends on: W, R

Build: PMA approval pack: hosting plan, provider contracts, Cloud Controls Matrix compliance report, data flows, business continuity plan; independent penetration test; liveness lab test of the FaceReader against ISO/IEC 30107-3; iBURAQ end-to-end tests with the pilot bank; PCI DSS evidence if stage T is in scope; the bank's own security and change approvals

Tasks:

- [ ] X.1 docs/approvals/pma-pack/ one file per requirement
- [ ] X.2 Penetration test and liveness lab
- [ ] X.3 iBURAQ end-to-end tests with the pilot bank
- [ ] X.4 PCI DSS evidence if stage T is in scope

Agent prompt:

```text
Read docs/design/, docs/evidence/ and the PMA instructions summarised in docs/design/techstack.md. Draft docs/approvals/pma-pack/ with one file per requirement, each linking to the evidence that meets it. Mark every gap as TODO with an owner. Do not invent test results.
```

Done when:

- [ ] Milestone 3: written PMA approval
- [ ] penetration test and lab reports with no open critical or high findings
- [ ] the pilot bank signs off its iBURAQ tests

Human review: Founder, solution architect, security lead, legal counsel

Notes from the plan:

The agent helps here by drafting evidence documents from the repository (architecture, data flows, control lists, test reports). People own every submission and every conversation with the PMA, the lab and the bank.

What was built and what changed from the plan:

_Filled in when the stage is done._
