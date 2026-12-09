# Stage L: Transaction engine

Status: Not started

Goal: Every payment runs once, through the state machine, to a defined end

Depends on: I, J, K

Build: State machine from the solution design (Created to Final, with Held, Unknown, Declined, Rejected, Expired, Cancelled, Refunded); idempotency keys; timeouts per state; pacs.028 inquiries at 10, 30 and 60 seconds; compensation that releases holds; outbox events; routing to the bank simulator through a temporary connector stub

Tasks:

- [ ] L.1 State and transition table with generated tests
- [ ] L.2 Idempotency keys
- [ ] L.3 Timeouts per state; pacs.028 inquiries at 10, 30 and 60 s
- [ ] L.4 Compensation that releases holds
- [ ] L.5 Outbox events
- [ ] L.6 Connector stub routing to the bank simulator
- [ ] L.7 tests/e2e/sandbox_payment proving milestone 1
- [ ] L.8 Chaos test: kill pods mid-payment, never charge twice

Agent prompt:

```text
Read docs/design/ section 4.5 and contracts/events/. Build services/transaction-engine. Model the states and transitions as an explicit table in state/transitions.kt and generate tests from it so that every allowed and every forbidden transition is covered. Use the outbox for every event. Then write tests/e2e/sandbox_payment.spec that proves milestone 1.
```

Done when:

- [ ] Milestone 1: a scripted phone approval runs through J, K and L to a credit in the iBURAQ simulator
- [ ] every state transition has a test
- [ ] a chaos test that kills pods mid-payment never charges twice

Human review: Solution architect and security lead (red zone)

What was built and what changed from the plan:

_Filled in when the stage is done._
