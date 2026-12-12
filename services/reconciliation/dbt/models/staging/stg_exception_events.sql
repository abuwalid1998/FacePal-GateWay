-- Each exception as its latest event says: status and owner (exception.raised, exception.updated).
with ranked as (
    select
        *,
        row_number() over (partition by exception_id order by occurred_at desc, id desc) as n
    from {{ source('raw', 'exception_events') }}
)

select
    exception_id,
    tenant_id,
    payment_id,
    exception_type,
    exception_status,
    owner,
    cast(occurred_at as timestamp) as updated_at
from ranked
where n = 1
