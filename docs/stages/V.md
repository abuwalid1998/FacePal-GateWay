# Stage V: Reconciliation, billing and reports

Status: Built, awaiting review. Milestone 2 waits for a session with real devices and two decisions first; see [docs/evidence/milestone-2.md](../evidence/milestone-2.md).

Goal: Every payment matched every night, and every fee calculated

Depends on: I, L, U

Build: Reconciliation jobs that load the iBURAQ file through each bank connector and match FacePal, bank and iBURAQ records; breaks raised as EX-07; fee and bank revenue share calculation; merchant statements; Iceberg lakehouse with dbt models; report generation for the dashboard

Tasks:

- [x] V.1 Load the iBURAQ file through each connector (part 2, ADR-0035)
- [x] V.2 Three-way matching, breaks as EX-07 (part 1, ADR-0034)
- [x] V.3 Fees and bank revenue share (part 3, ADR-0036)
- [x] V.4 Merchant statements (dbt `rpt_merchant_statement` over the lakehouse, every payer bank's cell; ADR-0038)
- [x] V.5 dbt models for the BRD reports of this stage: RP-21 to RP-24 (ADR-0038; served in the dashboard through gateway-v1 and built every morning at 05:30 by Argo Workflows, ADR-0039)
- [x] V.6 One-million-payment day with seeded breaks (part 5a: `scaleTest` in the reconciliation service and the engine, weekly in CI; measurements in ADR-0034)

Agent prompt:

```text
Read docs/design/ Flow G and section 4.4, and docs/stages/V.md. Build services/reconciliation with Kotlin batch jobs and Spark for large files, using sim/iburaq's reconciliation file. Seed known breaks in test data and prove every one is found. Add dbt models for the reports listed in the BRD.
```

Done when:

- [ ] Milestone 2 (not run: it needs real devices, signed face models and a reachable sandbox; runbook in [docs/evidence/milestone-2.md](../evidence/milestone-2.md))
- [x] a simulated day of 1 million payments reconciles with seeded breaks all found (1,000 of them, every kind; 17 s to load, 37 s to reconcile, 98 s for the engine to finalise)

Human review: Finance lead, a pilot bank's reconciliation team

What was built and what changed from the plan:

Built in five parts. The decisions are ADR-0034 to ADR-0039.

- Part 1 (ADR-0034): `services/reconciliation`, one per cell next to the transaction engine.
  - It reads the iBURAQ file and the bank's records strictly: a bad line refuses the whole file.
  - It loads them with `COPY`, streams FacePal's records from the engine, and joins the three
    sets by end-to-end ID in one `FULL JOIN` read through a cursor.
  - It decides each ID with the rules table in `Matcher.kt`. Matched payments go to FINAL in the
    engine; each break is a row and an EX-07 there; settlements near midnight wait for the next
    file. Reruns replace a run's breaks, and the engine ignores repeats.
- Part 2 (ADR-0035): each bank's connector forwards the iBURAQ file and the bank's records
  through payment-v1, in 1 MiB parts checked with `Content-Digest`. The file's size and SHA-256
  are checked before anything is kept.
- Part 3 (ADR-0036): the engine bills each payment in the transaction that makes it FINAL: the
  merchant's plan, FacePal's fee and the payer bank's revenue share, in decimals, half-even to
  the cent. A plan the merchant's bank lists differently raises EX-09, fixed by `adjust_fee`.
- Part 4a (ADR-0037): the dashboard's Reconciliation page: each bank's runs and breaks through
  gateway-v1.
- Part 4b (ADR-0038):
  - reconciliation publishes its runs and breaks, and billing events carry the whole bill;
  - MirrorMaker 2 and the Iceberg sink keep every report topic in the lakehouse;
  - dbt models build RP-21 to RP-24 and the merchant statement, and are tested on DuckDB
    against hand-worked results.
- Part 5a: a simulated day of a million payments, with 1,000 seeded breaks of every kind, runs
  through the real service and PostgreSQL. Every break is found, and a weekly CI job repeats it.
  Times on 4 vCPUs:

  | Step | Time |
  |---|---|
  | Load the files | 17 s |
  | Reconcile | 37 s |
  | Engine moves 995,900 payments to FINAL and bills them (outcome batches four at a time) | 98 s |

- Part 5b (ADR-0039):
  - the dashboard runs RP-21 to RP-24 through gateway-v1: gateway-api sends those four to the
    reconciliation service, which reads the report tables in Trino, read-only, cut to the bank;
  - the same query files are checked against the dbt models in CI;
  - an Argo Workflows schedule builds the reports at 05:30 bank time, and an alert fires when a
    morning is missed.
- End to end (`tests/e2e/zz_end_of_day_test.go`): the day's files reach the reconciliation
  service through the connector. The payment goes FINAL with its fee, the dashboard lists the
  run as MATCHED with no breaks, and sending the same file again changes nothing.

Changed from the plan:

- No Spark. A set-based join in the database reconciles a million payments for one bank in
  under a minute (ADR-0034). Spark comes back only if a bank's day grows by an order of
  magnitude.
- Reconciliation runs in each cell, not in the shared data zone. It changes payments, and
  payments live in the cell. Only the statements, which cross cells, are in the data zone
  (ADR-0034, ADR-0038).
- The reports are built at 05:30, not 06:00, so RP-21 is ready at 06:00 (ADR-0039).
- In the dashboard, RP-23 is a row per merchant and month. The row per payment stays in the
  lakehouse (`rpt_fee_statement`).

Not built yet:

- **Card payments.** They never cross iBURAQ (ADR-0035), so they are not reconciled against the
  acquirer's settlement files. That needs the acquirer's file format and a fourth source in the
  matcher.
- **The lakehouse platform.** Trino, the Iceberg REST catalog and the object store are
  configured here (catalog, access rules, sink, schedule) but not deployed. They come with the
  production build (stage Y).
- **Narrower access.**
  - One Trino user serves every cell; there are no row filters per bank yet (ADR-0039).
  - The build's network policy opens port 443 to the private range for the Kubernetes API,
    until each cluster's API addresses are known.
- **Milestone 2**, which needs people and devices (runbook above).
