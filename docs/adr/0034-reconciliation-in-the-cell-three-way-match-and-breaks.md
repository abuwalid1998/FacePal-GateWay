# ADR-0034: Reconciliation runs in each cell: a three-way match in SQL, breaks as EX-07, matched payments to FINAL

Status: Accepted (stage V part 1)
Deciders: solution architect, finance lead, security lead (payment state changes)
Related: design 4.4 and Flow G, ADR-0006 (state machine), ADR-0028 (exceptions), BRD EX-07,
BR-12, BO-05, stage V

## Context
iBURAQ issues a reconciliation file for each participant at 00:00 (PMA Instructions No. 1 of
2024). Design 4.4 says each bank connector forwards it, and reconciliation matches FacePal, bank
and iBURAQ records by end-to-end ID, amount and currency. A missing or different record is a
break, raised as EX-07; a matched payment moves to FINAL and is billed. BR-12: done by 06:00.

The tech stack places reconciliation in a shared data zone with Spark for large files. But the
payments it must match live in each cell's transaction engine database, the exceptions it
raises live there too, and the connector already reaches FacePal through the edge and the cell
router, which send a bank's calls to its own cell.

## Decisions

### 1. Where it runs: in every cell, next to the engine
`services/reconciliation` is deployed into each cell like the other services. It matches the
banks of its own cell, reads FacePal's side from that cell's engine and writes its results back
to it. Payment data and the bank's files stay in the bank's cell. The shared data zone gets the
results later (part 4, the lakehouse) for reports across banks.

Rejected: one shared service reading every cell's engine across zones. It would need a path
from the data zone into every cell's engine, and a cell outage would stall every bank's run.

### 2. What is matched, per bank, for one business date
- **iBURAQ**: the bank's file, only rows where the bank is the debtor and the end-to-end ID is
  FacePal's (`FPL` prefix, `Ids.endToEndId`). Other rows are the bank's own traffic, counted but
  not kept. A row settled (`ACSC`) means money moved; `RJCT` means it did not.
- **Bank**: the bank's own record of the FacePal instructions it executed that day
  (`end_to_end_id,amount,currency,status,booked_at`, status `BOOKED` or `REJECTED`), handed over
  with the iBURAQ file (part 2).
- **FacePal**: the engine's export for the bank (below): its payments and the refunds it sent.

For each end-to-end ID (FacePal record f, iBURAQ row i, bank row b), money moved means f is
CREDITED, FINAL or REFUNDED (a refund: COMPLETED), i is ACSC, b is BOOKED:

