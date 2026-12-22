# Stage X: External certification and approvals

Status: Drafted in the repository; every approval, test and signature is with people (skipped.md, section 3)

Goal: Every outside party that must say yes has said yes

Depends on: W, R

Build: PMA approval pack: hosting plan, provider contracts, Cloud Controls Matrix compliance report, data flows, business continuity plan; independent penetration test; liveness lab test of the FaceReader against ISO/IEC 30107-3; iBURAQ end-to-end tests with the pilot bank; PCI DSS evidence if stage T is in scope; the bank's own security and change approvals

Tasks:

- [x] X.1 docs/approvals/pma-pack/ one file per requirement (drafted; legal counsel confirms the list)
- [ ] X.2 Penetration test and liveness lab (scope and test plan written; the tests are run by outside firms)
- [ ] X.3 iBURAQ end-to-end tests with the pilot bank (test plan written; the bank runs and signs it)
- [ ] X.4 PCI DSS evidence if stage T is in scope (scoping written; whether cards are in the pilot is open)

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

Built in one part, documents and their checks only; no code changed.

- `docs/approvals/pma-pack/`: a README and 16 files, PMA-01 to PMA-16, one per requirement in the
  PMA summary in `docs/design/techstack.md`. Each has the same four sections (requirement, how
  FacePal meets it, evidence, gaps) and a status: 1 met in the repository (PMA-10, data flows),
  10 partly met, 5 gaps (PMA-01 the approval itself, PMA-05 data location in contracts, PMA-06
  the legal opinion, PMA-07 the Cloud Controls Matrix report, PMA-12 the notification deadline).
  Every gap is a `TODO(role)`; no file claims an outside result.
- `docs/approvals/pentest/scope.md`: scope and rules of engagement for the independent pen test,
  every edge hostname and every OpenAPI contract named, plus the internal foothold test.
- `docs/approvals/liveness-lab/test-plan.md`: the ISO/IEC 30107-3 lab plan with every attack
  species from `ml/facereader/attack-kit` and its minimum presentations, APCER and BPCER.
- `docs/approvals/iburaq/test-plan.md`: 20 cases for the pilot bank, one for every failure the
  iBURAQ and bank simulators can produce plus a recall accepted and two day-after checks; the
  expected outcome is what the code does today; the bank's result column is empty until signed.
- `docs/approvals/pci-dss/scope.md`: the cardholder-data scope if cards are in the pilot (the
  `pci` namespace, `services/token-service`, the acquirer link); the decision is open with the
  founder.
- `tests/approvals/` (41 tests, in `make test-evidence`): every link resolves, every TODO names
  an owner role from a fixed list, every PMA file has the four sections and a known status, the
  README lists every file, the pen test scope keeps up with the edge and the contracts, the lab
  plan with the attack kit and the bank plan with the simulators.

Changed from the plan: the PMA requirement list comes from the summary in `techstack.md`, not
the PMA's instruction texts, which are not in the repository; legal counsel confirms it. Loki
keeps logs 30 days against the 90 days in the design (PMA-13 gap, to fix in stage Y).
