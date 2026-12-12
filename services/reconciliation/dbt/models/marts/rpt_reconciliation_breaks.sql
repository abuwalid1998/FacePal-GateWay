-- RP-22 Reconciliation breaks (daily): each break of the latest attempts, its age in days and
-- the owner and status of its EX-07. A break FacePal has no payment for has no EX-07: it stays
-- open until operations account for it at the bank.
select
    b.tenant_id,
    b.business_date,
    b.run_id,
    b.break_id,
    b.end_to_end_id,
    b.payment_id,
    b.record_kind,
    b.kind,
    b.amount,
    b.currency,
    b.exception_id,
    e.exception_status,
    e.owner,
    cast(date_diff('day', b.business_date, {{ as_of_date() }}) as integer) as age_days,
    coalesce(e.exception_status, 'OPEN') not in ('RESOLVED', 'WRITTEN_OFF') as is_open
from {{ ref('stg_reconciliation_breaks') }} as b
left join {{ ref('stg_exception_events') }} as e on e.exception_id = b.exception_id
