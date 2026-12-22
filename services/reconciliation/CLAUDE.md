# services/reconciliation

Daily reconciliation (stage V, design 4.4, Flow G, ADR-0034). One per cell, next to the
transaction engine: for each bank of the cell and each business date it matches FacePal's
records, the bank's records and iBURAQ's file by end-to-end ID, amount and currency.

- `Parsers.kt`: strict readers for the iBURAQ file (`contracts/iso20022/README.md`), the bank's
  records (`end_to_end_id,amount,currency,status,booked_at`) and the engine's export. A bad line
  refuses the whole file. Only FacePal transfers (`FPL` IDs) the bank paid are kept.
- `FileStore.kt`: `PUT /internal/v1/reconciliation/files/{date}/{iburaq|bank}` (Idempotency-Key,
  the bank in X-FacePal-Tenant; operators and tests), and the loader behind the uploads.
  Spooled, hashed, parsed and `COPY`ed in one transaction. The same bytes again are a repeat
  (200); a different file for a reconciled date is refused.
- `Runner.kt`: a run per bank and date, started when both files are in (or
  `POST /internal/v1/reconciliation/runs`). FacePal's records stream from the engine
  (`GET /internal/v1/reconciliation/records`) into `COPY`; one FULL JOIN is read through a
  cursor; `Matcher.kt` decides each ID; outcomes go to the engine
  (`POST /internal/v1/reconciliation/outcomes`) in batches of 1,000, four in flight
  (`reconciliation.outcomes-in-flight`; the first refusal fails the run): matched payments move to
  FINAL, breaks raise EX-07. Reruns replace the run's breaks; the engine ignores repeats.
  Each break and each finished attempt (FAILED included) is published on
  `facepal.reconciliation.v1` through the outbox, in the transaction that records it
  (ADR-0038): IDs, codes, counts and amounts, with the run's `attempt` so the lakehouse keeps
  the latest.
- `Settlements.kt` (ADR-0078): the card run (`rail` card) beside the bank run of a date. `CardRuns`
  asks the token service (`GET /internal/v1/card-settlements/{date}`) every 15 minutes for the last
  three days without a finished run; its file is the `acquirer` source. A missing file is a FAILED
  run only from 06:00. The acquirers' rows take iBURAQ's place in the join (`decideCard`).
- `Matcher.kt`: the rules table of ADR-0034, pure and unit tested. Change the table and the ADR
  together.
- `Uploads.kt`, `UploadsController.kt` (ADR-0035): payment-v1 `createReconciliationFile`,
  `uploadReconciliationFilePart` and `completeReconciliationFile`, the bank's connector's way in
  (mTLS caller only, checked again here). Parts (1 MiB, `Content-Digest`) wait in
  `recon_upload_parts`; completion streams them into `FileStore.load`, which checks size and
  SHA-256 before anything is kept, then deletes them. Uploads expire after 24 hours.
- Reads: `GET /internal/v1/reconciliation/runs[/{id}]`, `GET /internal/v1/reconciliation/breaks`.
  `DashboardController.kt` (ADR-0037) serves the same reads as gateway-v1 `listReconciliationRuns`
  and `listReconciliationBreaks` (`run_id` filter) under `/internal/gateway/v1/reconciliation/`,
  for the bank in X-FacePal-Tenant only. gateway-api is the only caller there besides the edge
  (network policy `allowFromServices`). IDs, dates, counts and break kinds; never an amount
  row or account.
- `LakehouseReports.kt` (ADR-0039): gateway-v1 `getReportData` for RP-08, RP-19 and RP-21 to RP-24 under
  `/internal/gateway/v1/reports/`, read from the report tables dbt builds, through Trino
  (`reconciliation.lakehouse.*`, password file from Vault; none locally, where it answers 503).
  One SQL file per report in `src/main/resources/lakehouse`, always cut to the bank;
  `dbt/check_served.py` runs the same files on the built models against the expected results,
  so change a query, its model and the BFF's column list together. `generated_at` is the build
  time (`report_built`). RP-08 (merchant activity) and RP-19 (merchant risk) read
  `rpt_merchant_activity` by billing month (ADR-0050); RP-08, RP-19 and RP-23 take a
  `merchant_id`. A column named `*_e4` (a rate in ten-thousandths) is served without the suffix
  as a four-digit decimal string.
- `MerchantActivityController` (same file, ADR-0044): gateway-v1 `listMerchantActivity`
  (`/internal/gateway/v1/merchant-activity?month=YYYY-MM`, ME-01) from `rpt_merchant_activity`,
  which is the merchant statement's own lines, so the totals match it (a dbt test says so), with
  the refund rate (integer ten-thousandths in the model, a four-digit decimal in the answer) and
  the provisional risk level (dbt vars `merchant_risk_*_from_e4`, ADR-0044). Disputes (ADR-0063):
  `stg_disputes` takes each EX-08 from its `exception.raised` event; the model counts them in the
  month opened, by the payment's merchant and currency, with `dispute_rate_e4`. A month with
  disputes and no statement line gets a line with no money; the statement check allows only
  those. RP-08 serves `disputes`, RP-19 and ME-01/02 also `dispute_rate`.

- `dbt/` (ADR-0038): the statements, over events in the lakehouse (platform/lakehouse), not
  this database: RP-21 `rpt_settlement_reconciliation`, RP-22 `rpt_reconciliation_breaks`,
  RP-23 `rpt_fee_statement[_by_merchant]`, RP-24 `rpt_revenue_share_statement` and the merchant
  statement `rpt_merchant_statement`, from `fct_payment_bills`. dbt-trino in production; tests
  on DuckDB with fixture events (`seeds/raw`) and hand-worked results (`seeds/expected`), test
  target only. Change a fixture and its expected rows together; never loosen a comparison.
  Production: the image `dbt/Dockerfile` runs `dbt/build.sh` (run, then test, as Trino user
  `dbt`) every morning at 05:30 bank time (platform/lakehouse/reports-build.yaml, ADR-0039).

Rules:
- Never parse an amount as a float; compare with `Money`.
- Never load or log an account, IBAN or name: the files are cut to IDs, amounts and codes.
- Never change a payment's status here: only the engine does, through `Payments.transition`.
- Every break is a row in `recon_breaks` (with its EX-07 when FacePal has the payment); a seeded
  break that is not found is a failing test, never a tolerance.

Commands: `./gradlew :services:reconciliation:test` (PostgreSQL binaries; see
libs/service-kit-data `LocalPostgres`). `./gradlew :services:reconciliation:scaleTest`
(`-Precon.scale.payments=n`, default 1,000,000) runs a simulated day with 1,000 seeded breaks
through the real service and database (`MillionPaymentDayTest`; weekly in `scale.yml`).
`make reports` (or `dbt/test.sh`, after
`pip install -r dbt/requirements.txt`) builds and checks every dbt model and the served queries.
