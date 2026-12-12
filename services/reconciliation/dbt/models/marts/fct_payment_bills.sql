-- One row per billed payment (ADR-0036): the bill from its latest billing event
-- (payment.fee_adjusted repeats the whole bill), billed in the month it became FINAL (UTC).
with billing as (
    select
        *,
        row_number() over (
            partition by payment_id
            order by occurred_at desc, case event_type when 'PAYMENT_FEE_ADJUSTED' then 0 else 1 end, event_id desc
        ) as latest
    from {{ ref('stg_payment_events') }}
    where event_type in ('PAYMENT_FINAL', 'PAYMENT_FEE_ADJUSTED') and fee is not null
),

finals as (
    select payment_id, min(occurred_at) as final_at
    from {{ ref('stg_payment_events') }}
    where event_type = 'PAYMENT_FINAL'
    group by payment_id
)

select
    b.payment_id,
    b.payer_tenant_id,
    b.merchant_tenant_id,
    b.merchant_id,
    b.amount,
    b.currency,
    b.fee_plan,
    b.fee_rate_percent,
    b.fee,
    b.fee_status,
    b.bank_fee_plan,
    b.revenue_share_percent,
    b.revenue_share,
    b.fee - b.revenue_share as facepal_net,
    f.final_at,
    {{ month_of('f.final_at') }} as billing_month
from billing as b
inner join finals as f on f.payment_id = b.payment_id
where b.latest = 1
