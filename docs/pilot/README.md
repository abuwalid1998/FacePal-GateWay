# Running the pilot (stage Z)

How the pilot moves from staff to every customer of the pilot bank, and how the next bank and
the next cell are added. ADR-0057 has the reasons. Nothing here changes production by itself:
each step is a reviewed change made by people.

## Each morning: the pilot summary (Z.2)

1. Fetch yesterday's reports, the same reports since the current step began, and the live
   rollout. They are aggregates; keep them on the operations share, not in Git.

   ```bash
   ops/pilot/fetch_reports.py --bank <id> --day <yesterday> --out <folder> --secret-file <file from Vault> \
     --gateway https://gateway.<env> --token-url https://auth.<env>/oauth2/token
   ```

   This needs the bank's written agreement and `operations.reports_client_id` in its tenant file
   (ADR-0087). Without it, export RP-01, RP-03, RP-05, RP-09, RP-10, RP-11, RP-16, RP-17 and RP-30
   from the dashboard as gateway-v1 ReportData JSON into `day/` and `step/`.
2. Run the summary:

   ```bash
   ops/pilot/pilot_summary.py --bank <id> --day <yesterday> --reports <folder> --out <folder> \
     --rollout <folder>/rollout.json
   ```

   `rollout.json` is what the Integrations page reads (`GET /api/integrations/sdk`), fetched in
   step 1 or saved as it is. Once the bank has changed its rollout on the dashboard, that change outranks the tenant
   file's share and cohorts (ADR-0060), so the summary checks and proposes against it.

3. Read `<id>-<day>.md` at the morning call (head of payments operations, fraud lead, the
   bank's operations contact). Its proposals are not applied: decide on each, and write down
   why when a proposal is turned down.

The summary refuses to run when the bank's share (from the dashboard once it has been changed
there, else `sdk.rollout_percent`) and `ops/pilot/cohorts.yaml` disagree, or a report covers the
wrong period. While FacePal is switched off on the dashboard it proposes no step.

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

The step is changed on the dashboard (ADR-0060):

1. The bank's engineer opens Integrations, "Change rollout", sets the share (and the groups, if
   they change) and gives the summary's proposal as the reason. The bank's fraud manager approves
   it in the approvals inbox; payment-request signs the new settings at once and phones pick them
   up at their next settings fetch.
   "Phones reached" on the same page (ADR-0062) shows how many phones that approved in the last
   30 days hold the change; check it the next day before taking the following step.
2. In the same morning, open one change that sets the step and today's date in
   `ops/pilot/cohorts.yaml`, linking the summary. Founder and fraud lead sign it.
3. Going back is "Roll back to change N" in the rollout's history (ADR-0061), approved the same
   way, with the cohort file changed back. "Switch FacePal off for every customer" on the same
   form stops the bank's customers in one approved change; FacePal's own kill switch in the tenant
   file (`sdk.enabled: false`) always wins over it. The other ways back are in
   [rollback.md](../runbooks/rollback.md).

Before the bank's first dashboard change, the tenant file sets the rollout and a step can still be
a reviewed change of `sdk.rollout_percent` in `tenants/<id>.yaml` (ADR-0056 syncs it). After it,
the file's share and cohorts are only the starting values.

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

0. In production the new cell needs its own cluster, or its own database, Kafka and Redis first:
   cells on one cluster share them today (ADR-0085), and a test refuses it.
1. `make cell CELL=cell-03` writes `platform/cells/cell-03.yaml` from the template.
2. Add the cell's node group to `infra/live/<env>/<site>/k8s` (a red-zone change: security
   review) and commit both; Argo CD deploys the cell's services and config.
3. Put the next bank in the new cell (`cell:` in its tenant file); existing banks stay where they
   are unless the platform lead plans a move.
