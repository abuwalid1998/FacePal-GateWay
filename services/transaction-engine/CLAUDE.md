# services/transaction-engine

The transaction engine (design 4.5, ADR-0006, ADR-0016): runs every approved payment once,
through the state machine, to a defined end. `GET /v1/payments/{paymentId}` (payer or merchant
bank), `POST /internal/v1/payments` (hand-off from payment requests), `POST /v1/bank-results`
(payment-v1 `submitBankResult` from a bank's connector, only from the bank that was instructed)
and `POST /internal/v1/bank-results` (the simulator's callback, `bank-mode: sim`).

- `state/Transitions.kt` is the single source of truth for states, transitions and timeouts.
  `TransitionsTest` checks it against the table in docs/design/solution-design.md 4.5, so a
  change to one without the other fails. Red zone: solution architect and security lead.
- Every transition goes through `Payments.transition`: table check, audit row and outbox event
  in one database transaction. Never update `payments.status` anywhere else.
- Bank calls run outside transactions with fixed keys (`ins-`, `inq-<n>-`, `cxl-`); an answer is
  applied only if the payment is still in the state that made the call.
- Never decline a payment the bank may have sent: an unanswered instruction is cancelled, and
  only a confirmed cancellation declines it.
- Bank calls (`bank-mode: connector`, ADR-0019) are ES256 instructions signed with
  `instruction-key-1` in the HSM and sent over mTLS to the bank's connector: a new `jti` each
  time, the fixed key in `idempotency_key`. Only 2xx and 404 say anything about the money.
- The debtor account is a token, encrypted (Transit key `transaction-engine`, context = payment
  ID) and cleared on SENT. No IBANs, references or signatures in events or logs.

Commands: `./gradlew :services:transaction-engine:test` (PostgreSQL and a dev Vault; set
`VAULT_BIN` if `vault` is not on PATH; `CHAOS_SEED=n` replays a chaos run). `make e2e` runs
milestone 1 against every service as a local process.
