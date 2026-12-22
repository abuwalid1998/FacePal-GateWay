include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/k8s"
}

dependency "network" {
  config_path = "../network"
  mock_outputs = {
    vpc_id         = "vpc-mock"
    app_subnet_ids = ["subnet-mock-a", "subnet-mock-b", "subnet-mock-c"]
  }
}

inputs = {
  name       = "production-site-b"
  vpc_id     = dependency.network.outputs.vpc_id
  vpc_cidr   = "10.30.0.0/16"
  subnet_ids = dependency.network.outputs.app_subnet_ids
  # Three nodes per group at least, one per zone. Sizes are the design's starting point; the
  # staging load run (stage W) sets them. A new cell adds a group here (make cell, stage Z.4).
  cells = {
    "edge"    = { instance_types = ["c6i.xlarge"], min = 3, max = 9 }
    "cell-01" = { instance_types = ["m6i.xlarge"], min = 3, max = 12 }
    "pci"     = { instance_types = ["m6i.large"], min = 3, max = 4 }
  }
  # Outside the cells (ADR-0082): add-ons, operators and ml on `system`; the database, Kafka and
  # Redis on `data`, one node per zone (techstack: 16 vCPU per database node).
  shared = {
    "system" = { instance_types = ["m6i.xlarge"], min = 3, max = 6, tainted = false }
    "data"   = { instance_types = ["m6i.4xlarge"], min = 3, max = 6, tainted = true }
  }
}
