# ADR-0083: Alerts for the database, Kafka, Vault and SPIRE

Date: 2026-12-22. Status: accepted. Stage Y. Amends ADR-0055.

## Context

ADR-0055 watched FacePal's own services. The four systems under them had no alert and no runbook,
and the local Prometheus loaded no rules at all.

## Options

1. Take each vendor's own rules. Dozens of alerts, with metric names that change by version, and
   Vault would need an open or token-protected metrics port.
2. A few alerts of our own on what Kubernetes already knows: is each pod ready, is a volume filling?

## Decision

Option 2. Five alerts, each with a runbook: `FacePalDatabaseNodeDown`, `FacePalKafkaBrokerDown`,
`FacePalVaultQuorumAtRisk`, `FacePalWorkloadIdentityDown` (all page) and `FacePalVolumeFilling`
(a ticket). They page at the first lost copy, because the second one stops payments.

The local Prometheus loads the same rules. `scripts/local-rules.py` writes them as a plain file and
`make test-runbooks` fails when the file is stale.

`FacePalDeploymentUnavailable` looked for a namespace called `dashboard`; each bank's dashboard runs
in `dashboard-<bank>`, so it never watched one. It does now.

## Consequences

- Trouble inside a healthy pod (consumer lag, slow tablets, a replica behind) raises no alert of its
  own. Late webhooks, slow payments and unknown statuses still show it from outside.
- The names of pods and StatefulSets follow the charts. Check them on the first cluster.
