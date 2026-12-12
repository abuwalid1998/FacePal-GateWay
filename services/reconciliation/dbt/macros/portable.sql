{#- SQL that differs between Trino (production) and DuckDB (tests); everything else is shared (ADR-0038). -#}

{#- Money: a decimal string in the events, DECIMAL(18, 2) here. Never a float. -#}
{% macro money(column) -%}
  cast({{ column }} as decimal(18, 2))
{%- endmacro %}

{#- Percent: a decimal string such as "0.90" or "25.00". -#}
{% macro percent(column) -%}
  cast({{ column }} as decimal(5, 2))
{%- endmacro %}

{#- The first day of the event's month, in UTC. -#}
{% macro month_of(ts) -%}
  cast(date_trunc('month', {{ ts }}) as date)
{%- endmacro %}

{#- The report's "today": the as_of_date var when given (tests), else the current date. -#}
{% macro as_of_date() -%}
  {%- if var('as_of_date') -%}
    date '{{ var("as_of_date") }}'
  {%- else -%}
    current_date
  {%- endif -%}
{%- endmacro %}

{#- Schemas are named as configured (raw, staging, reports, expected), not prefixed by the target's. -#}
{% macro generate_schema_name(custom_schema_name, node) -%}
  {{ custom_schema_name | trim if custom_schema_name is not none else target.schema }}
{%- endmacro %}