| Case | Result |
|------|--------|
| Moved in none | Nothing to do (all agree it was refused, or only a refusal is on record) |
| Moved in all three, same amount and currency | **Matched**: a CREDITED payment moves to FINAL |
| Moved in all three, amounts or currencies differ | Break `amount_differs` |
| Moved in FacePal and the bank, not in iBURAQ | Break `missing_in_iburaq`, unless FacePal learned of it in the last 10 minutes before midnight or after (then **carried** to the next day's file) |
| Moved in iBURAQ, not in FacePal | Break `missing_in_facepal` (with FacePal's status, or none) |
| Moved in FacePal and iBURAQ, not in the bank | Break `missing_in_bank` |
| Moved only at the bank | Break `missing_in_iburaq` (the bank booked a debit that never settled), unless booked in the last 10 minutes (carried) |

The break kinds are gateway-v1's `ReconciliationBreak.kind`; no contract changes. Each break
keeps a short reason in codes (for example `iburaq=RJCT`, `facepal=UNKNOWN`), never account data.

Across days:
- An end-to-end ID matched for another date is not reported missing (`recon_matched`).
- A break an earlier date reported is not reported again; it is being worked as that day's
  EX-07.
- A carried payment was booked by the bank the day before, so the bank side of a run is the
  bank's records of that date, plus the previous date's for IDs that date does not have.
- FINAL payments in the window are still exported, so that rerunning a day matches them again
  instead of reporting them.

### 3. How: load into the database and join there
Files are parsed strictly (exact header, decimal amounts with two digits, ISO 4217 currency,
known statuses, one row per end-to-end ID). A bad file is refused whole with the line number, so
the bank resends it; nothing is half loaded. Rows go into the service's database with
PostgreSQL `COPY` (YugabyteDB speaks it), FacePal's export is streamed from the engine straight
into `COPY` as well, and one `FULL JOIN` of the three sets is read back in order with a fetch
size, so memory does not grow with the file. The service classifies each joined row (the table
above, in `Matcher.kt`, unit tested) and sends the results to the engine in batches of 1,000,
up to four batches in flight (`reconciliation.outcomes-in-flight`); the first batch the
engine refuses fails the run with its code, and a rerun repeats nothing the engine already did.

A repeated end-to-end ID is found while parsing with a set of 64-bit hashes (16 MB for a
million rows); a false "repeated" is about one in thirty million files, and would only refuse a
file, never accept a wrong one. The table's primary key stays the final check.

Spark is not used: a set-based join in the database handles a day of a million payments per
bank well inside BR-12's window. Part 5 measured it on 4 vCPUs against PostgreSQL, with 1,000
seeded breaks of every kind, every one found (`scaleTest` in both services, weekly in CI):

| Step, one bank, 1,000,000 payments | Time |
|---|---|
| Load the iBURAQ and bank files (89 and 108 MiB), parse, hash, `COPY` | 17 s |
| Stream the engine's export (63 MiB), join, match, send outcomes (4 in flight) | 37 s |
| Engine: export alone | 10 s |
| Engine: 995,900 payments to FINAL, billed, with events (4 in flight, 10,000 a second) | 98 s |

Heap stayed near 120 MiB, whatever the size of the day. One batch at a time the engine took
nine minutes, which is why outcomes go four at a time. Spark comes back if a bank's file
outgrows this by an order of magnitude, behind the same `Matcher`.

### 4. The engine owns the payment and the exception
Two in-cell endpoints, reached only by the reconciliation service:
- `GET /internal/v1/reconciliation/records?from=&to=` (the bank in `X-FacePal-Tenant`) streams
  CSV from a database cursor: the bank's payments sent in the window or still CREDITED, and the
  refunds it sent, with status and settlement time. IDs, amounts and codes only. The window is
  the business day with the day before and the 10-minute carry after it.
- `POST /internal/v1/reconciliation/outcomes` (Idempotency-Key): `final` payment IDs move
  CREDITED to FINAL through `Payments.transition` (table check, audit row, `payment.final` event,
  merchant notification); `breaks` raise EX-07 through `Payments.raiseException` with the break
  kind as its reason. Both are repeat-safe: FINAL stays FINAL, one EX-07 per payment.
  Only the bank's own payments are touched; another bank's IDs are refused.

A break on a refund, or on an end-to-end ID FacePal does not know, has no payment of the bank's
to hang an exception on; it stays a break in reconciliation (dashboard list, part 4).

### 5. Runs
One run per bank and business date, started when both files are in, or again by hand
(`POST /internal/v1/reconciliation/runs`). The business day is counted in
`RECONCILIATION_ZONE` (UTC in the sandbox, as the simulator writes the file); the pilot sets
the scheme's zone. A rerun replaces the run's breaks and repeats the
outcomes, which the engine ignores when already applied. A file may be replaced until its date
has been reconciled; after that a different file for the same date is refused
(`FILE_ALREADY_RECONCILED`), because the bank's records would no longer match what was finalised.

## Consequences
- The state machine is unchanged: CREDITED to FINAL was already in `Transitions.kt`. The new
  caller of `Payments.transition` changes payment state, so this change is flagged for security
  review.
- `contracts/iso20022/README.md` described a `business_date` column the simulator never wrote,
  and missed `reason`; it now matches the simulator. The real file's format is mapped when the pilot bank provides it.
- Fees on FINAL (`payment.final` carries `fee`) come in part 3; until then `fee` is null.
- Until the connector forwards files (part 2), files arrive on the in-cell
  `PUT /internal/v1/reconciliation/files/{tenant}/{date}/{source}`.
