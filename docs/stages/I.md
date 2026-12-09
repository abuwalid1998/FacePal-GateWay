# Stage I: Simulators: iBURAQ, bank and iDplus

Status: Built, awaiting human review

Goal: Realistic partners to test against long before a real bank is connected

Depends on: C, H

Build: iBURAQ simulator that accepts pacs.008 and answers pacs.002 (accepted or rejected), answers pacs.028 inquiries, can delay or drop answers, and writes a 00:00 reconciliation file; a bank orchestrator simulator with balances and limits; an iDplus simulator; scenario switches for every failure in the customer journey document

Tasks:

- [x] I.1 sim/iburaq: pacs.008 in, pacs.002 out, pacs.028 inquiries
- [x] I.2 Scenario switches through a header
- [x] I.3 Reconciliation file at a configurable time
- [x] I.4 sim/bank: balances, limits, holds
- [x] I.5 sim/idplus
- [x] I.6 A test per failure scenario

Agent prompt:

```text
Read contracts/iso20022/ and docs/design/customer-journey.md, section "When something goes wrong". Build sim/iburaq, sim/bank and sim/idplus as Go services from the template. Every failure in that section must be triggerable through a scenario header. Produce the reconciliation file at a configurable time.
```

Done when:

- [x] Each failure scenario (no funds, over limit, timeout, reject, duplicate) can be triggered by a test

Human review: Solution architect; later checked against the pilot bank's iBURAQ test environment

What was built and what changed from the plan:

- `sim/iburaq`, `sim/bank`, `sim/idplus` as importable Go packages with thin `cmd/` mains (so
  the end-to-end test can run them in-process), one Dockerfile, Compose services, seeded by the
  `seed` job. Scenario catalogue and API in `sim/README.md`.
- Every failure in the customer journey that a partner causes has a scenario and a test: no
  funds, over the FacePal limit (step-up), daily limit, blocked account, duplicate, bank
  timeout and slow answer, iBURAQ unknown (resolved or still pending by pacs.028), merchant's
  bank reject, outages, identity not confirmed. Tests pass with `-race`, three runs in a row.
- Scenarios are chosen by the `X-Sim-Scenario` header or armed per IBAN/payment ID, so a test
  can set up a failure several hops away.
- A finding from the tests: a repeat with the same Idempotency-Key must return the first answer,
  not the current state; fixed in the bank simulator, and the same rule applies to stage L.
- Changed from the plan: the bank simulator plays every sandbox bank in one process, and its
  API (documented in `sim/README.md`) is what the stage L connector stub speaks. Simulators are
  not deployed per cell: the sandbox gets one set (to add with the sandbox apps).
- Camt.056/camt.029 recall handling in the simulators is left for the recall stage.
