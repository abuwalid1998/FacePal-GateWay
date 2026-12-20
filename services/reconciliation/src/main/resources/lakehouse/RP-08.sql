-- RP-08 merchant activity (ADR-0050): per billing month, merchant and currency, for the
-- merchant's bank, from dbt's rpt_merchant_activity, whose totals equal the merchant statement's.
-- The EX-08 disputes opened in the month on the merchant's payments (ADR-0063). The period starts
-- on the first of its month.
select statement_month, merchant_id, currency, payments, payment_value, refunds, refund_value, fees, net, disputes
from reports.rpt_merchant_activity
where merchant_tenant_id = :bank
  and statement_month between cast(:from as date) and cast(:to as date)
  and (:merchant = '' or merchant_id = :merchant)
order by statement_month, merchant_id, currency
