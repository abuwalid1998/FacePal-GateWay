# Stage V: Reconciliation, billing and reports

Status: In progress (parts 1 to 3 of 5: the reconciliation service core, ADR-0034; the connector forwards the files, ADR-0035; fees and the bank's revenue share, ADR-0036; part 4a, the dashboard reads reconciliation runs and breaks, ADR-0037; part 4b, the lakehouse and the dbt statements, ADR-0038; part 5a, a day of a million payments; part 5b, RP-21 to RP-24 in the dashboard and their daily build before 06:00, ADR-0039)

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

- [ ] Milestone 2
- [x] a simulated day of 1 million payments reconciles with seeded breaks all found (1,000 of them, every kind; 17 s to load, 37 s to reconcile, 98 s for the engine to finalise)

Human review: Finance lead, a pilot bank's reconciliation team

What was built and what changed from the plan:

_Filled in when the stage is done._
