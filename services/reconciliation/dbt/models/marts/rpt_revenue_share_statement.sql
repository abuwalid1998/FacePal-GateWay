-- RP-24 Bank revenue share statement (monthly): FacePal's fees on the payments of the bank's
-- customers, the bank's share, and what FacePal keeps (ADR-0036).
select
    payer_tenant_id,
    billing_month,
    currency,
    cast(count(*) as integer) as payments,
    sum(amount) as payment_value,
    sum(fee) as fees,
    sum(revenue_share) as revenue_share,
    sum(facepal_net) as facepal_net
from {{ ref('fct_payment_bills') }}
group by payer_tenant_id, billing_month, currency
