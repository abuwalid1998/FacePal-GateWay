# ADR-0057: The pilot summary reads the dashboard's reports, the rollout ladder is a reviewed file, and proposals are never applied

- Status: accepted; the staff cohort it left open is decided in ADR-0058
- Date: 2026-12-20
- Deciders: founder, fraud lead, head of payments operations, platform lead
- Stage: Z (Z.1, Z.2, Z.4)

## Context

Stage Z rolls FacePal out to the pilot bank's customers through the SDK settings (staff, 1%,
10%, 50%, 100%), reviews each day, and asks for an agent that summarises yesterday and
"proposes, never applies" changes to thresholds or the rollout percentage, with evidence. The
SDK already buckets installations by a hash of the bank and a random installation ID, and the
tenant file already holds `sdk.rollout_percent` and the kill switch. Nothing yet said which
step a bank is at, when a step may move, or where the daily figures come from.

## Options considered

1. **Where the daily figures come from.** (a) New Prometheus counters per bank and outcome;
   (b) the reports the dashboard already serves through gateway-v1 `getReportData` (RP-01,
   03, 05, 09, 10, 11, 16, 17, 30), read as exported ReportData files; (c) the lakehouse, which
   has payment events but not declines or face checks. (b) gives the bank and FacePal the same
   numbers, holds only aggregates, and needs no new metric or path.
2. **When a step moves.** (a) People judge each day; (b) a reviewed policy file,
   `ops/pilot/rollout.yaml`: the ladder, minimum days and payments per step, and the stage's
   "done when" limits (genuine customers declined under 0.5%, no funds lost, 99.99%
   availability, no exception past due). The summary proposes the next step only when all hold;
   it proposes stepping back when funds are lost. (b) makes each proposal repeatable.
3. **Where a bank's step is recorded.** (a) Derived from the tenant file alone; (b)
   `ops/pilot/cohorts.yaml` holds the step and the day it began, changed with the tenant file
   in one reviewed change; the summary refuses to run when they disagree. (a) loses the start
   date the minimum days need.
4. **How proposals reach production.** (a) The tool edits the tenant file and opens a change;
   (b) the tool writes only its summary, with the exact change in a diff block, and people make
   it. (b) is what the stage asks; no credential or write path for the tool.
5. **Threshold proposals.** One face check step causing at least half the genuine customers
   declined, with the declined rate over the limit, proposes moving that threshold by 0.02,
   never past the SDK's built-in floor, and only after the evaluation harness runs at the new
   value and the fraud lead and the bank sign.
6. **A bank's readiness.** `ops/pilot/tenant_ready.py` lists what a tenant file lacks for
   production (live connector, clients, actor keys, apps, an existing cell, rollout at 0, no
   setting looser than FacePal's defaults, no secret). It changes nothing.

## Decision

1(b), 2(b), 3(b), 4(b), 5 and 6 as written. The tools live in `ops/pilot/` (Python, PyYAML),
tested by `tests/pilot/` in `make test-pilot` and CI. Procedures are in `docs/pilot/README.md`.

## Consequences

- The summary needs the reports exported each morning. Fetching them automatically needs an
  operations read client on gateway-v1 that the dashboard policy does not have (only the
  bank's BFF client may call it); that is left for a reviewed policy change (skipped.md, Z).
- The staff step is `rollout_percent: 0`; how staff phones are let in (a staff cohort in the
  signed settings and the SDKs, with a contract change) is not built (skipped.md, Z).
- Investigation drafts and exception repair proposals (Z.3) need case-level reads behind
  approval and are not built; the summary lists exceptions and past-due counts only.
- Money and rates are decimal strings throughout; the summary refuses a figure that is not one.
