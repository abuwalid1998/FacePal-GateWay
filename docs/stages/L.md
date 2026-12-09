# Stage L: Transaction engine

Status: Built, awaiting review

Goal: Every payment runs once, through the state machine, to a defined end

Depends on: I, J, K

Build: State machine from the solution design (Created to Final, with Held, Unknown, Declined, Rejected, Expired, Cancelled, Refunded); idempotency keys; timeouts per state; pacs.028 inquiries at 10, 30 and 60 seconds; compensation that releases holds; outbox events; routing to the bank simulator through a temporary connector stub

Tasks:

- [x] L.1 State and transition table with generated tests
- [x] L.2 Idempotency keys
- [x] L.3 Timeouts per state; pacs.028 inquiries at 10, 30 and 60 s
- [x] L.4 Compensation that releases holds
- [x] L.5 Outbox events
- [x] L.6 Connector stub routing to the bank simulator
- [x] L.7 tests/e2e/sandbox_payment proving milestone 1
- [x] L.8 Chaos test: kill pods mid-payment, never charge twice

Agent prompt:

```text
Read docs/design/ section 4.5 and contracts/events/. Build services/transaction-engine. Model the states and transitions as an explicit table in state/transitions.kt and generate tests from it so that every allowed and every forbidden transition is covered. Use the outbox for every event. Then write tests/e2e/sandbox_payment.spec that proves milestone 1.
```

Done when:

- [x] Milestone 1: a scripted phone approval runs through J, K and L to a credit in the iBURAQ simulator
- [x] every state transition has a test
- [x] a chaos test that kills pods mid-payment never charges twice

Human review: Solution architect and security lead (red zone)

What was built and what changed from the plan:

- `services/transaction-engine`: payments and an audit table (`payment_transitions`), a worker
  that claims due payments with `FOR UPDATE SKIP LOCKED`, `GET /v1/payments/{id}`, the internal
  hand-off and the bank callback. Payment requests hand approved payments over inside the
  approval transaction (503 `ENGINE_UNAVAILABLE` if the engine is down; the approval can be
  retried).
- L.1: `state/Transitions.kt`; `TransitionsTest` generates a test for each of the 169 state
  pairs, checks the table against design 4.5 and checks that money never moves backwards.
- L.2: every command and every bank call carries an Idempotency-Key; repeats return the first
  answer.
- L.3: CREATED 120 s, HELD 15 min, SUBMITTED 10 s (three attempts, same key), SENT 10 s, then
  inquiries at 10, 30 and 60 s after send and EX-01 if none gives an outcome.
- L.4: an unanswered instruction is cancelled at the bank; the payment is declined only when
  the bank confirms it never took the money (bank simulator: `POST
  /v1/instructions/{id}/cancellations`).
- L.5: events on `facepal.payment.v1`, `facepal.bank.v1`, `facepal.iburaq.v1` and
  `facepal.exception.v1` through the outbox; new type `PAYMENT_DECLINED`.
- L.6: `SimBankConnector` with account tokens (`acct_tok_<customer>_<n>`); the bank simulator
  resolves tokens, so the engine never holds an IBAN for the payer.
- L.7: `tests/e2e/milestone1_test.go`, run by `make e2e` (`tests/e2e/run.sh` starts PostgreSQL,
  Redis, Vault, SoftHSM, both simulators and the four services as processes): a scripted phone
  enrols, approves 87.50 ILS and the payment ends CREDITED with both balances moved; a revoked
  device is refused on the next approval.
- L.8: `ChaosTest` (60 payments, four workers, a bank that loses calls, callbacks and answers,
  duplicate callbacks; every payment ends, nobody is charged twice), and the e2e test kills the
  engine with `kill -9` mid-payment and checks that the payer is charged once.
- Changed from the plan (ADR-0016): the e2e test is Go (`milestone1_test.go`), not a `.spec`;
  inquiries count when answered and EX-01 is raised by time; the end-to-end ID's random part is
  16 characters (2 collided within a second, amends ADR-0005); field encryption moved to
  `libs/crypto-kit` so the vault and the engine share it.
- Fixed on the way: the FPID vault called the trust engine's evidence check without an
  Idempotency-Key, so every real enrolment failed (fakes in unit tests hid it; the e2e run
  found it, `EvidenceCheckerTest` now covers it); `make new-service` added a duplicate database
  line.
- Open: the bank simulator's in-cluster deployment (the engine's values point at a `sim`
  namespace); HELD, FINAL and REFUNDED drivers (risk, reconciliation, refunds); request status
  if the approval commit fails after the hand-off (ADR-0016 consequences); the real connector
  (stage O).
