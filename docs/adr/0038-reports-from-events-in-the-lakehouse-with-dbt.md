# ADR-0038: Settlement, fee and merchant statements are dbt models over events in the lakehouse

Status: Accepted (stage V part 4b)
Deciders: solution architect, data engineer, finance lead; security lead for the contract changes
Related: ADR-0004 (cells), ADR-0013 (outbox), ADR-0034 (reconciliation), ADR-0036 (fees,
decision 7), ADR-0030 (R1 reports), BRD RP-21 to RP-24, tech stack rows 16 and 17, stage V

## Context
The BRD asks for four reports in this stage: settlement and reconciliation (RP-21, daily),
reconciliation breaks with age and owner (RP-22, daily), FacePal's fee statement (RP-23,
monthly) and the bank's revenue share statement (RP-24, monthly). V.4 adds the merchant
statement. A merchant is paid by customers of every bank, and each payment lives in its payer
bank's cell (ADR-0016), so these reports cross cells. The tech stack puts reports on Trino over
Apache Iceberg tables, modelled with dbt, and says shared services "read from Kafka and the
lakehouse, never from a cell's database" (ADR-0004).

Two facts the reports need are not on any event today: the reconciliation service publishes
nothing (its runs and breaks are rows in its own database), and `payment.final` carries the fee
but not the plan, the rate, the bank's share or the merchant's bank.

## Decisions

### 1. Reconciliation publishes its runs and breaks: `facepal.reconciliation.v1`
A new event family, `contracts/events/reconciliation.avsc`, written through the outbox (ADR-0013)
in the transaction that records the fact, keyed by the run ID:

- `RECONCILIATION_RUN_FINISHED` (`reconciliation.run_finished`): run ID, attempt, business date,
  status (`MATCHED`, `BREAKS` or `FAILED`), FacePal records, matched, breaks, carried, and the
  error code of a failed run.
- `RECONCILIATION_BREAK_FOUND` (`reconciliation.break_found`): break ID, run ID, attempt,
  business date, end-to-end ID, payment ID (none when FacePal does not have it), record kind,
  break kind, the amount and currency (FacePal's when it has the payment, else iBURAQ's, else
  the bank's), and the EX-07 exception ID.

A rerun replaces a run's breaks (ADR-0034), so every event carries the run's `attempt`: the
lakehouse keeps the breaks of the run's latest finished attempt. Codes, IDs and amounts only;
never an account, IBAN or name.

Rejected: change data capture of `recon_runs` and `recon_breaks` (a table becomes a contract,
and a rerun's deletes would have to be modelled downstream); the dashboard's gateway-v1 reads
(ADR-0037), which serve one bank's screen, not a month across cells.

### 2. Billing facts on payment events
`payment.final` and `payment.fee_adjusted` gain optional fields, filled from the payment's
`payment_fees` row (ADR-0036): `fee_plan`, `fee_rate_percent`, `fee_status` (`BILLED`,
`MISMATCH`, `ADJUSTED`), `bank_fee_plan`, `revenue_share`, `revenue_share_percent` and
`merchant_tenant_id`. All default to null, so the change is backward compatible; other
payment events leave them null. Amounts and percents are decimal strings.

`payment.fee_adjusted` repeats the whole bill, so the latest billing event of a payment is its
bill: no report has to replay the arithmetic.

The engine also publishes `exception.updated` (already in exception.avsc and the BRD's events,
not yet sent) on every change a person makes to an exception: its status and owner, never the
reason text. RP-22's owner comes from it.

### 3. The lakehouse: Kafka Connect's Iceberg sink, one raw table per topic
In the shared data zone, MirrorMaker 2 brings each cell's `facepal.*` topics to the shared
Kafka cluster and Apache Iceberg's Kafka Connect sink appends them to `raw.<family>_events`
(payment, recall_refund, exception, reconciliation), one row per event, partitioned by
`days(occurred_at)`, exactly once (the sink commits its offsets with the Iceberg snapshot). The
sink turns `occurred_at` from epoch milliseconds into a UTC timestamp, which day partitions need;
every other field is kept as the event has it, amounts as decimal strings.
The events are pseudonymous already: IDs, codes and amounts, never a name, account or face
(contracts/events/README.md). Trino reads the tables through the Iceberg REST catalog.

Rejected: Spark streaming jobs per topic (code to run and own for what a connector does);
reading the cells' databases (ADR-0004).

### 4. dbt models, tested on DuckDB
The models live in `services/reconciliation/dbt` (design 1, row 17). Production runs dbt-trino;
CI runs the same models with dbt-duckdb on fixture seeds (the `test` target only), so every
model is built and its tests pass on every change without a Trino cluster. The SQL keeps to
what both engines share (standard joins, window functions, `CAST(... AS DECIMAL(18, 2))`).
Money is cast from its decimal string to `DECIMAL(18, 2)` and summed as a decimal; never a
float, and a test fails if any model column is floating point. Each report is compared, row by
row and both ways, with results worked out by hand from the fixtures (`seeds/expected`). The
fixtures and those comparisons exist in the `test` target only, which `test.sh` checks.

Rejected: models in Spark SQL (heavier to test, and Trino already serves the dashboard's
analysts); tests against a Trino container in CI (minutes per run for no difference in the
SQL we use).

### 5. The models
- `stg_*`: one view per raw table, typed, the latest event per ID.
- `fct_payment_bills`: one row per billed payment, from its latest billing event.
- RP-21 `rpt_settlement_reconciliation`: per payer bank and business date, the latest finished
  attempt's counts (FacePal records, matched, breaks, carried) and its breaks by kind; a failed
  run shows with its error code. Each break's amount is in RP-22.
- RP-22 `rpt_reconciliation_breaks`: open breaks of each bank's latest attempts, with age in
  days and the owner of their EX-07 from the exception events.
- RP-23 `rpt_fee_statement`: fees per payment and per merchant for each billing month, for the
  merchant's bank (it serves the merchant and sees EX-09 differences here, ADR-0036).
- RP-24 `rpt_revenue_share_statement`: per payer bank and month, FacePal's fees on its
  customers' payments and the bank's share.
- `rpt_merchant_statement`: per merchant and month, across every payer bank: payments, refunds,
  fees and the net.

A billing month is the month of the payment's `payment.final`, in UTC.

### 6. Not in this decision
Serving these reports in the dashboard is ADR-0039 (through gateway-v1, from the reconciliation
service, not a separate reporting service), and so is the daily build before 06:00 (Argo
Workflows, `platform/lakehouse/reports-build.yaml`).

## Consequences
- A new topic, `facepal.reconciliation.v1`, in every cell, carried by the reconciliation
  service's outbox connector (already deployed with it).
- Consumers of payment events must take the new schema before the engine publishes the new
  fields (schema registry, backward compatibility).
- Reports are as fresh as the sink's last commit (minutes), not live; the dashboard's live
  pages keep reading the cell (ADR-0027, ADR-0037).
- A report's numbers can be rebuilt from the raw events at any time; the models hold no state.
