# ADR-0037: The dashboard reads reconciliation runs and breaks from the reconciliation service in the cell

Status: Accepted (stage V part 4a)
Deciders: solution architect, security lead (contracts and gateway-api are red zones)
Related: ADR-0026 (dashboard and gateway-api), ADR-0027 (dashboard reads), ADR-0028
(exceptions), ADR-0034 (reconciliation), BRD "Gateway contract" and RS-01, stage V

## Context
gateway-v1 has `listReconciliationRuns` and `listReconciliationBreaks` for the dashboard's
Exceptions and Reports modules (BRD "Gateway contract"). Until now gateway-api answered both
with 501 OPERATION_NOT_AVAILABLE. Reconciliation runs in each cell (ADR-0034) and already keeps
every run and break per bank, with the EX-07 each break raised.

Two gaps in the contract: a run that stops on an error is `FAILED` in the service and is retried,
which the contract's status enum did not name; and the dashboard needs one run's breaks, which
the operation could not ask for.

## Decisions

### 1. The reconciliation service serves both operations
gateway-api forwards them to `reconciliation` under `/internal/gateway/v1/reconciliation/...`,
as it does for the engine's reads (ADR-0027). The service answers for the bank in
`X-FacePal-Tenant` only, newest business date first, with the same pages it serves operators.
Network policy: reconciliation now accepts gateway-api as well as the edge.

Rejected: reading runs through the transaction engine (it does not have them), or from the
lakehouse (a run must show the morning it happens; BR-12, by 06:00).

### 2. Contract changes, additive
- `ReconciliationRun.status` gains `FAILED`. oasdiff reports a new response enum value as a
  warning; the only client is the dashboard, which shows it.
- `listReconciliationBreaks` gains an optional `run_id` filter.

### 3. Who may read
The BFF asks the policy for `payment.inquiry`, the permission that opens the exceptions queue
(OPS, SUP, FRA, FRM), since breaks are worked from there (EX-07). Fields are allow-listed in
the BFF: run ID, date, status, matched and break counts; break ID, run, date, kind, payment ID,
end-to-end ID and exception ID. No amounts of a named customer, no account data.

### 4. The page
`/exceptions/reconciliation` in the dashboard: the runs, newest first, each with an icon and
words for its status; choosing one lists its breaks, each linking to its payment and its EX-07.

## Consequences
- The dashboard shows the morning's reconciliation as soon as a run finishes.
- Reports across days and banks (RP-21, RP-22) come from the lakehouse (part 4b); this page is
  the operational view.

## Security review
gateway-api's upstream table and network policy change; contracts change (additive). The BFF's
allow-list keeps every new field out of the browser until named.
