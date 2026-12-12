-- The breaks of each run's latest finished attempt; breaks of an attempt still running wait.
with breaks as (
    select
        *,
        row_number() over (partition by break_id order by occurred_at) as n
    from {{ source('raw', 'reconciliation_events') }}
    where type = 'RECONCILIATION_BREAK_FOUND'
)

select
    b.break_id,
    b.run_id,
    b.tenant_id,
    cast(b.business_date as date) as business_date,
    b.end_to_end_id,
    b.payment_id,
    b.record_kind,
    b.kind,
    {{ money('b.amount') }} as amount,
    b.currency,
    b.exception_id
from breaks as b
inner join {{ ref('stg_reconciliation_runs') }} as r
    on r.run_id = b.run_id and r.attempt = cast(b.attempt as integer)
where b.n = 1
