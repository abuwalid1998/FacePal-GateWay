-- RP-23 FacePal fee statement (monthly), per merchant: payments, value and fees for the billing
-- month; fee_differences counts the payments billed off the bank's plan or adjusted (EX-09).
select
    merchant_tenant_id,
    billing_month,
    merchant_id,
    currency,
    cast(count(*) as integer) as payments,
    sum(amount) as payment_value,
    sum(fee) as fees,
    cast(sum(case when fee_status in ('MISMATCH', 'ADJUSTED') then 1 else 0 end) as integer) as fee_differences
from {{ ref('fct_payment_bills') }}
group by merchant_tenant_id, billing_month, merchant_id, currency
