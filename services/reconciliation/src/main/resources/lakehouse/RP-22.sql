-- RP-22 reconciliation breaks (ADR-0039): the bank's open breaks with age (as of the build) and
-- the owner of their EX-07, from dbt's rpt_reconciliation_breaks. IDs, kinds and amounts only.
select business_date, run_id, break_id, end_to_end_id, payment_id, kind, amount, currency,
       exception_id, exception_status, owner, age_days
from reports.rpt_reconciliation_breaks
where tenant_id = :bank
  and is_open
  and business_date between cast(:from as date) and cast(:to as date)
order by business_date, break_id
