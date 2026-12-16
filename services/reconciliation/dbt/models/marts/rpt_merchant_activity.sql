-- ME-01 merchant activity (ADR-0044): the merchant statement's own lines, so every total equals
-- rpt_merchant_statement, with the refund rate by count (in ten-thousandths, rounded half up; the
-- reconciliation service writes it as a four-digit decimal) and the risk level from it.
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
    {{ merchant_risk_level('refunds', 'payments') }} as risk_level
from {{ ref('rpt_merchant_statement') }}
