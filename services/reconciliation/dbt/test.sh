#!/bin/bash
# Builds every report model on DuckDB from the fixture events and checks it against the expected
# results (ADR-0038), runs the dashboard's queries on them (ADR-0039), then checks that a build without the test target carries none of them.
# DBT: the dbt executable (default: dbt on PATH).
set -euo pipefail
cd "$(dirname "$0")"
export DBT_PROFILES_DIR=. DO_NOT_TRACK=1
dbt=${DBT:-dbt}
db=$(mktemp -d)/reports-test.duckdb
export DBT_DUCKDB_PATH=$db
"$dbt" seed --target test --full-refresh -q
# The fixtures' "today": the tables are built with it, so ages do not move with the calendar.
asof='{as_of_date: "2026-12-12"}'
"$dbt" run --target test -q --vars "$asof"
"$dbt" test --target test --vars "$asof"
# The dashboard's queries (ADR-0039) on the same tables. PYTHON: one with duckdb (default: the
# python next to dbt, else python3).
py=${PYTHON:-$(dirname "$(command -v "$dbt")")/python}
[ -x "$py" ] || py=python3
"$py" check_served.py "$db"
leaks=$( ("$dbt" ls --target "${REAL_TARGET:-dev}" --resource-type seed -q --output name
          "$dbt" ls --target "${REAL_TARGET:-dev}" --resource-type test -q --output name | grep equals_expected) || true)
if [ -n "$leaks" ]; then
  echo "test-only seeds or checks in a real build:" >&2
  echo "$leaks" >&2
  exit 1
fi
rm -rf "$(dirname "$db")"
echo "reports: ok"
