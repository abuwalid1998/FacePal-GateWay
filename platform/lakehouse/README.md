# platform/lakehouse

The shared data zone's event history (ADR-0038, tech stack rows 16 and 17). Reports cross cells,
so they read events here, never a cell's database (ADR-0004).

- `mirror-maker.yaml`: MirrorMaker 2 copies the report topics of every cell to the data zone's
  Kafka under the same names (identity replication), so one topic holds every cell's events.
- `iceberg-sink.yaml`: Apache Iceberg's Kafka Connect sink appends each topic to its raw table
  (`raw.payment_events`, `raw.recall_refund_events`, `raw.exception_events`,
  `raw.reconciliation_events`), one row per event, exactly once, partitioned by
  `days(occurred_at)`. The sink turns `occurred_at` from epoch milliseconds into a UTC timestamp;
  every other field stays as the event has it (amounts as decimal strings).
- `trino-catalog.yaml`: Trino's `iceberg` catalog over the same REST catalog and object store.
- `trino-access.yaml`: who may read what, written by `scripts/trino-access.py` from the tenant
  files. dbt owns `staging` and `reports`; each cell's reconciliation service may only SELECT the
  tables the dashboard serves, and only its own banks' rows (ADR-0086). Everything else is refused.
- `reports-build.yaml`: the daily build (ADR-0039). An Argo Workflows CronWorkflow runs the dbt
  image at 05:30 Asia/Hebron (two retries, 25 minutes at most), so the reports are ready by 06:00.
  It has its own network policy, and the alert `ReportsNotBuilt` fires after 26 hours without a
  good build. Argo Workflows (its controller only) is installed on these clusters by
  `platform/bootstrap/applicationsets/lakehouse.yaml`. Run it by hand:
  `argo submit -n data --from cronwf/reports-build`.
- The models are `services/reconciliation/dbt` (dbt-trino in production, DuckDB in tests).

The events carry IDs, codes and amounts only (contracts/events/README.md): no names, accounts or
face data reach the lakehouse. Credentials come from Vault; nothing secret is in these files.
A new report topic is added in all three files and in the dbt sources together.
