# External Secrets in the observability namespace (ADR-0090): the two Secrets it writes, read only.
path "kv/data/facepal/platform/alertmanager" {
  capabilities = ["read"]
}
path "kv/data/facepal/platform/grafana" {
  capabilities = ["read"]
}
