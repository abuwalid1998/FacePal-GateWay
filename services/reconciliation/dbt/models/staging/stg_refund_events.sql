-- Refunds made (refund.created), typed, once per event ID. Recalls are not money out yet.
with ranked as (
    select
        *,
        row_number() over (partition by id order by occurred_at) as n
    from {{ source('raw', 'recall_refund_events') }}
    where type = 'REFUND_CREATED'
)

select
    id as event_id,
    cast(occurred_at as timestamp) as occurred_at,
    tenant_id as payer_tenant_id,
    refund_id,
    payment_id,
    {{ money('amount') }} as amount,
    currency
from ranked
where n = 1
