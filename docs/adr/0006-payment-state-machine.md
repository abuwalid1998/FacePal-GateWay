# ADR-0006: The payment state machine

- Status: proposed (solution architect and security lead review: red zone)
- Date: 2026-12-09
- Deciders: solution architect, security lead
- Stage: L

## Context
The development plan names the states "Created to Final, with Held, Unknown, Declined,
Rejected, Expired, Cancelled, Refunded". The original solution design section 4.5 was not in the
repository, so the intermediate states and transitions are defined here from the customer
journey ("How the money moves", "When something goes wrong") and the BRD (stations, BR-01 to
BR-07, EX-01 to EX-10).

## Decision
States and allowed transitions as in docs/design/solution-design.md section 4.5:
`CREATED, AUTHORISED, HELD, SUBMITTED, SENT, UNKNOWN, CREDITED, FINAL` on the main path and
`DECLINED, REJECTED, EXPIRED, CANCELLED, REFUNDED` as outcomes. `DECLINED` means refused before
money moved (trust, risk, analyst or bank business reject); `REJECTED` means iBURAQ or the
merchant's bank refused the credit after the bank sent pacs.008.

The table lives in code in `services/transaction-engine/src/main/kotlin/.../state/Transitions.kt`
and the tests enumerate every pair of states so each allowed and each forbidden transition is
covered.

## Consequences
Any change to the table is a red-zone change: it needs this ADR to be superseded and a security
review. Dashboard stations (BRD) are derived from states plus events, not stored separately.
