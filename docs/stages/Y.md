# Stage Y: Production build and go-live readiness

Status: Part 1 built (alerts and runbooks); part 2 next

Goal: Production at both sites, run by people who know what to do when an alert fires

Depends on: E, F, W

Build: Site A racked and built with the same make targets; production at both sites; real HSM key ceremonies with witnesses; private links to the pilot bank; on-call rota and paging; runbooks for every alert; status feed for banks; go-live checklist; rollback plan

Tasks:

- [ ] Y.1 Site A built with the same make targets
- [ ] Y.2 Key ceremonies (humans only)
- [x] Y.3 Runbook per alert from platform/runbooks/_template.md (part 1, ADR-0055)
- [ ] Y.4 Go-live checklist with owners
- [ ] Y.5 Production smoke payment and game day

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
