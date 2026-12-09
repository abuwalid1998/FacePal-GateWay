# Stage I: Simulators: iBURAQ, bank and iDplus

Status: Not started

Goal: Realistic partners to test against long before a real bank is connected

Depends on: C, H

Build: iBURAQ simulator that accepts pacs.008 and answers pacs.002 (accepted or rejected), answers pacs.028 inquiries, can delay or drop answers, and writes a 00:00 reconciliation file; a bank orchestrator simulator with balances and limits; an iDplus simulator; scenario switches for every failure in the customer journey document

Tasks:

- [ ] I.1 sim/iburaq: pacs.008 in, pacs.002 out, pacs.028 inquiries
- [ ] I.2 Scenario switches through a header
- [ ] I.3 Reconciliation file at a configurable time
- [ ] I.4 sim/bank: balances, limits, holds
- [ ] I.5 sim/idplus
- [ ] I.6 A test per failure scenario

Agent prompt:

```text
Read contracts/iso20022/ and docs/design/customer-journey.md, section "When something goes wrong". Build sim/iburaq, sim/bank and sim/idplus as Go services from the template. Every failure in that section must be triggerable through a scenario header. Produce the reconciliation file at a configurable time.
```

Done when:

- [ ] Each failure scenario (no funds, over limit, timeout, reject, duplicate) can be triggered by a test

Human review: Solution architect; later checked against the pilot bank's iBURAQ test environment

What was built and what changed from the plan:

_Filled in when the stage is done._
