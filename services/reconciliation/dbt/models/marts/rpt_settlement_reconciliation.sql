-- RP-21 Settlement and reconciliation (daily): FacePal's ledger against iBURAQ's file and the
-- bank's records, and its card payments against the acquirers' settlement (ADR-0078), per bank,
-- business date and rail, from the run's latest finished attempt.
with kinds as (
    select
        run_id,
        sum(case when kind = 'missing_in_iburaq' then 1 else 0 end) as missing_in_iburaq,
        sum(case when kind = 'missing_in_facepal' then 1 else 0 end) as missing_in_facepal,
        sum(case when kind = 'missing_in_bank' then 1 else 0 end) as missing_in_bank,
        sum(case when kind = 'missing_in_acquirer' then 1 else 0 end) as missing_in_acquirer,
        sum(case when kind = 'amount_differs' then 1 else 0 end) as amount_differs
    from {{ ref('stg_reconciliation_breaks') }}
    group by run_id
)

select
    r.tenant_id,
    r.business_date,
    r.rail,
    r.run_id,
    r.attempt,
    r.status,
    r.facepal_records,
    r.matched,
    r.breaks,
    r.carried,
    r.error,
    cast(coalesce(k.missing_in_iburaq, 0) as integer) as missing_in_iburaq,
    cast(coalesce(k.missing_in_facepal, 0) as integer) as missing_in_facepal,
    cast(coalesce(k.missing_in_bank, 0) as integer) as missing_in_bank,
    cast(coalesce(k.missing_in_acquirer, 0) as integer) as missing_in_acquirer,
    cast(coalesce(k.amount_differs, 0) as integer) as amount_differs,
    r.finished_at
from {{ ref('stg_reconciliation_runs') }} as r
left join kinds as k on k.run_id = r.run_id
