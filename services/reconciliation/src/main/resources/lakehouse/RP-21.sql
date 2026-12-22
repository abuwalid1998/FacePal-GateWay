-- RP-21 settlement and reconciliation (ADR-0039): the bank's latest attempt per business date and rail,
-- from dbt's rpt_settlement_reconciliation. Run as written on Trino and, in dbt/test.sh, on DuckDB.
select business_date, rail, run_id, attempt, status, facepal_records, matched, breaks, carried, error,
       missing_in_iburaq, missing_in_facepal, missing_in_bank, missing_in_acquirer, amount_differs
from reports.rpt_settlement_reconciliation
where tenant_id = :bank
  and business_date between cast(:from as date) and cast(:to as date)
order by business_date, rail, run_id
