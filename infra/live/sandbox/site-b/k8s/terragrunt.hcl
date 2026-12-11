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
  name       = "sandbox-site-b"
  vpc_id     = dependency.network.outputs.vpc_id
  vpc_cidr   = "10.20.0.0/16"
  subnet_ids = dependency.network.outputs.app_subnet_ids
  cells = {
    "edge"    = { instance_types = ["c6i.large"], min = 2, max = 4 }
    "cell-01" = { instance_types = ["m6i.large"], min = 2, max = 4 }
    "cell-02" = { instance_types = ["m6i.large"], min = 2, max = 4 }
    # The PCI segment (stage T, ADR-0025): the token service's own nodes, tainted like a cell.
    "pci" = { instance_types = ["m6i.large"], min = 2, max = 3 }
  }
}
