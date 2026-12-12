-- RP-23 FacePal fee statement (ADR-0039): per merchant and billing month, for the merchant's
-- bank, from dbt's rpt_fee_statement_by_merchant. The period starts on the first of its month.
select billing_month, merchant_id, currency, payments, payment_value, fees, fee_differences
from reports.rpt_fee_statement_by_merchant
where merchant_tenant_id = :bank
  and billing_month between cast(:from as date) and cast(:to as date)
  and (:merchant = '' or merchant_id = :merchant)
order by billing_month, merchant_id, currency
