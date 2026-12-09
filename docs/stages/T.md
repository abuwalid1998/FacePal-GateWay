# Stage T: Card token service (can follow the pilot)

Status: Not started

Goal: Customers can pay from a linked Visa or Mastercard without FacePal seeing card numbers

Depends on: K, L

Build: Token service in an isolated network segment; Visa Token Service and Mastercard MDES sandbox clients; token lifecycle; card path through the acquirer; PCI DSS controls and evidence

Tasks:

- [ ] T.1 Token service in an isolated namespace
- [ ] T.2 VTS and MDES sandbox clients
- [ ] T.3 Token lifecycle and card path through the acquirer
- [ ] T.4 Data loss prevention test for card-like numbers

Agent prompt:

```text
Read docs/design/ component 13 and docs/stages/T.md. Build services/token- service in its own namespace with strict network policies. Use scheme sandbox APIs only. Add a data loss prevention test that fails if any 13 to 19 digit card-like number appears in logs or databases outside the segment.
```

Done when:

- [ ] A sandbox card is tokenised, used for a payment and deleted
- [ ] a scan proves no card numbers exist outside the segment

Human review: Security lead, PCI assessor

Notes from the plan:

Account-to-account payments through iBURAQ are the pilot default, so stage T can move after the pilot if time is short.

What was built and what changed from the plan:

_Filled in when the stage is done._
