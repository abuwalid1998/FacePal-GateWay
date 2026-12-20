# Stage Y: Production build and go-live readiness

Status: Built as far as code can go (ADR-0055, ADR-0056); the ceremonies, production apply, smoke payment and game day wait for people

Goal: Production at both sites, run by people who know what to do when an alert fires

Depends on: E, F, W

Build: Site A racked and built with the same make targets; production at both sites; real HSM key ceremonies with witnesses; private links to the pilot bank; on-call rota and paging; runbooks for every alert; status feed for banks; go-live checklist; rollback plan

Tasks:

- [ ] Y.1 Site A built with the same make targets (Site B laid out in `infra/live/production`; Site A waits for its hardware)
- [ ] Y.2 Key ceremonies (humans only; script in `docs/golive/key-ceremony.md`)
- [x] Y.3 Runbook per alert from platform/runbooks/_template.md (part 1, ADR-0055)
- [x] Y.4 Go-live checklist with owners (`docs/golive/checklist.md`, part 2)
- [ ] Y.5 Production smoke payment and game day (procedures in `docs/golive/`; people run them)

Agent prompt:

```text
Read docs/stages/Y.md. Generate a runbook in platform/runbooks/ for every Prometheus alert rule, using the template in platform/runbooks/_template.md. Write the go-live checklist as a Markdown task list with an owner per item. Do not touch production credentials; humans run the key ceremony and the production apply.
```

Done when:

- [ ] A production smoke payment of a small amount between staff accounts at the pilot bank succeeds
- [x] every alert links to a runbook (checked by tests/runbooks/)
- [ ] on-call has run a game day

Human review: Platform lead, security lead, the pilot bank's change board

What was built and what changed from the plan:

**Part 1: alert rules and a runbook per alert (ADR-0055).**

- `platform/observability/rules/facepal-alerts.yaml`: a PrometheusRule with 8 recording rules
  and 16 alerts from the service-level targets: error-budget burn (fast pages, slow tickets), a
  deployment with no ready replica, payment approval p95 over 300 ms, risk decision p95 over
  100 ms, decisions without the model, a payment UNKNOWN over five minutes, the hold queue,
  approval verification failures, connector down, iBURAQ down, a degraded link, a failed
  reconciliation run, a spike of breaks, certificates expiring and a cell over 60% of its tested
  peak. Each has a severity (page or ticket), an owner role and a runbook link.
- `platform/runbooks/`: `_template.md`, 16 runbooks and an index. Procedures that are not one
  alert went to `docs/runbooks/`: `rollback.md` (release, model, SDK cohort, the kill switch,
  infrastructure) and `incident.md` (severities, roles, the bank and the PMA, reviews).
- Metrics the rules needed and did not exist: request histograms and an `application` tag on
  every Spring service (service-kit `MetricsDefaults`); `facepal_integrations_in_state`, the
  number of banks whose connector or iBURAQ link is degraded or down, in the engine; `service_name`
  and `namespace` labels on Go services' metrics (the collector). The Grafana dashboard and the
  chaos probes already selected on these and would have found nothing.
- `tests/runbooks/` (37 tests, `make test-runbooks`, in CI): every alert has its runbook and
  every runbook its alert, sections follow the template, owner and severity agree; promtool
  checks the rules and runs 6 rule unit tests (`platform/observability/rules/tests/`).

**Part 2: production layout, paging, status notices, config in pods, go-live pack (ADR-0056).**

- `infra/live/production/`: `env.hcl` and Site B with the stacks sandbox has (network
  10.30.0.0/16 with a NAT per zone, Kubernetes with three nodes per group, a registry that takes
  production images only, storage with object lock, two HSM links). Site A is a README with
  named open items: its hardware is not chosen. Nothing was applied.
- `scripts/env.sh`: production `site`, `gitops` and `vault` refuse to run without a terminal;
  `site` shows the plan and asks before the apply; `vault` writes the encrypted recovery shares
  to `VAULT_INIT_OUT` (a new file outside the repository, mode 600). Before, they went to
  `/dev/null`. `smoke production` refuses and points to the written procedure.
- Paging: Alertmanager routes `page` to on-call, `ticket` to the ticket queue and Watchdog to a
  dead man's switch, with three inhibitions. Receivers are webhooks whose URLs come from a
  Secret (`url_file`), so the on-call tool stays the operations team's choice. Loki keeps logs
  90 days.
- Status feed: `platform/status/notices.yaml`, reviewed notices (state, start, end, banks; codes
  only) that the engine shows as a `FacePal service status` row first on each bank's
  Integrations page, in English and Arabic.
- Config files in pods: services read tenant, fee-plan and notice files by path, but the chart
  mounted nothing. `scripts/config-maps.py` generates ConfigMaps (checked with `--check`), an
  ApplicationSet syncs them to every cell and to edge and pci, and the chart mounts them read-only
  from a `configFiles` list in each service's values.
- `docs/golive/`: the checklist (35 tasks, each with an owner role), the smoke payment, the game
  day and the key ceremony. People run all four; no result is claimed.
- Tests: `tests/golive/` (27, `make test-golive`, in CI with amtool), the engine's
  `StatusNoticesTest` (5) and a new Integrations test, and a dashboard test for the `facepal` row.

Left for people or for later: see `docs/stages/skipped.md`, stage Y.

