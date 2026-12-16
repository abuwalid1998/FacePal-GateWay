-- ME-01 (ADR-0044): the Merchants page's totals match the merchant statement, line for line.
select coalesce(a.merchant_id, s.merchant_id) as merchant_id
from {{ ref('rpt_merchant_activity') }} as a
full outer join {{ ref('rpt_merchant_statement') }} as s
  on a.merchant_id = s.merchant_id and a.statement_month = s.statement_month and a.currency = s.currency
where a.merchant_id is null or s.merchant_id is null
   or a.payments <> s.payments or a.payment_value <> s.payment_value or a.refunds <> s.refunds
   or a.refund_value <> s.refund_value or a.fees <> s.fees or a.net <> s.net
