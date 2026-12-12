# The reports' daily build in the data zone (platform/lakehouse/reports-build.yaml, ADR-0039):
# dbt's Trino password, nothing else.
path "kv/data/facepal/lakehouse/dbt" {
  capabilities = ["read"]
}
