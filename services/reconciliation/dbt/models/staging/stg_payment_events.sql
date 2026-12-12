-- Payment events, typed, once per event ID (the sink is exactly once; this makes sure).
with ranked as (
    select
        *,
        row_number() over (partition by id order by occurred_at) as n
    from {{ source('raw', 'payment_events') }}
)

select
    id as event_id,
    cast(occurred_at as timestamp) as occurred_at,
    tenant_id as payer_tenant_id,
    type as event_type,
    payment_id,
    merchant_id,
    {{ money('amount') }} as amount,
    currency,
    {{ money('fee') }} as fee,
    fee_plan,
    {{ percent('fee_rate_percent') }} as fee_rate_percent,
    fee_status,
    bank_fee_plan,
    {{ money('revenue_share') }} as revenue_share,
    {{ percent('revenue_share_percent') }} as revenue_share_percent,
    merchant_tenant_id
from ranked
where n = 1
