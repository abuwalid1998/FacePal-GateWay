# services/transaction-engine

The transaction engine (design 4.5, ADR-0006, ADR-0016): runs every approved payment once,
through the state machine, to a defined end. `GET /v1/payments/{paymentId}` (payer or merchant
bank), `POST /internal/v1/payments` (hand-off from payment requests), `POST
/internal/v1/bank-results` (bank callback).

- `state/Transitions.kt` is the single source of truth for states, transitions and timeouts.
  `TransitionsTest` checks it against the table in docs/design/solution-design.md 4.5, so a
  change to one without the other fails. Red zone: solution architect and security lead.
- Every transition goes through `Payments.transition`: table check, audit row and outbox event
  in one database transaction. Never update `payments.status` anywhere else.
- Bank calls run outside transactions with fixed keys (`ins-`, `inq-<n>-`, `cxl-`); an answer is
  applied only if the payment is still in the state that made the call.
- Never decline a payment the bank may have sent: an unanswered instruction is cancelled, and
  only a confirmed cancellation declines it.
- The debtor account is a token, encrypted (Transit key `transaction-engine`, context = payment
  ID) and cleared on SENT. No IBANs, references or signatures in events or logs.

Commands: `./gradlew :services:transaction-engine:test` (PostgreSQL and a dev Vault; set
`VAULT_BIN` if `vault` is not on PATH; `CHAOS_SEED=n` replays a chaos run). `make e2e` runs
milestone 1 against every service as a local process.
