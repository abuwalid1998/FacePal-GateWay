#!/bin/bash
# The daily build in the data zone (ADR-0039): every model against Trino, then the data tests
# (not null, no floating point money). A failing test fails the build, so the dashboard keeps
# serving the last good build and `report_built` shows its age. The password is the file Vault
# renders; it reaches dbt as an environment variable and is never printed.
set -euo pipefail
cd "$(dirname "$0")"
export DBT_PROFILES_DIR=. DO_NOT_TRACK=1
DBT_TRINO_PASSWORD=$(cat "${DBT_TRINO_PASSWORD_FILE:-/vault/secrets/trino}")
export DBT_TRINO_PASSWORD
dbt run --target prod
dbt test --target prod
