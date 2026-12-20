-- ME-01 merchant activity (ADR-0044): the merchant statement's own lines, so every total equals
-- rpt_merchant_statement, with the refund rate by count (in ten-thousandths, rounded half up; the
-- reconciliation service writes it as a four-digit decimal) and the risk level from it.
-- ME-02, RP-08, RP-19 (ADR-0063): the EX-08 disputes opened in the month on the merchant's
-- payments, in the payment's currency, and the dispute rate by count against the month's payments.
-- A month with disputes and no statement line gets a line of its own, with no money in it.
with payment_of as (
    select payment_id, max(merchant_id) as merchant_id, max(currency) as currency
    from {{ ref('stg_payment_events') }}
    where merchant_id is not null
    group by payment_id
),

bank_of as (
    select merchant_id, max(merchant_tenant_id) as merchant_tenant_id
    from {{ ref('stg_payment_events') }}
    where merchant_tenant_id is not null
    group by merchant_id
),

disputed as (
    select
        p.merchant_id,
        {{ month_of('d.opened_at') }} as statement_month,
        p.currency,
        cast(count(*) as integer) as disputes
    from {{ ref('stg_disputes') }} as d
    inner join payment_of as p on p.payment_id = d.payment_id
    group by p.merchant_id, {{ month_of('d.opened_at') }}, p.currency
),

lines as (
    select
        coalesce(s.merchant_id, d.merchant_id) as merchant_id,
        coalesce(s.merchant_tenant_id, b.merchant_tenant_id) as merchant_tenant_id,
        coalesce(s.statement_month, d.statement_month) as statement_month,
        coalesce(s.currency, d.currency) as currency,
        coalesce(s.payments, 0) as payments,
        coalesce(s.payment_value, cast(0 as decimal(18, 2))) as payment_value,
        coalesce(s.refunds, 0) as refunds,
        coalesce(s.refund_value, cast(0 as decimal(18, 2))) as refund_value,
        coalesce(s.fees, cast(0 as decimal(18, 2))) as fees,
        coalesce(s.net, cast(0 as decimal(18, 2))) as net,
        coalesce(d.disputes, 0) as disputes
    from {{ ref('rpt_merchant_statement') }} as s
    full outer join disputed as d
        on d.merchant_id = s.merchant_id and d.statement_month = s.statement_month and d.currency = s.currency
    left join bank_of as b on b.merchant_id = coalesce(s.merchant_id, d.merchant_id)
)

select
    merchant_id,
    merchant_tenant_id,
    statement_month,
    currency,
    payments,
    payment_value,
    refunds,
    refund_value,
    fees,
    net,
    case when payments = 0 then null else {{ int_div('refunds * 20000 + payments', 'payments * 2') }} end as refund_rate_e4,
    {{ merchant_risk_level('refunds', 'payments') }} as risk_level,
    disputes,
    case when payments = 0 then null else {{ int_div('disputes * 20000 + payments', 'payments * 2') }} end as dispute_rate_e4
from lines
