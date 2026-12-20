-- EX-08 customer disputes (ADR-0063): one row per dispute, from the exception.raised event that
-- opened it, with its kind; the payment's merchant and currency are joined in the marts. Never the
-- note: the events do not carry it.
with raised as (
    select
        *,
        row_number() over (partition by exception_id order by occurred_at, id) as n
    from {{ source('raw', 'exception_events') }}
    where exception_type = 'EX-08' and type = 'EXCEPTION_RAISED'
)

select
    exception_id,
    tenant_id as payer_tenant_id,
    payment_id,
    dispute_kind,
    cast(occurred_at as timestamp) as opened_at
from raised
where n = 1
