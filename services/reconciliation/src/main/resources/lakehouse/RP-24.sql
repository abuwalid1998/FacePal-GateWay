-- RP-24 bank revenue share statement (ADR-0039): per billing month, the fees on the bank's
-- customers' payments and the bank's share, from dbt's rpt_revenue_share_statement.
select billing_month, currency, payments, payment_value, fees, revenue_share, facepal_net
from reports.rpt_revenue_share_statement
where payer_tenant_id = :bank
  and billing_month between cast(:from as date) and cast(:to as date)
order by billing_month, currency
