# ADR-0073: The report builder works on a catalogue report's own rows

Date: 2026-12-22. Status: accepted. Stage U, part 5h.

## Context

RP-F6 (could): "choose fields, filters and grouping to save a custom report. Custom reports obey
the same masking rules."

## Options

1. What it works on: (a) the rows of one catalogue report, in the BFF; (b) a query language in
   gateway-v1; (c) free SQL on the lakehouse.
2. Who sees a saved report: (a) its owner; (b) everyone with the base report.
3. Changing one: (a) delete and save again; (b) edit in place.

## Decision

1(a), 2(a), 3(a).

- A saved report names its base, and either columns to show, or columns to group by and columns to
  add up, with at most five filters (is, is not, contains, at least, at most). `Shape.kt` applies it
  to the rows the base report returned, after the base report's own permission check and column
  allow-list. So masking needs no second rule.
- Only columns in `Shape.SUMMABLE` can be added up: no rates, percentiles, ages or peaks. Amounts
  must be grouped by currency. Totals are `BigDecimal`.
- A run keeps a copy of the shape in its parameters, so the file explains itself after the saved
  report is deleted. It is watermarked, hashed, kept and audited like any run.
- 50 saved reports a user. `POST /api/reports/custom`, `POST /api/reports/custom/{id}/delete`.

## Options rejected

- 1(b) and (c): each needs its own masking and its own limits; one mistake shows customer data.
- 2(b): names and filters are free text; sharing them needs moderation nobody asked for.
- 3(b): two runs of "the same" report would differ and nobody could tell why.

## Consequences

- Only what a catalogue report already returns can be asked for; the 100,000-row limit counts the
  base report's rows, before filters.
- A new catalogue column must be put in `SUMMABLE` by hand if adding it up means something.
