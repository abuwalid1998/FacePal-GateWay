# ADR-0086: Trino shows each cell only its own banks, and the reports build reaches one API server

Date: 2026-12-22. Status: accepted. Stage V. Amends ADR-0039.

## Context

Every cell's reconciliation service signed in to Trino as the same user, `reconciliation`, with one
password, and could read every bank's report rows. Only the service's own `WHERE` cut an answer to
one bank. The list of tables it could read also lacked `rpt_merchant_activity`, so RP-08, RP-19 and
the Merchants pages would have been refused on a cluster. The build's network policy opened port
443 to all of `10.0.0.0/8` so Argo could reach the Kubernetes API.

## Options

1. A Trino user per bank. The service would hold a password and a connection pool per bank.
2. A Trino user per cell, with row filters made from the tenant files.
3. A schema per cell, built by dbt. Every model is built once per cell.

## Decision

Option 2. `scripts/trino-access.py` writes the rules from `tenants/*.yaml`: user
`reconciliation-<cell>` may read the tables the dashboard serves, each with a filter on the column
that names the bank. A test reads the service's own SQL and fails when a query uses a table or
column the rules do not cover, or when the file is stale.

Each cell's password is at `kv/facepal/lakehouse/cells/<cell>`. Vault takes the cell from the
pod's own namespace, so one cell cannot read another's password.

The build's API address range is patched in by Argo CD from the cluster's `facepal.io/api-cidr`
annotation, which `LAKEHOUSE=yes API_CIDR=... make gitops` sets with the data zone's label. No
script set that label before, so the lakehouse would not have been installed anywhere. Unpatched,
the policy matches nothing.

## Consequences

- Moving a bank to another cell changes the rules: run the script in the same change.
- Adding a cell needs its password in Vault and its hash in Trino's password file.
- Trino has not run with these rules here. The test applies Trino's documented first-match rule.
