-- ME-01 (ADR-0044): the provisional bands, at and around their edges (2 % and 5 % by count).
with cases (refunds, payments, expected) as (
    values (0, 0, null), (0, 10, 'low'), (1, 51, 'low'), (1, 50, 'medium'), (2, 41, 'medium'),
           (1, 20, 'high'), (3, 2, 'high')
)
select * from cases
where coalesce({{ merchant_risk_level('refunds', 'payments') }}, 'none') <> coalesce(expected, 'none')
