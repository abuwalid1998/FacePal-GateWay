# ADR-0039: The dashboard runs RP-21 to RP-24 through gateway-v1, served from the lakehouse

Status: Accepted (stage V part 5b; the schedule, part 5b-2)
Deciders: solution architect, security lead (contract and gateway-api), finance lead, data engineer
Related: ADR-0030 (reports, watermark, kept file), ADR-0037 (reconciliation reads), ADR-0038
(dbt models in the lakehouse), ADR-0004 (cells and the shared data zone), BRD RP-21 to RP-24

## Context
ADR-0038 builds RP-21 to RP-24 as dbt models in the shared data zone (Trino over Iceberg) and
leaves serving them to this stage. The dashboard runs every report through gateway-v1
`getReportData`: the BFF checks the policy, allow-lists the columns, adds the watermark and keeps
the file with its hash (ADR-0030). The tech stack says the dashboard "reads gateway API v1", and
gateway-api in the bank's cell checks that the caller is that bank's dashboard before anything
is answered. `getReportData` is owned by the transaction engine, which has none of these tables.

## Options considered
1. Who answers RP-21 to RP-24:
   - (a) The BFF queries Trino itself.
   - (b) A new reporting service in the data zone, reached by the edge outside gateway-api.
   - (c) The reconciliation service in the bank's cell, behind gateway-api, reading the report
     tables in Trino.
2. How gateway-api finds it: (a) a new operation per report family; (b) the same operation, with
   an owner per exact path.
3. What RP-23 shows: (a) a row per payment; (b) a row per merchant, month and currency.

## Decision
- **1(c).** The BFF is outside the cells and talks only to gateway-v1. With (a), each bank's
  dashboard would hold credentials for the shared lakehouse, and the bank checks of gateway-api
  would not apply. (b) would duplicate those checks in a second front door. The reconciliation
  service already serves the bank's reconciliation reads behind gateway-api (ADR-0037), owns the
  dbt project, and knows its cell's banks.
- **2(b).** gateway-v1 keeps one report operation, and `getReportData` gains RP-21 to RP-24 in
  its `report_id` enum, plus a 503 for "not configured here" (`LAKEHOUSE_NOT_CONFIGURED`) and
  "not built yet" (`REPORTS_NOT_BUILT`). This is additive. In `upstreams.yaml` an operation may name
  `paths`: exact gateway-v1 paths that another service answers. `/v1/reports/RP-21` to `RP-24` go
  to the reconciliation service, and every other path, look-alikes included, stays with the engine,
  which knows no such report. The checks before forwarding are unchanged.
- **Queries.** Each report is one SQL file in `services/reconciliation/src/main/resources/lakehouse`,
  run as written on Trino. dbt's `test.sh` runs the same files on DuckDB against the models it just
  built and compares them, row for row, with the hand-worked expected results
  (`dbt/check_served.py`), so a query and its model cannot drift apart. Every query is cut to
  the bank in `X-FacePal-Tenant` (RP-21, RP-22 and RP-24 to the bank whose cell reconciled or
  whose customers paid; RP-23 to the merchant's bank). Columns are named in the BFF's allow-list
  (ADR-0030); money is a decimal string read as `BigDecimal`, and a floating point value fails
  the request.
- **Periods.** RP-21 and RP-22 filter on the business date. RP-23 and RP-24 are monthly: the
  billing months from the month of `from` to that of `to`. Billing months are in UTC (ADR-0038),
  so `time_zone` is not used for these four. RP-22 lists open breaks, aged as of the build.
- **3(b).** A month of a bank's merchants is a few hundred rows; a row per payment can exceed the
  dashboard's 100,000 rows. `merchant_id` cuts RP-23 to one merchant. Per-payment lines stay in
  `rpt_fee_statement` for finance's analysis in the lakehouse.
- **Freshness.** A dbt model, `report_built`, records the build time, and `generated_at` is that
  time, not the time of the request. The BFF keeps it with the run and the dashboard shows
  "Figures as of" on RP-21 to RP-24, so the bank sees how old the figures are.
- **The schedule (part 5b-2).** An Argo Workflows CronWorkflow in the data zone
  (`platform/lakehouse/reports-build.yaml`) runs the dbt image (`services/reconciliation/dbt`,
  `build.sh`: `dbt run`, then `dbt test`, against Trino as user `dbt`) at 05:30 Asia/Hebron, with
  two retries and 25 minutes at most, so the RP-21 the BRD asks for at 06:00 is there by 06:00.
  We chose 05:30, not 06:00, because a build that starts at 06:00 would finish after it.
  Reconciliation must finish by 06:00 too (BR-12), so a run that ends after 05:30 shows up in
  the next morning's build, or in a build started by hand
  (`argo submit -n data --from cronwf/reports-build`).
  A failed build keeps the last good tables, because dbt replaces a table only when its new
  version is built. `ReportsNotBuilt` pages the data team when no build has succeeded for
  26 hours. Argo Workflows is installed only on the data zone's clusters, as its controller alone
  (no web server). The build's pod reaches only DNS, Vault (role `reports-build`, dbt's
  password), Trino, and the Kubernetes API, which Argo's wait container needs.
- **Access.** Trino's file-based access control (`platform/lakehouse/trino-access.yaml`) lets the
  `reconciliation` user only SELECT the five tables served. It cannot read raw events, staging,
  or any other model. Its password comes from Vault (`kv/data/facepal/reconciliation/lakehouse`),
  rendered to a file. The service opens a pool of at most four connections, and only on first
  use. With no URL configured (local runs and e2e) it answers 503 and nothing else changes.

Rejected: copying the report tables back into each cell after the build (a second copy to keep
in step, for data the lakehouse already serves); Trino row filters per bank now (they need each
cell's banks in Trino; see Consequences).

## Consequences
- Cells reach Trino in the data zone on 8443 (the reconciliation service's network policy). The
  data zone does not reach into cells.
- One Trino user serves every cell. A fault in one cell's service could read another bank's rows
  of these five tables (aggregates, IDs and amounts, never an account or name). Row filters
  keyed by cell, or a user per cell, come with the data zone's identity work.
- Reports are as fresh as the last build. When the build fails, `generated_at` shows the age of
  the figures, and the dashboard's live pages keep reading the cell (ADR-0037).
- `contracts/` and `services/gateway-api` change: security lead review. So do the build's Vault
  role and policy (`platform/security/vault`).
- The build's network policy opens port 443 to the private range for the Kubernetes API. The API's
  addresses differ per cluster, so a narrower rule waits until they are known per environment.
