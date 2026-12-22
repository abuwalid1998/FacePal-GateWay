include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/registry"
}

dependency "k8s" {
  config_path  = "../k8s"
  mock_outputs = { node_role_arn = "arn:aws:iam::000000000000:role/mock" }
}

inputs = {
  # Production images only: no simulators or seed data (build-sign.yml image names).
  repositories = [
    "cell-router", "payment-request", "trust-engine", "fpid-vault", "transaction-engine", "merchant-api",
    "notifications", "reconciliation", "reconciliation-dbt", "risk-engine", "risk-model", "gateway-api",
    "dashboard-bff", "dashboard-bff-policy", "token-service", "spiffe-helper", "workload-proxy",
    "vault-agent", "kafka-connect",
  ]
  pull_principal_arns = [dependency.k8s.outputs.node_role_arn]
}
