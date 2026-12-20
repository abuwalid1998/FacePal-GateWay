-- ME-01 merchant activity (ADR-0044): one billing month of the bank's merchants, from dbt's
-- rpt_merchant_activity, whose totals equal the merchant statement's, with its disputes (ADR-0063).
select merchant_id, currency, payments, payment_value, refunds, refund_value, fees, net, refund_rate_e4, risk_level, disputes, dispute_rate_e4
from reports.rpt_merchant_activity
where merchant_tenant_id = :bank
  and statement_month = cast(:month as date)
order by merchant_id, currency
