# ADR-0069: One ceiling for customer limits, value saved per payment, and what left the watchlist

- Status: accepted
- Date: 2026-12-22
- Deciders: product owner, fraud lead, security lead
- Stage: U (follows ADR-0041, ADR-0043, ADR-0050)
- Related: BRD CU-04, FD-07, FD-09, RP-16, RP-18

## Context

Three gaps were left in `docs/stages/skipped.md` when the dashboard's modules were built:

1. `changeCustomerLimits` keeps a customer within the bank's limits and the iBURAQ caps, but
   `createEnrolment` stored whatever limits the bank sent.
2. The Fraud centre's "value saved" (FD-09) added a payment once per confirmed alert, while RP-16
   counts each payment once, so the two figures could differ.
3. The watchlist is replaced whole, so RP-18 forgot an entry, and its hits, once it was removed.

## Options

1. An enrolment above the ceiling: (a) refuse it with the ceiling named, as CU-04 does; (b) store
   the lower of the two and say so in the answer.
2. Removed watchlist entries: (a) a `removed_at` column on the list itself; (b) a second table for
   what left it.

## Decision

1(a), 2(b).

- `LimitCeiling` in the vault is the one check, used by both paths, with the same codes
  (`LIMIT_ABOVE_IBURAQ_CAP`, `LIMIT_ABOVE_BANK_LIMIT`, `LIMIT_CURRENCY_NOT_SUPPORTED`) and status
  422. payment-v1's `createEnrolment` documents the 422 (additive). A repeat of an enrolment that
  already succeeded still gets its first answer, even if the ceiling was lowered since.
- FD-09 takes a payment by its first confirmed alert in the period, exactly as RP-16.
- `fraud_watchlist_removed` keeps the entry with who removed it and when. RP-18 lists the entries
  removed since the period began beside the live ones, in a new last column `removed_at`, and
  counts a hit only for the time the entry was on the list.

## Options rejected

- 1(b): the bank would believe a limit that is not in force.
- 2(a): every match at assessment would have to skip dead rows, and an entry added again would
  collide with its own past on the primary key.

## Consequences

- A bank whose core sends limits above the ceiling at enrolment is now refused. Check the pilot
  bank's defaults before the release that carries this.
- Entries removed before migration V10 stay unknown.
- The vault's ceiling still reads the tenant file, not the fraud centre's rule overrides (FD-08).
