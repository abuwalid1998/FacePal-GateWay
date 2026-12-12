-- When these reports were built, and the "today" their ages count from (ADR-0039): the
-- dashboard shows it as the report's generated_at.
select
    {{ as_of_date() }} as as_of_date,
    current_timestamp as built_at
