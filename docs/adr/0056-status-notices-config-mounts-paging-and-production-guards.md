# ADR-0056: Status notices, config files in pods, paging routes and guards on production

- Status: accepted
- Date: 2026-12-20
- Deciders: platform lead, head of payments operations, security lead
- Stage: Y (Y.1, Y.4, Y.5)

## Context

Stage Y asks for a status feed for banks, paging, a go-live checklist and production at both
sites, with humans running the key ceremony and the production apply. Building towards it showed
four gaps:

- Banks see per-bank integration status on the dashboard's Integrations page (ADR-0029), but
  nothing said "FacePal itself is degraded" or "planned work tonight".
- Services read `tenants/*.yaml`, `fee-plans.yaml` and similar files by path, but the chart
  mounted no files: in a cluster the paths were empty and services fell back to defaults.
- Alertmanager had no routes or receivers; every alert went to the default null receiver.
- `scripts/env.sh` could apply production without a person at the keyboard, and `vault`
  sent the encrypted recovery shares to `/dev/null`.

## Options considered

1. **Status feed.** (a) A public status page product; (b) notices posted from the dashboard by
   FacePal staff into the engine's database; (c) a reviewed file in Git,
   `platform/status/notices.yaml`, that the engine reads on each call and shows as a
   `facepal` row first on every bank's Integrations page. (c) needs no new write API, no
   staff role in the bank's console, and every notice has an author and a review. A notice
   holds codes only (state, start, optional end, banks), so no free text can carry customer data.
2. **Files in pods.** (a) Bake the files into each image; (b) ConfigMaps generated from the files
   by `scripts/config-maps.py`, checked in CI with `--check`, synced by an Argo CD
   ApplicationSet to every cell and to edge and pci, mounted read-only through a `configFiles`
   list in the chart. (a) rebuilds and redeploys every service to add a merchant; (b) changes a
   file and syncs.
3. **Paging.** (a) Name a paging product in the values; (b) webhook receivers whose URLs are read
   from files (`url_file`) in a Secret, `alertmanager-receivers`, so the on-call tool is chosen
   by the operations team and the URL never sits in Git. Routes: `severity=page` to on-call,
   `ticket` to the ticket queue, Watchdog to a dead man's switch. Inhibitions: a fast burn hides
   the slow burn for the same service, a deployment with no ready replica hides the burn alerts
   in its namespace, and a connector or iBURAQ down hides "degraded".
4. **Production apply.** (a) Allow non-interactive apply with an approval flag; (b) refuse
   production `site`, `gitops` and `vault` without a terminal, show the plan first, and ask
   for the apply at the prompt. `vault` writes the encrypted recovery shares to
   `VAULT_INIT_OUT`, a new file outside the repository, with mode 600.

## Decision

1(c), 2(b), 3(b), 4(b). `infra/live/production/site-b` is laid out with the modules sandbox
uses (network, k8s with three nodes per group, a registry that takes production images only,
storage with object lock, two HSM links); Site A has a README and named open items, because its
hardware is not chosen. Loki keeps searchable logs 90 days with compactor retention on.
`docs/golive/` holds the checklist (each item a task with an owner role), the smoke payment,
the game day and the key ceremony; humans run all four.

## Consequences

- `tests/golive/` (`make test-golive`, in `make test` and CI) checks: every checklist item has an
  owner, the notices file holds codes only (the engine's `StatusNoticesTest` checks the rules
  it applies), every service's config files match a
  generated ConfigMap and the chart mounts them, Alertmanager's config passes `amtool` and routes
  page, ticket and Watchdog as intended, Site B has every stack sandbox has, and `env.sh`
  keeps its guards.
- A notice is a commit: it takes a review and an Argo CD sync, minutes rather than seconds.
  Notices are not raised from alerts automatically.
- The engine re-reads the file on each Integrations call; an unknown field or state refuses the
  whole file, so a typo shows as an error, not a silent "all clear".
- Not verified on a cluster: the config ApplicationSet on edge and pci, the receivers Secret
  (no operator renders it from Vault yet), and the production apply (skipped.md, stage Y).
