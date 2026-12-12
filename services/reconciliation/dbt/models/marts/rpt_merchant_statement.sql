-- Merchant statement (V.4, monthly), across every payer bank and cell: payments billed in the
-- month, refunds made in the month (on any of the merchant's payments) and FacePal's fees.
-- net = payment value - refunds - fees. The merchant's bank delivers it.
with merchant_of as (
    select payment_id, max(merchant_id) as merchant_id
    from {{ ref('stg_payment_events') }}
    where merchant_id is not null
    group by payment_id
),

bank_of as (
    select merchant_id, max(merchant_tenant_id) as merchant_tenant_id
    from {{ ref('fct_payment_bills') }}
    group by merchant_id
),

lines as (
    select
        merchant_id,
        billing_month as statement_month,
        currency,
        1 as payments,
        amount as payment_value,
        0 as refunds,
        cast(0 as decimal(18, 2)) as refund_value,
        fee as fees
    from {{ ref('fct_payment_bills') }}

    union all

    select
        m.merchant_id,
        {{ month_of('r.occurred_at') }} as statement_month,
        r.currency,
        0 as payments,
        cast(0 as decimal(18, 2)) as payment_value,
        1 as refunds,
        r.amount as refund_value,
        cast(0 as decimal(18, 2)) as fees
    from {{ ref('stg_refund_events') }} as r
    inner join merchant_of as m on m.payment_id = r.payment_id
)

select
    l.merchant_id,
    b.merchant_tenant_id,
    l.statement_month,
    l.currency,
    cast(sum(l.payments) as integer) as payments,
    sum(l.payment_value) as payment_value,
    cast(sum(l.refunds) as integer) as refunds,
    sum(l.refund_value) as refund_value,
    sum(l.fees) as fees,
    sum(l.payment_value) - sum(l.refund_value) - sum(l.fees) as net
from lines as l
left join bank_of as b on b.merchant_id = l.merchant_id
group by l.merchant_id, b.merchant_tenant_id, l.statement_month, l.currency
