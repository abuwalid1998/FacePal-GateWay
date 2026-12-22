# ADR-0090: Vault has its own CA, and External Secrets fills the platform's two Secrets

Date: 2026-12-22. Status: accepted. Stages F and Y. Amends ADR-0056.

## Context

Nothing created `alertmanager-receivers` and `grafana-oauth`. Looking for the way to fill them showed
that no pod could have read Vault on a cluster at all: nothing issued Vault's certificate, no client
knew its CA, the chart ran its agents and probes in plain HTTP, and the `kv` engine was never enabled.

## Options

For Vault's certificate:

1. Vault's own PKI. Vault needs the certificate before it can issue one.
2. A small CA in cert-manager for Vault alone.
3. A certificate made at the key ceremony and renewed by hand.

For giving clients the CA: a Secret or a ConfigMap in every namespace. trust-manager writes both, but
for Secrets it needs to read every Secret in the cluster.

For the two Secrets: the Vault agent, or External Secrets. Alertmanager's operator and Grafana's chart
read Kubernetes Secrets, which the agent does not write.

## Decision

- Option 2. Only Vault's certificate comes from this CA. Its key stays in the `cert-manager` namespace.
- trust-manager copies the CA's certificate to each namespace as the ConfigMap `vault-ca`. Pods mount
  it, and the Vault agent sees the same mount.
- Services that call Vault (Transit) read `VAULT_CACERT` and then trust that CA alone. A missing file
  stops them from starting.
- External Secrets is limited to the `observability` namespace, with a Vault role that reads two
  paths. Services keep using the agent: their secrets never become Kubernetes Secrets.

## Consequences

- Whoever can read Secrets in `cert-manager` could pose as Vault inside the cluster. The same person
  could already issue any internal certificate there.
- The agent container now sees the app's other mounts, its SVID among them. Both are in one pod.
- Vault reads a renewed certificate only when told: `docs/runbooks/vault-certificate.md`.
- Checked by rendering the charts, against the resources' schemas, and by tests of both clients
  against TLS servers. It has not run on a cluster.
