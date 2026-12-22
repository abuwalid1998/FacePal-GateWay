# ADR-0087: One more client on gateway-v1: FacePal's pilot reports, nine aggregates and the rollout

Date: 2026-12-22. Status: accepted. Stage Z. Amends ADR-0026 and ADR-0057.

## Context

The daily pilot summary reads nine reports, twice each. A person exported all 18 by hand every
morning, because only the bank's dashboard may call gateway-v1.

## Options

1. Give the summary the dashboard's own client. It could then read every payment and customer.
2. A second client per bank, limited to what the summary reads.
3. Read the cell's database or the lakehouse. A new path to the data, with its own checks to keep.

## Decision

Option 2. A tenant file may name `operations.reports_client_id`. No bank has one: it is added only
after the bank agrees in writing, because the client is FacePal's, not the bank's.

- gateway-api accepts it for ten exact GET paths: RP-01, 03, 05, 09, 10, 11, 16, 17 and 30, and the
  SDK settings. Everything else answers `NOT_THE_DASHBOARD_CLIENT`, as before.
- The cell router refuses it on every other API.
- `ops/pilot/fetch_reports.py` fetches the files. It reads the secret from a file, follows no
  redirect, and writes nothing unless everything arrived.
- A test compares the gateway's list with the summary's, so neither can grow alone.

The contract changes in its description only; no operation or field does.

## Consequences

- The bank's rate limit is shared: the fetch is 19 reads and a token.
- The client has to be made in the identity provider and its secret put in Vault by the security
  lead. Taking the client out of the tenant file ends its access at the next sync.
