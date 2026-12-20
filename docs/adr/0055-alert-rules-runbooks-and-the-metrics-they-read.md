# ADR-0055: Alert rules from the service-level targets, a runbook per alert, and the metrics they read

- Status: accepted
- Date: 2026-12-20
- Deciders: platform lead, head of payments operations, ML lead (risk alerts), security lead
- Stage: Y (Y.3)

## Context

Stage Y asks for a runbook for every Prometheus alert rule. The repository had no alert rules.
Writing them showed that several of the metrics they need were not published as the dashboard
assumed:

- Spring services published no request histograms (no `_bucket` series), so no p95 could be
  computed, and no `application` tag, which `facepal-service.json` and the chaos experiments'
  probes select on.
- The OpenTelemetry collector wrote Go services' metrics without `service_name` or `namespace`
  labels (`resource_to_telemetry_conversion` was off, no Kubernetes attributes).
- Integration status (ADR-0029) lives in the engine's database; no metric said a bank's
  connector or iBURAQ link was down.

## Options considered

1. **Where the rules live.** (a) Prometheus rules in the kube-prometheus-stack values;
   (b) a `PrometheusRule` resource in `platform/observability/rules/`, synced by Argo CD with
   the dashboards. (b) keeps the rules a reviewed file of their own that promtool can check.
2. **How availability pages.** (a) A fixed error-rate threshold; (b) multi-window burn rates
   against the 99.99% monthly target (14.4 times over 1 h and 5 min pages; 6 times over 6 h and
   1 h is a ticket). (b) pages on what spends the month's budget and stays quiet on blips.
3. **Histograms for Spring.** (a) Each service's `application.yaml`; (b) one low-precedence
   default in service-kit (`MetricsDefaults`): histograms for `http.server.requests` bounded
   5 ms to 10 s, and `application` from `spring.application.name`. A service can override (b).
4. **An integration metric.** (a) Alert on the BFF's notifications; (b) a gauge in the engine
   next to `facepal_payments_in_state`: `facepal_integrations_in_state{service, state}`, the
   number of banks per service in DEGRADED or DOWN, read from `integration_status`. (b) needs no
   new path and names no bank: the dashboard's Integrations page says which bank.
5. **The cell's tested peak** for the 60% capacity alert (Z.4). (a) Wait for the staging load
   run; (b) a recording rule holding the design target (1,000 payments a second per cell),
   replaced by the measured number when the run happens.

## Decision

1(b), 2(b), 3(b), 4(b), 5(b). Sixteen alerts in six groups: availability (two burn rates, a
deployment with no ready replica), latency (payment approval p95 over 300 ms, risk decision
p95 over 100 ms, decisions without the model), payments (an UNKNOWN payment over five
minutes, the hold queue, approval verification failures), integrations (connector down,
iBURAQ down, degraded), reconciliation (a failed run, a spike of breaks) and platform
(certificates, cell capacity). Severity is `page` or `ticket`; every alert names an owner role
and links to `platform/runbooks/<name>.md`, written from `_template.md`.

The collector gets the `kubernetesAttributes` preset, a processor that copies
`k8s.namespace.name` to `namespace`, and `resource_to_telemetry_conversion` on its Prometheus
exporters (cluster and local), so Go services' metrics carry `service_name` and `namespace`.

## Consequences

- `tests/runbooks/` (in `make test` and CI) fails when an alert has no runbook, a runbook no
  alert, a runbook leaves the template's sections, or the owner and severity disagree. With
  promtool on the path it also runs `promtool check rules` and the rule unit tests in
  `platform/observability/rules/tests/`.
- Every Spring meter now carries `application`; tests that matched exact Prometheus lines were
  updated. The bucket count per route rises (about 30 buckets between 5 ms and 10 s).
- The collector promotes every resource attribute to a label. Services put only service,
  version and SDK attributes there; a new resource attribute must not carry customer data.
- Not verified on a cluster: that the collector's labels arrive as configured, that
  kube-state-metrics and cert-manager publish the series two alerts read, and the thresholds'
  noise in real traffic (skipped.md, stage Y).
