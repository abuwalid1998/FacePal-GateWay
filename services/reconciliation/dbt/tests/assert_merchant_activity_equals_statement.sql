-- ME-01 (ADR-0044): the Merchants page's totals match the merchant statement, line for line. The
-- only extra lines are months with disputes and nothing else (ADR-0063), which carry no money.
select coalesce(a.merchant_id, s.merchant_id) as merchant_id
from {{ ref('rpt_merchant_activity') }} as a
full outer join {{ ref('rpt_merchant_statement') }} as s
  on a.merchant_id = s.merchant_id and a.statement_month = s.statement_month and a.currency = s.currency
where (s.merchant_id is null and (a.payments <> 0 or a.refunds <> 0 or a.payment_value <> 0
       or a.refund_value <> 0 or a.fees <> 0 or a.net <> 0 or a.disputes = 0))
   or a.merchant_id is null
   or a.payments <> s.payments or a.payment_value <> s.payment_value or a.refunds <> s.refunds
   or a.refund_value <> s.refund_value or a.fees <> s.fees or a.net <> s.net
