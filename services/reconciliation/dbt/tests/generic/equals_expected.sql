{#-
  The model holds exactly the expected seed's rows on the given columns, compared as text both
  ways (a missing row and an unexpected one each fail). Test target only (ADR-0038).
-#}
{% test equals_expected(model, expected, compare_columns) %}
{%- set cols -%}
  {%- for c in compare_columns %}cast({{ c }} as varchar) as {{ c }}{% if not loop.last %}, {% endif %}{% endfor -%}
{%- endset %}
with actual as (select {{ cols }} from {{ model }}),
wanted as (select {{ cols }} from {{ ref(expected) }}),
unexpected as (select * from actual except select * from wanted),
missing as (select * from wanted except select * from actual)
select 'unexpected' as problem, * from unexpected
union all
select 'missing' as problem, * from missing
{% endtest %}
