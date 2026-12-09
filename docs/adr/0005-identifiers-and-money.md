# ADR-0005: Prefixed random identifiers and decimal-string money

- Status: proposed (solution architect review)
- Date: 2026-12-09
- Deciders: solution architect
- Stage: C

## Context
The BRD examples use `pay_01JF8Q2K9D4X`, `evt_01JF8Q2M7Y3N` and end-to-end IDs like
`FPL20261209081401A7`. Sequences are hot spots in distributed SQL (ADR-0003). Money must never be
a float.

## Decision
- IDs: a type prefix (`rq_`, `pay_`, `dev_`, `fp_`, `evt_`, `ex_`, `ref_`, `wh_`) plus a
  26-character Crockford base32 ULID. A payment shares its request's ULID (`rq_X` ↔ `pay_X`).
- End-to-end ID: `FPL` + `yyyyMMddHHmmss` (UTC) + 2 random base32 characters (max 35 chars,
  ISO 20022 limit). **Amended by ADR-0016:** 16 random characters; 2 collided within a second.
- Money: JSON string matching `^(0|[1-9][0-9]{0,11})\.[0-9]{2}$` plus a three-letter ISO 4217
  code. Kotlin parses to `BigDecimal` with scale 2; Go to int64 minor units.

## Consequences
Amounts always carry two decimals ("120.00"), which matches ILS, JOD and USD. A currency with
other minor units would need a contract change.
