# Running the pilot (stage Z)

How the pilot moves from staff to every customer of the pilot bank, and how the next bank and
the next cell are added. ADR-0057 has the reasons. Nothing here changes production by itself:
each step is a reviewed change made by people.

## Each morning: the pilot summary (Z.2)

1. Export yesterday's reports, and the same reports for the time since the current step began,
   from the dashboard's Reports module as gateway-v1 ReportData JSON: RP-01, RP-03, RP-05,
   RP-09, RP-10, RP-11, RP-16, RP-17 and RP-30. Put them in `day/` and `step/`. Exports are
   aggregates; keep them on the operations share, not in Git.
2. Run the summary:

   ```bash
   ops/pilot/pilot_summary.py --bank <id> --day <yesterday> --reports <folder> --out <folder>
   ```

3. Read `<id>-<day>.md` at the morning call (head of payments operations, fraud lead, the
   bank's operations contact). Its proposals are not applied: decide on each, and write down
   why when a proposal is turned down.

The summary refuses to run when the bank's `sdk.rollout_percent` and `ops/pilot/cohorts.yaml`
disagree, or a report covers the wrong period.

## Moving a rollout step (Z.1)

The ladder is staff, 1%, 10%, 50%, 100% (`ops/pilot/rollout.yaml`). The staff step is
`sdk.rollout_percent: 0` with `sdk.cohorts: [staff]`: the bank's app calls
`FacePal.setCohort("staff")` for staff after they sign in, so only they pay (ADR-0058). Before
the staff step, raise `sdk.min_version` to the SDK release that reads cohorts; keep `staff` in the
list on later steps. A step is proposed when it
has run its minimum days, seen its minimum payments, and kept every limit: genuine customers
declined under 0.5%, no customer funds lost, every integration at 99.99%, no exception past due.
The bank's fraud manager, engineer and auditor can check which step the app is on, cohorts
included, on the dashboard's Integrations page, under "Bank app rollout" (ADR-0059).

1. Open one change that sets `sdk.rollout_percent` in `tenants/<id>.yaml` and the step and
   today's date in `ops/pilot/cohorts.yaml`, with the summary that proposed it.
2. Sign-off: founder, fraud lead and the pilot bank. Merge; Argo CD syncs the tenant files
   (ADR-0056); phones pick up the signed settings within the hour.
3. Going back is the same change in reverse. The kill switch (`sdk.enabled: false`) and the
   other ways back are in [rollback.md](../runbooks/rollback.md).

The same phone stays in or out as the percentage grows: the SDK places each installation in a
bucket from a hash of the bank and the installation's random ID.

## A threshold review (Z.2)

When one face check step causes most of the genuine customers declined, the summary proposes
a small move of that step's threshold, never past the SDK's built-in floor. Before any change:
run the evaluation harness (`make facereader`) at the new value with the ML lead, then the
fraud lead and the bank sign the change to `face_check` in the tenant file.

## The second bank (Z.4)

1. The bank's tenant file is written from the onboarding pack: connector address and
   certificate subject, OAuth client IDs (secrets in Vault), apps as attestations name them,
   the dashboard BFF's public actor keys, a cell and site, `sdk.rollout_percent: 0` and
   `sdk.cohorts: [staff]`, and the bank's app calls `setCohort` for its staff (ADR-0058).
2. Check it:

   ```bash
   ops/pilot/tenant_ready.py tenants/<id>.yaml
   ```

   It lists anything missing or looser than FacePal's defaults and changes nothing.
3. Regenerate the ConfigMaps (`scripts/config-maps.py`), add the bank to
   `ops/pilot/cohorts.yaml` at `staff`, and run the bank's own iBURAQ test plan
   (docs/approvals/iburaq/test-plan.md) and go-live checklist (docs/golive/checklist.md).

## A new cell (Z.4)

`FacePalCellCapacityHigh` tickets when a cell stays above 60% of its tested peak for 30 minutes
([runbook](../../platform/runbooks/cell-capacity-high.md)). For steady growth:

1. `make cell CELL=cell-03` writes `platform/cells/cell-03.yaml` from the template.
2. Add the cell's node group to `infra/live/<env>/<site>/k8s` (a red-zone change: security
   review) and commit both; Argo CD deploys the cell's services and config.
3. Put the next bank in the new cell (`cell:` in its tenant file); existing banks stay where they
   are unless the platform lead plans a move.
