-- RP-23 FacePal fee statement (monthly), per payment: for the merchant's bank, which serves the
-- merchant and sees here where FacePal's plan and its own differ (EX-09, ADR-0036).
select
    merchant_tenant_id,
    billing_month,
    merchant_id,
    payment_id,
    payer_tenant_id,
    amount,
    currency,
    fee_plan,
    fee_rate_percent,
    fee,
    fee_status,
    bank_fee_plan,
    final_at
from {{ ref('fct_payment_bills') }}
