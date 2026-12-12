-- Money is a decimal, never a float (CLAUDE.md): no column of any model here is floating point.
select table_schema, table_name, column_name, data_type
from information_schema.columns
where table_schema in ('staging', 'reports')
  and lower(data_type) in ('double', 'real', 'float', 'double precision', 'float4', 'float8')
