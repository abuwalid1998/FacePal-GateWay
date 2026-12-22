-- Each run's latest finished attempt (a rerun replaces a run's breaks; ADR-0034, ADR-0038).
with finished as (
    select
        *,
        row_number() over (partition by run_id order by cast(attempt as integer) desc, occurred_at desc) as n
    from {{ source('raw', 'reconciliation_events') }}
    where type = 'RECONCILIATION_RUN_FINISHED'
)

select
    run_id,
    tenant_id,
    cast(business_date as date) as business_date,
    -- Events from before ADR-0078 have no rail: they were all the bank's.
    coalesce(rail, 'bank') as rail,
    cast(attempt as integer) as attempt,
    status,
    cast(facepal_records as integer) as facepal_records,
    cast(matched as integer) as matched,
    cast(breaks as integer) as breaks,
    cast(carried as integer) as carried,
    error,
    cast(occurred_at as timestamp) as finished_at
from finished
where n = 1
