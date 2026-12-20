-- RP-19 merchant risk (ADR-0050): per billing month, merchant and currency, the refund rate by
-- count and the provisional risk level of ADR-0044, as the Merchants page shows them. The rate is
-- in ten-thousandths here; the reconciliation service serves it as a four-digit decimal string.
-- The dispute rate (ADR-0063) is EX-08 disputes opened in the month per payment, the same way.
select statement_month, merchant_id, currency, payments, refunds, refund_rate_e4, risk_level, disputes, dispute_rate_e4
from reports.rpt_merchant_activity
where merchant_tenant_id = :bank
  and statement_month between cast(:from as date) and cast(:to as date)
  and (:merchant = '' or merchant_id = :merchant)
order by statement_month, merchant_id, currency
