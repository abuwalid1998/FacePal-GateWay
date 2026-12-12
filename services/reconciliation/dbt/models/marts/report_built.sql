-- When these reports were built, and the "today" their ages count from (ADR-0039): the
-- dashboard shows it as the report's generated_at. Built after the four served reports, so a
-- run where one of them fails leaves the old time in place, and the dashboard shows the true age.
-- depends_on: {{ ref('rpt_settlement_reconciliation') }}
-- depends_on: {{ ref('rpt_reconciliation_breaks') }}
-- depends_on: {{ ref('rpt_fee_statement_by_merchant') }}
-- depends_on: {{ ref('rpt_revenue_share_statement') }}
select
    {{ as_of_date() }} as as_of_date,
    current_timestamp as built_at
